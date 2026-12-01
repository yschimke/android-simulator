package ee.schimke.composeai.renderrun

import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import ee.schimke.composeai.simulator.launch.sandbox.Sandbox
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `render-run serve`: the half of preview.coo.ee's render lanes that runs other people's code, in a
 * guest with no network card and no secret.
 *
 * A host (`render-run exec`, a render daemon's jailCommand) sends the bytes a JVM needs by SHA-256
 * and then a command line. This side stages those bytes at the paths the command names, starts the
 * JVM in [sandbox] (bubblewrap) with no network, the inputs read-only and only the session's work
 * directory writable, and relays its stdio while keeping that work directory in step with the
 * host's ([WorkdirMirror]). Every session belongs to its connection: when the host goes, so does
 * the JVM and everything staged for it.
 *
 * What it refuses, whatever the host sends:
 * - bytes that do not hash to the name they were sent under ([ContentStore]);
 * - an input or work directory at a system path, or at the root;
 * - a command whose first word is not `java` (it becomes this guest's own JDK);
 * - more sessions than [maxSessions].
 */
class RenderRunServer(
  private val stateDir: File,
  private val sandbox: Sandbox,
  /** This guest's JDK, which every session's `java` becomes. */
  private val javaHome: File = File(System.getProperty("java.home")),
  /**
   * Directories the guest image provides at a host path (key) from its own copy (value), so the
   * host never ships them: Robolectric's android-all jars, the daemon distributions.
   */
  private val provided: Map<File, File> = emptyMap(),
  private val maxSessions: Int = DEFAULT_MAX_SESSIONS,
  private val storeBytes: Long = DEFAULT_STORE_BYTES,
  private val onLog: (String) -> Unit = System.err::println,
) : Closeable {

  private val store = ContentStore(File(stateDir, "cas"), storeBytes, MAX_INPUT_BYTES)
  private val sessionsDir = File(stateDir, "sessions")
  private val sessions = ConcurrentHashMap.newKeySet<Session>()
  /**
   * Every session's thread until it has finished, its own teardown included: a session that ends by
   * itself (a refused sync, its process exiting) leaves [sessions] at once but is still deleting
   * its files, and [close] waits for that.
   */
  private val sessionThreads = ConcurrentHashMap.newKeySet<Thread>()
  @Volatile private var server: ServerSocketChannel? = null

  init {
    // Nothing of a previous life is resumed.
    sessionsDir.deleteRecursively()
    sessionsDir.mkdirs()
  }

  /**
   * Listens on [socket], readable and writable by this user and its group only (the host bridge is
   * in the group), until [close].
   */
  fun serve(socket: File): RenderRunServer {
    val file = socket.absoluteFile
    file.parentFile?.mkdirs()
    file.delete()
    val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    try {
      channel.bind(UnixDomainSocketAddress.of(file.toPath()))
      runCatching {
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-rw----"))
      }
    } catch (e: Throwable) {
      runCatching { channel.close() }
      throw e
    }
    server = channel
    Thread(
        {
          while (channel.isOpen) {
            val client = runCatching { channel.accept() }.getOrNull() ?: break
            if (sessions.size >= maxSessions) {
              onLog("render-run: refusing a connection: $maxSessions sessions already")
              runCatching { client.close() }
              continue
            }
            val session = Session(client)
            sessions += session
            Thread(
                {
                  try {
                    session.run()
                  } finally {
                    sessionThreads -= Thread.currentThread()
                  }
                },
                "render-run-session",
              )
              .apply {
                isDaemon = true
                sessionThreads += this
                start()
              }
          }
        },
        "render-run-accept",
      )
      .apply {
        isDaemon = true
        start()
      }
    onLog("render-run: listening on $file (sandbox ${sandbox.name})")
    return this
  }

  /**
   * Stops listening and ends every session, then waits (up to [CLOSE_WAIT_MILLIS] each) for their
   * threads, so nothing of theirs is still writing or deleting under [stateDir] once this returns.
   */
  override fun close() {
    runCatching { server?.close() }
    sessions.toList().forEach { it.close() }
    sessionThreads.toList().forEach { runCatching { it.join(CLOSE_WAIT_MILLIS) } }
  }

  private inner class Session(private val channel: SocketChannel) : Closeable {
    private val id = UUID.randomUUID().toString()
    private val input = DataInputStream(BufferedInputStream(RenderWire.input(channel)))
    private val output = DataOutputStream(BufferedOutputStream(RenderWire.output(channel)))
    private val base = File(sessionsDir, id)
    private val uploads = HashMap<String, ContentStore.Upload>()
    /** Inputs pinned in the store for this session ([ContentStore.pinIfPresent]). */
    private val pinned = mutableListOf<String>()
    /** The work directory's path as the host and the jail know it, and where it really is here. */
    private var workdir: File? = null
    private var work: File? = null
    private val sendLock = Any()
    @Volatile private var process: Process? = null
    @Volatile private var mirror: WorkdirMirror? = null
    @Volatile private var closed = false
    /** The manifest sent ahead of `exec` in bounded `stage` frames, appended to its own. */
    private val stagedFiles = mutableListOf<JsonObject>()
    private val stagedWork = mutableListOf<JsonObject>()
    private val stagedDirs = linkedMapOf<String, MutableList<JsonObject>>()
    private var stagedEntries = 0

    /** Starts relaying once `exec` is answered, so no output overtakes the reply. */
    private var startRelay: (() -> Unit)? = null

    fun run() {
      try {
        // Requests, answered in order, until exec starts the stream.
        while (process == null) {
          val frame = RenderWire.read(input) ?: return
          val reply =
            try {
              request(frame)
            } catch (e: IllegalArgumentException) {
              failure(e.message ?: "bad request")
            } catch (e: IOException) {
              failure("${e.javaClass.simpleName}: ${e.message}")
            }
          send(reply)
          if (frame["op"]?.jsonPrimitive?.contentOrNull == "exec") {
            if (reply["ok"]?.jsonPrimitive?.booleanOrNull != true) return
            startRelay?.invoke()
          }
        }
        while (true) {
          val frame = RenderWire.read(input) ?: break
          stream(frame)
        }
      } catch (e: Exception) {
        onLog("render-run: session $id ended: ${e.javaClass.simpleName}: ${e.message}")
      } finally {
        close()
      }
    }

    private fun request(frame: JsonObject): JsonObject =
      when (val op = frame.string("op")) {
        "hello" -> ok { put("v", RenderWire.VERSION) }
        "have" -> {
          val shas = frame.array("shas").map { RenderWire.requireSha(it.jsonPrimitive.content) }
          require(shas.size <= MAX_INPUTS) { "at most $MAX_INPUTS inputs" }
          ok {
            put(
              "missing",
              buildJsonArray {
                for (sha in shas.distinct()) {
                  if (store.pinIfPresent(sha)) pinned += sha else add(sha)
                }
              },
            )
          }
        }
        "put" -> {
          put(frame)
          ok {}
        }
        "stage" -> {
          stage(frame)
          ok {}
        }
        "exec" -> {
          stage(frame)
          exec(frame)
          ok {}
        }
        else -> throw IllegalArgumentException("unknown op $op")
      }

    private fun put(frame: JsonObject) {
      val sha = RenderWire.requireSha(frame.string("sha"))
      val upload = uploads.getOrPut(sha) { store.Upload(sha) }
      try {
        upload.write(Base64.getDecoder().decode(frame.string("data")))
        if (frame["last"]?.jsonPrimitive?.booleanOrNull == true) {
          uploads.remove(sha)
          // Pinned before it lands, so the eviction finish() runs cannot take it.
          store.pin(sha)
          pinned += sha
          upload.finish()
        }
      } catch (e: Exception) {
        uploads.remove(sha)
        upload.abandon()
        throw e
      }
    }

    /** Appends a part of the manifest; a directory may arrive across several frames. */
    private fun stage(frame: JsonObject) {
      val files = frame.array("files").map { it.jsonObject }
      val work = frame.array("work").map { it.jsonObject }
      val dirs = frame.array("dirs").map { it.jsonObject }
      stagedEntries += files.size + work.size + dirs.sumOf { it.array("files").size }
      require(stagedEntries <= MAX_MANIFEST_ENTRIES) {
        "a manifest is at most $MAX_MANIFEST_ENTRIES entries"
      }
      stagedFiles += files
      stagedWork += work
      for (dir in dirs) {
        stagedDirs.getOrPut(dir.string("path")) { mutableListOf() } +=
          dir.array("files").map { it.jsonObject }
      }
    }

    private fun exec(frame: JsonObject) {
      val workdir = checkedPath(frame.string("workdir"), "work directory")
      val cwd = File(frame.string("cwd")).normalize()
      require(cwd.path == workdir.path || cwd.path.startsWith(workdir.path + "/")) {
        "the working directory must be inside the work directory"
      }
      val argv = frame.array("argv").map { it.jsonPrimitive.content }
      require(argv.isNotEmpty() && File(argv.first()).name == "java") {
        "render-run runs java, not ${argv.firstOrNull()}"
      }
      val work = File(base, "work").apply { mkdirs() }
      val inputs = File(base, "in").apply { mkdirs() }

      // The work directory's starting files, copied: the session may write them.
      for (e in stagedWork) {
        val rel = requireNotNull(RenderWire.safeRelative(e.string("rel"))) { "bad work path" }
        val source = staged(e.string("sha"))
        val target = File(work, rel)
        target.parentFile.mkdirs()
        source.copyTo(target, overwrite = true)
        if (e["x"]?.jsonPrimitive?.booleanOrNull == true) target.setExecutable(true, true)
      }

      // Read-only inputs, hard-linked from the store (so evicting it cannot take them away) and
      // bound at the paths the command names.
      val readAt = linkedMapOf<File, File>()
      var n = 0
      for (e in stagedFiles) {
        val path = checkedPath(e.string("path"), "input", outside = workdir)
        val staged = File(inputs, "${n++}")
        link(staged(e.string("sha")), staged)
        readAt[path] = staged
      }
      for ((rawPath, children) in stagedDirs) {
        val path = checkedPath(rawPath, "input directory", outside = workdir)
        val dir = File(inputs, "${n++}").apply { mkdirs() }
        for (c in children) {
          val rel = requireNotNull(RenderWire.safeRelative(c.string("rel"))) { "bad input path" }
          val target = File(dir, rel)
          target.parentFile.mkdirs()
          link(staged(c.string("sha")), target)
        }
        readAt[path] = dir
      }
      require(readAt.size <= MAX_INPUTS) { "at most $MAX_INPUTS inputs" }
      for ((hostPath, own) in provided) readAt.putIfAbsent(hostPath, own)

      val command = listOf(File(javaHome, "bin/java").path) + argv.drop(1)
      val policy =
        SandboxPolicy(
          read = setOf(javaHome),
          network = SandboxPolicy.Network.NONE,
          home = cwd,
          environment = System.getenv(),
          readAt = readAt,
          writeAt = mapOf(workdir to work),
        )
      // Staged by hard links now; the store may evict what this session held.
      releasePins()
      this.workdir = workdir
      this.work = work
      val mirror = WorkdirMirror(work).also { it.baseline() }
      this.mirror = mirror
      val started =
        ProcessBuilder(sandbox.wrap(command, policy))
          .redirectInput(ProcessBuilder.Redirect.PIPE)
          .start()
      onLog(
        "render-run: session $id (${frame["lane"]?.jsonPrimitive?.contentOrNull ?: "?"}) started: " +
          "${readAt.size} input(s), workdir $workdir",
      )
      startRelay = { relay(started) }
      process = started
    }

    private fun relay(started: Process) {
      val stdout =
        daemonThread("render-run-stdout") { pump(started.inputStream, "out", scan = true) }
      val stderr =
        daemonThread("render-run-stderr") { pump(started.errorStream, "err", scan = false) }
      daemonThread("render-run-exit") {
        val code = started.waitFor()
        // Both pipes drained first: the last lines a dying JVM writes, on stdout or stderr, are
        // the ones that explain why, and the host stops reading at the exit frame.
        stdout.join(5_000)
        stderr.join(5_000)
        synchronized(sendLock) {
          sendChanges()
          send(
            buildJsonObject {
              put("t", "exit")
              put("code", code)
            },
          )
        }
        runCatching { channel.close() }
      }
    }

    private fun daemonThread(name: String, body: () -> Unit): Thread =
      Thread(body, name).apply {
        isDaemon = true
        start()
      }

    /** A stored input, or an error naming the one the host did not send. */
    private fun staged(sha: String): File {
      val file = store.file(RenderWire.requireSha(sha))
      require(file.isFile) { "input $sha was never sent" }
      return file
    }

    private fun link(source: File, target: File) {
      target.parentFile.mkdirs()
      try {
        Files.createLink(target.toPath(), source.toPath())
      } catch (_: Exception) {
        source.copyTo(target, overwrite = true)
      }
      target.setReadOnly()
    }

    /**
     * Relays [stream] as `t` frames. Stdout first sends the work directory's changes, so a path the
     * child prints after writing a file always names a file the host already has.
     */
    private fun pump(stream: java.io.InputStream, t: String, scan: Boolean) {
      val buffer = ByteArray(64 * 1024)
      try {
        while (true) {
          val n = stream.read(buffer)
          if (n < 0) break
          synchronized(sendLock) {
            if (scan) sendChanges()
            send(
              buildJsonObject {
                put("t", t)
                put("b", Base64.getEncoder().encodeToString(buffer.copyOf(n)))
              },
            )
          }
        }
      } catch (_: IOException) {}
    }

    private fun sendChanges() {
      val mirror = mirror ?: return
      val changes = mirror.changes()
      val writes = changes.filterIsInstance<WorkdirMirror.Change.Write>().map { it.rel }
      val exported = export(writes)
      try {
        for (change in changes) {
          when (change) {
            is WorkdirMirror.Change.Delete ->
              send(
                buildJsonObject {
                  put("t", "del")
                  put("rel", change.rel)
                },
              )
            is WorkdirMirror.Change.Write -> exported[change.rel]?.let { sendFile(change.rel, it) }
          }
        }
      } finally {
        exported.values.firstOrNull()?.parentFile?.deleteRecursively()
      }
    }

    /**
     * Copies the work directory's changed files [rels] out through a short-lived jail with the
     * session's own mounts, into a directory only this process can see, and returns where each
     * landed. Read from here directly, a directory the child swapped for a symbolic link between
     * the scan and the read would resolve in this process's file system: render-run's store and
     * other sessions. Inside the jail it resolves only within what the session already sees.
     */
    private fun export(rels: List<String>): Map<String, File> {
      val workdir = workdir ?: return emptyMap()
      val work = work ?: return emptyMap()
      if (rels.isEmpty()) return emptyMap()
      val out = File(base, "export-${System.nanoTime()}").apply { mkdirs() }
      val args = rels.flatMapIndexed { i, rel ->
        listOf("${workdir.path}/$rel", "${EXPORT_DIR.path}/$i")
      }
      val policy =
        SandboxPolicy(
          network = SandboxPolicy.Network.NONE,
          home = workdir,
          environment = mapOf("PATH" to "/usr/bin:/bin"),
          writeAt = mapOf(workdir to work, EXPORT_DIR to out),
        )
      // A transfer that did not complete ends the session rather than leave the host's copy behind
      // a mirror that already counts it as sent: the daemon client then restarts cleanly.
      if (!runHelper(listOf("/bin/sh", "-c", EXPORT_SCRIPT, "sh") + args, policy, "export")) {
        out.deleteRecursively()
        close()
        return emptyMap()
      }
      val exported = linkedMapOf<String, File>()
      rels.forEachIndexed { i, rel ->
        val file = File(out, "$i")
        if (Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
          exported[rel] = file
        }
      }
      if (exported.isEmpty()) out.deleteRecursively()
      return exported
    }

    private fun sendFile(rel: String, file: File) {
      // Not through a symbolic link the child swapped in after the scan: O_NOFOLLOW.
      val bytes =
        try {
          java.nio.channels.Channels.newInputStream(
            Files.newByteChannel(
              file.toPath(),
              java.nio.file.StandardOpenOption.READ,
              java.nio.file.LinkOption.NOFOLLOW_LINKS,
            ),
          )
        } catch (_: IOException) {
          return
        }
      bytes.use { stream ->
        val chunk = ByteArray(RenderWire.CHUNK)
        var first = true
        while (true) {
          val n = stream.readNBytes(chunk, 0, chunk.size)
          val last = n < chunk.size
          if (n > 0 || first || last) {
            send(
              buildJsonObject {
                put("t", "file")
                put("rel", rel)
                put("data", Base64.getEncoder().encodeToString(chunk.copyOf(n)))
                put("first", first)
                put("last", last)
                put("x", file.canExecute())
              },
            )
          }
          first = false
          if (last) break
        }
      }
    }

    private fun stream(frame: JsonObject) {
      val process = process ?: return
      when (frame.string("t")) {
        "in" -> {
          process.outputStream.write(Base64.getDecoder().decode(frame.string("b")))
          process.outputStream.flush()
        }
        "in-eof" -> runCatching { process.outputStream.close() }
        "put" -> put(frame)
        "sync" -> sync(frame)
        "kill" -> close()
      }
    }

    /**
     * Applies the host's changes to the work directory from inside a jail with the session's own
     * mounts, never from here. The child can put symbolic links in its work directory, and a write
     * from this process would follow them out of it, into the content store or another session's
     * files; inside the jail a link can only reach what the session already can.
     */
    private fun sync(frame: JsonObject) {
      val mirror = mirror ?: return
      val workdir = workdir ?: return
      val work = work ?: return
      val readAt = linkedMapOf<File, File>()
      val args = mutableListOf<String>()
      val written = mutableListOf<String>()
      val synced = mutableListOf<String>()
      // Deletions first: a file the host replaced with a directory of the same name must be gone
      // before the directory's files are written.
      val deleted = mutableListOf<String>()
      for (item in frame.array("deleted")) {
        val rel = RenderWire.safeRelative(item.jsonPrimitive.content) ?: continue
        args += listOf("d", "${workdir.path}/$rel")
        deleted += rel
      }
      for (entry in frame.array("files")) {
        val e = entry.jsonObject
        val rel = RenderWire.safeRelative(e.string("rel")) ?: continue
        if (rel == WorkdirMirror.INCOMING_DIR || rel.startsWith(WorkdirMirror.INCOMING_DIR + "/")) {
          continue
        }
        val inside = File(SYNC_DIR, "${readAt.size}")
        val sha = e.string("sha")
        readAt[inside] = staged(sha)
        synced += sha
        val x = if (e["x"]?.jsonPrimitive?.booleanOrNull == true) "x" else "-"
        args += listOf("c", inside.path, "${workdir.path}/$rel", x)
        written += rel
      }
      if (args.isEmpty()) return
      val policy =
        SandboxPolicy(
          network = SandboxPolicy.Network.NONE,
          home = workdir,
          environment = mapOf("PATH" to "/usr/bin:/bin"),
          readAt = readAt,
          writeAt = mapOf(workdir to work),
        )
      // As for an export: never relay the stdin that follows a sync that did not apply.
      if (!runHelper(listOf("/bin/sh", "-c", SYNC_SCRIPT, "sh") + args, policy, "sync")) {
        throw IOException("the host's changes did not apply")
      }
      written.forEach(mirror::record)
      // Applied: the store may evict these again.
      for (sha in synced) if (pinned.remove(sha)) store.unpin(sha)
      deleted.forEach(mirror::forget)
    }

    /**
     * Runs a sync or export helper in its jail and waits for it, at most [HELPER_TIMEOUT_SECONDS].
     * Its output goes to a file, never a pipe read before the wait: a helper the child stalls (a
     * FIFO where a file was expected) must not stall the session with it. A helper past its time is
     * killed with everything it started, and reaped.
     */
    private fun runHelper(command: List<String>, policy: SandboxPolicy, what: String): Boolean {
      val log = File(base, "$what-${System.nanoTime()}.log")
      val helper =
        ProcessBuilder(sandbox.wrap(command, policy))
          .redirectErrorStream(true)
          .redirectOutput(log)
          .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
          .start()
      try {
        val finished = helper.waitFor(HELPER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val ok = finished && helper.exitValue() == 0
        if (!ok) {
          val tail = runCatching { log.readBytes().takeLast(2_000).toByteArray().decodeToString() }
          onLog(
            "render-run: session $id: $what ${if (finished) "failed" else "timed out"}: " +
              tail.getOrDefault(""),
          )
        }
        return ok
      } finally {
        if (helper.isAlive) {
          helper.descendants().forEach { it.destroyForcibly() }
          helper.destroyForcibly()
          runCatching { helper.waitFor(5, TimeUnit.SECONDS) }
        }
        log.delete()
      }
    }

    private fun releasePins() {
      pinned.forEach(store::unpin)
      pinned.clear()
    }

    private fun checkedPath(raw: String, what: String, outside: File? = null): File {
      val file = File(raw)
      require(file.isAbsolute && file.normalize().path == raw && raw != "/") {
        "the $what path $raw is not absolute and normal"
      }
      require(RESERVED.none { raw == it || raw.startsWith("$it/") }) {
        "the $what path $raw is a system path"
      }
      require(raw.count { it == '/' } >= 2) { "the $what path $raw is too close to the root" }
      if (outside != null) {
        require(raw != outside.path && !raw.startsWith(outside.path + "/")) {
          "the $what $raw is inside the work directory"
        }
      }
      return file
    }

    private fun send(frame: JsonObject) {
      if (!closed) runCatching { RenderWire.write(output, frame) }
    }

    override fun close() {
      if (closed) return
      closed = true
      sessions.remove(this)
      process?.let { p ->
        p.descendants().forEach { it.destroyForcibly() }
        p.destroyForcibly()
        runCatching { p.waitFor(5, TimeUnit.SECONDS) }
      }
      uploads.values.forEach { it.abandon() }
      releasePins()
      runCatching { channel.close() }
      base.deleteRecursively()
    }
  }

  private fun ok(body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
    buildJsonObject {
      put("ok", true)
      body()
    }

  private fun failure(message: String): JsonObject = buildJsonObject {
    put("ok", false)
    put("error", message.take(2_000))
  }

  companion object {
    /** How long [close] waits for each session's thread to finish its teardown. */
    private const val CLOSE_WAIT_MILLIS = 10_000L
    const val DEFAULT_MAX_SESSIONS: Int = 128
    const val DEFAULT_STORE_BYTES: Long = 8L * 1024 * 1024 * 1024
    const val MAX_INPUT_BYTES: Long = 1024L * 1024 * 1024
    const val MAX_INPUTS: Int = 100_000

    /** Entries one session's manifest may name in all: files, directory contents, work files. */
    const val MAX_MANIFEST_ENTRIES: Int = 500_000

    /** How long a sync or export helper may run before it is killed. */
    private const val HELPER_TIMEOUT_SECONDS: Long = 60

    /** Where an export's outgoing copies are written inside its jail. */
    private val EXPORT_DIR = File("/.render-run-export")

    /** The export helper's script: pairs of `<source> <target>`; a vanished source is skipped. */
    private const val EXPORT_SCRIPT =
      "while [ \$# -gt 1 ]; do " +
        // Only a regular file: a FIFO or device the child left there would block the copy.
        "if [ -f \"\$1\" ]; then cp -f -- \"\$1\" \"\$2\" 2>/dev/null; fi; shift 2; done; exit 0"

    /** Where a sync's incoming files are bound read-only inside its jail. */
    private val SYNC_DIR = File("/.render-run-sync")

    /**
     * The sync helper's script: `c <source> <target> <x|->` copies, `d <target>` deletes, each
     * resolved in the jail's view only.
     */
    private const val SYNC_SCRIPT =
      "while [ \$# -gt 0 ]; do " +
        "case \"\$1\" in " +
        // Whatever is at the target and is not a regular file (a directory the host replaced
        // with a file, a FIFO or link the child left) is removed first: writing into a FIFO would
        // block, and skipping would leave the mirror wrong. Removing resolves in the jail only.
        "c) if [ -L \"\$3\" ] || { [ -e \"\$3\" ] && [ ! -f \"\$3\" ]; }; then " +
        "rm -rf -- \"\$3\" || exit 1; fi; " +
        "mkdir -p \"\$(dirname \"\$3\")\" && cp -f \"\$2\" \"\$3\" || exit 1; " +
        "if [ \"\$4\" = x ]; then chmod u+x \"\$3\"; fi; shift 4 ;; " +
        "d) rm -f \"\$2\"; shift 2 ;; " +
        "*) exit 2 ;; " +
        "esac; done"

    /** Paths no input or work directory may sit at: the guest's own system. */
    val RESERVED: List<String> =
      Bubblewrap.SYSTEM_DIRS +
        listOf("/proc", "/dev", "/sys", "/etc", "/run", "/var/lib/render-run")

    /**
     * Why this guest must not start, or null: a variable named like a credential means it was set
     * up wrong, and a session's JVM would be one jail away from it.
     */
    fun secretInEnvironment(env: Map<String, String> = System.getenv()): String? =
      env.keys.firstOrNull { name ->
        SECRET_NAME.containsMatchIn(name.uppercase()) && name !in ALLOWED_NAMES
      }

    private val SECRET_NAME = Regex("TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL|PRIVATE|API_?KEY")
    private val ALLOWED_NAMES = emptySet<String>()
  }
}

private fun JsonObject.string(name: String): String =
  requireNotNull(this[name]?.jsonPrimitive?.contentOrNull) { "missing $name" }

private fun JsonObject.array(name: String): JsonArray =
  (this[name] as? JsonArray) ?: JsonArray(emptyList())

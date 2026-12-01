package ee.schimke.composeai.renderrun

import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `render-run exec`: runs a `java` command line in the render guest instead of here, for a render
 * daemon that names it as its jailCommand. To the daemon client it looks like the JVM itself: the
 * same stdin and stdout, the same work directory, the same exit code.
 *
 * Before the command starts it sends, by SHA-256, every file the command line names (its jars, `-D`
 * paths, `@argfiles` and what they list) and the work directory's current files. The JDK the
 * command names, system paths and [provided] directories (which the guest has its own copy of) stay
 * here. Afterwards it keeps the work directory in step both ways: what this side writes is sent
 * before the stdin that follows it, and what the guest writes arrives before the stdout that
 * follows it, so a path either side prints names a file the other already has.
 */
class RenderExec(
  private val socket: File,
  private val workdir: File,
  private val command: List<String>,
  private val lane: String = "",
  private val provided: List<File> = emptyList(),
  private val cwd: File = File(System.getProperty("user.dir")),
  private val stdin: InputStream = System.`in`,
  private val stdout: OutputStream = System.out,
  private val stderr: PrintStream = System.err,
) {
  /** SHA-256s per `have` query; smaller only in tests. */
  internal var haveBatch: Int = HAVE_BATCH

  /** Runs the command in the guest; returns its exit code (or [FAILED] if the guest went away). */
  fun run(): Int {
    val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
    channel.connect(UnixDomainSocketAddress.of(socket.toPath()))
    val input = DataInputStream(BufferedInputStream(RenderWire.input(channel)))
    val output = DataOutputStream(BufferedOutputStream(RenderWire.output(channel)))
    try {
      request(
        input,
        output,
        buildJsonObject {
          put("op", "hello")
          put("v", RenderWire.VERSION)
        },
      )

      val root = workdir.absoluteFile.normalize()
      val plan = plan(root)
      // In batches, so no input set the limits allow outgrows a frame.
      val missing =
        plan.bySha.keys.chunked(haveBatch).flatMap { batch ->
          request(
              input,
              output,
              buildJsonObject {
                put("op", "have")
                put("shas", buildJsonArray { batch.forEach { add(it) } })
              },
            )["missing"]
            ?.jsonArray
            ?.map { it.jsonPrimitive.content }
            .orEmpty()
        }
      for (sha in missing) {
        sendFile(output, sha, plan.bySha.getValue(sha)) { frame -> request(input, output, frame) }
      }
      stageManifest(plan, root) { frame -> request(input, output, frame) }
      request(
        input,
        output,
        buildJsonObject {
          put("op", "exec")
          put("lane", lane)
          put("workdir", root.path)
          put("cwd", cwd.absoluteFile.normalize().path)
          put("argv", buildJsonArray { command.forEach { add(it) } })
        },
      )

      val mirror = WorkdirMirror(root, protectedPaths = plan.work.keys).also { it.baseline() }
      val sendLock = Any()
      Thread(
          {
            val buffer = ByteArray(64 * 1024)
            try {
              while (true) {
                val n = stdin.read(buffer)
                synchronized(sendLock) {
                  sendChanges(mirror, output)
                  if (n < 0) {
                    RenderWire.write(output, buildJsonObject { put("t", "in-eof") })
                  } else {
                    RenderWire.write(
                      output,
                      buildJsonObject {
                        put("t", "in")
                        put("b", Base64.getEncoder().encodeToString(buffer.copyOf(n)))
                      },
                    )
                  }
                }
                if (n < 0) break
              }
            } catch (_: IOException) {}
          },
          "render-exec-stdin",
        )
        .apply {
          isDaemon = true
          start()
        }
      return relay(input, mirror)
    } catch (e: RenderRunRefused) {
      stderr.println("render-run exec: the guest refused: ${e.message}")
      return FAILED
    } catch (e: IOException) {
      // The guest went away mid-session, as it does when it ends one (a sync it refused): a reset
      // or a broken pipe rather than a clean end of stream.
      stderr.println("render-run exec: the render guest connection failed: ${e.message}")
      return FAILED
    } finally {
      runCatching { channel.close() }
    }
  }

  private class RenderRunRefused(message: String) : Exception(message)

  private class Plan(
    /** Read-only file inputs: path → sha. */
    val files: Map<String, String>,
    /** Read-only directory inputs: path → (rel → sha). */
    val dirs: Map<String, Map<String, String>>,
    /** The work directory's files now: rel → sha. */
    val work: Map<String, String>,
    /** Every file to offer the guest, by sha. */
    val bySha: Map<String, File>,
  )

  private fun plan(root: File): Plan {
    val jdk = SandboxPolicy.jdkOf(File(command.first()))
    // An `@argfile` is itself an input the JVM opens, beside the paths it lists.
    val argfiles = command.drop(1).mapNotNull(::argfilePath).map { it.path }
    val tokens = command + argfiles + command.drop(1).flatMap(::argfileTokens)
    val bySha = linkedMapOf<String, File>()
    var total = 0L
    fun hash(file: File): String {
      total += file.length()
      check(total <= MAX_UPLOAD_BYTES) { "the command's inputs exceed $MAX_UPLOAD_BYTES bytes" }
      return RenderWire.sha256(file).also { bySha.putIfAbsent(it, file) }
    }
    val files = linkedMapOf<String, String>()
    val dirs = linkedMapOf<String, Map<String, String>>()
    for (path in SandboxPolicy.pathsIn(tokens).map { it.absoluteFile.normalize() }.sorted()) {
      val p = path.path
      when {
        p == root.path || p.startsWith(root.path + "/") -> continue // in the work directory
        root.path.startsWith("$p/") -> continue // an ancestor of the work directory
        jdk != null && (path == jdk || p.startsWith(jdk.path + "/")) -> continue
        RenderRunServer.RESERVED.any { p == it || p.startsWith("$it/") } -> continue
        provided.any { p == it.path || p.startsWith(it.path + "/") } -> continue
        dirs.keys.any { p.startsWith("$it/") } || files.containsKey(p) -> continue
        path.isFile -> files[p] = hash(path)
        path.isDirectory -> dirs[p] = regularFiles(path).mapValues { (_, f) -> hash(f) }
      }
    }
    val work = regularFiles(root).mapValues { (_, f) -> hash(f) }
    return Plan(files, dirs, work, bySha)
  }

  /** The file an `@argfile` argument names (absolute, existing, not too large), or null. */
  private fun argfilePath(arg: String): File? {
    if (!arg.startsWith("@") || arg.startsWith("@@")) return null
    val file = File(arg.substring(1))
    return file.takeIf { it.isAbsolute && it.isFile && it.length() <= MAX_ARGFILE_BYTES }
  }

  /**
   * Sends the manifest ahead of `exec` as `stage` frames of at most about [STAGE_FRAME_BYTES] each,
   * splitting a large directory across frames, so no manifest the limits allow outgrows a frame.
   */
  private fun stageManifest(plan: Plan, root: File, send: (JsonObject) -> Unit) {
    val files = mutableListOf<JsonObject>()
    val work = mutableListOf<JsonObject>()
    val dirs = mutableListOf<JsonObject>()
    var bytes = 0
    fun flush() {
      if (files.isEmpty() && work.isEmpty() && dirs.isEmpty()) return
      send(
        buildJsonObject {
          put("op", "stage")
          put("files", JsonArray(files.toList()))
          put("work", JsonArray(work.toList()))
          put("dirs", JsonArray(dirs.toList()))
        },
      )
      files.clear()
      work.clear()
      dirs.clear()
      bytes = 0
    }
    fun room(entry: Int) {
      if (bytes + entry > STAGE_FRAME_BYTES) flush()
      bytes += entry
    }
    for ((path, sha) in plan.files) {
      room(path.length + ENTRY_OVERHEAD)
      files += buildJsonObject {
        put("path", path)
        put("sha", sha)
      }
    }
    for ((rel, sha) in plan.work) {
      room(rel.length + ENTRY_OVERHEAD)
      work += buildJsonObject {
        put("rel", rel)
        put("sha", sha)
        put("x", File(root, rel).canExecute())
      }
    }
    for ((path, children) in plan.dirs) {
      var part = mutableListOf<JsonObject>()
      fun addPart() {
        if (part.isEmpty()) return
        dirs += buildJsonObject {
          put("path", path)
          put("files", JsonArray(part))
        }
        part = mutableListOf()
      }
      for ((rel, sha) in children) {
        val entry = rel.length + ENTRY_OVERHEAD
        if (bytes + entry > STAGE_FRAME_BYTES) {
          addPart()
          flush()
        }
        bytes += entry
        part += buildJsonObject {
          put("rel", rel)
          put("sha", sha)
        }
      }
      addPart()
    }
    flush()
  }

  /** The tokens of an `@argfile` argument (Java's launcher syntax), or none. */
  private fun argfileTokens(arg: String): List<String> =
    argfilePath(arg)?.let { tokenize(it.readText()) }.orEmpty()

  /** Regular files under [dir], by relative path; symbolic links are not followed. */
  private fun regularFiles(dir: File): Map<String, File> {
    val out = sortedMapOf<String, File>()
    val base = dir.toPath()
    Files.walkFileTree(
      base,
      object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult =
          if (d != base && base.relativize(d).toString() == WorkdirMirror.INCOMING_DIR) {
            FileVisitResult.SKIP_SUBTREE
          } else FileVisitResult.CONTINUE

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          if (attrs.isRegularFile) {
            check(out.size < MAX_DIR_FILES) { "$dir has more than $MAX_DIR_FILES files" }
            out[base.relativize(file).joinToString("/")] = file.toFile()
          }
          return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
          FileVisitResult.CONTINUE
      },
    )
    return out
  }

  private fun sendChanges(mirror: WorkdirMirror, output: DataOutputStream) {
    val written = mutableListOf<Triple<String, String, Boolean>>()
    val deleted = mutableListOf<String>()
    for (change in mirror.changes()) {
      when (change) {
        is WorkdirMirror.Change.Delete -> deleted += change.rel
        is WorkdirMirror.Change.Write -> {
          val sha = runCatching { RenderWire.sha256(change.file) }.getOrNull() ?: continue
          sendFile(output, sha, change.file) { frame -> RenderWire.write(output, frame) }
          written += Triple(change.rel, sha, change.file.canExecute())
        }
      }
    }
    if (written.isEmpty() && deleted.isEmpty()) return
    RenderWire.write(
      output,
      buildJsonObject {
        put("t", "sync")
        put(
          "files",
          buildJsonArray {
            written.forEach { (rel, sha, x) ->
              add(
                buildJsonObject {
                  put("rel", rel)
                  put("sha", sha)
                  put("x", x)
                },
              )
            }
          },
        )
        put("deleted", buildJsonArray { deleted.forEach { add(it) } })
      },
    )
  }

  /** Streams [file] as `put` frames under [sha], each handed to [send]. */
  private fun sendFile(
    output: DataOutputStream,
    sha: String,
    file: File,
    send: (JsonObject) -> Unit,
  ) {
    file.inputStream().use { stream ->
      val chunk = ByteArray(RenderWire.CHUNK)
      while (true) {
        val n = stream.readNBytes(chunk, 0, chunk.size)
        val last = n < chunk.size
        send(
          buildJsonObject {
            put("op", "put")
            put("t", "put")
            put("sha", sha)
            put("data", Base64.getEncoder().encodeToString(chunk.copyOf(n)))
            put("last", last)
          },
        )
        if (last) break
      }
    }
  }

  /** Relays the guest's frames until it reports the exit; returns the exit code. */
  private fun relay(input: DataInputStream, mirror: WorkdirMirror): Int {
    var assembling: Pair<String, FileOutputStream>? = null
    var part: File? = null
    while (true) {
      val frame = RenderWire.read(input) ?: break
      when (frame["t"]?.jsonPrimitive?.contentOrNull) {
        "out" -> {
          stdout.write(Base64.getDecoder().decode(frame.text("b")))
          stdout.flush()
        }
        "err" -> {
          stderr.write(Base64.getDecoder().decode(frame.text("b")))
          stderr.flush()
        }
        "file" -> {
          val rel = frame.text("rel")
          if (frame["first"]?.jsonPrimitive?.booleanOrNull == true) {
            assembling?.second?.close()
            part?.delete()
            part = mirror.incomingFile()
            assembling = rel to FileOutputStream(part)
          }
          val (current, out) = assembling ?: continue
          if (current != rel) continue
          out.write(Base64.getDecoder().decode(frame.text("data")))
          if (frame["last"]?.jsonPrimitive?.booleanOrNull == true) {
            out.close()
            val x = frame["x"]?.jsonPrimitive?.booleanOrNull == true
            if (!mirror.apply(rel, part!!, executable = x)) {
              stderr.println("render-run exec: refused the guest's write to $rel")
            }
            assembling = null
            part = null
          }
        }
        "del" -> mirror.delete(frame.text("rel"))
        "exit" -> {
          stdout.flush()
          return frame["code"]?.jsonPrimitive?.intOrNull ?: FAILED
        }
      }
    }
    stderr.println("render-run exec: the render guest closed the session without an exit status")
    return FAILED
  }

  private fun request(
    input: DataInputStream,
    output: DataOutputStream,
    frame: JsonObject,
  ): JsonObject {
    RenderWire.write(output, frame)
    val reply = RenderWire.read(input) ?: throw RenderRunRefused("the guest closed the connection")
    if (reply["ok"]?.jsonPrimitive?.booleanOrNull != true) {
      throw RenderRunRefused(reply["error"]?.jsonPrimitive?.contentOrNull ?: "no reason given")
    }
    return reply
  }

  private fun JsonObject.text(name: String): String =
    this[name]?.jsonPrimitive?.contentOrNull ?: throw IOException("frame without $name")

  companion object {
    /** The exit code when the guest refused or vanished, as `env` uses for "could not run". */
    const val FAILED: Int = 125
    const val MAX_UPLOAD_BYTES: Long = 8L * 1024 * 1024 * 1024
    const val MAX_ARGFILE_BYTES: Long = 4L * 1024 * 1024
    const val MAX_DIR_FILES: Int = 50_000

    /** SHA-256s per `have` query: about 1.4 MB, well inside [RenderWire.MAX_FRAME]. */
    private const val HAVE_BATCH: Int = 20_000

    /** A `stage` frame's manifest budget, well inside [RenderWire.MAX_FRAME]. */
    private const val STAGE_FRAME_BYTES: Int = 1024 * 1024

    /** A manifest entry's JSON beyond its path: the SHA-256, the keys, the punctuation. */
    private const val ENTRY_OVERHEAD: Int = 120

    /** Splits an argfile as the Java launcher does: whitespace, with quotes grouping. */
    internal fun tokenize(text: String): List<String> {
      val out = mutableListOf<String>()
      val current = StringBuilder()
      var quote: Char? = null
      var inToken = false
      for (c in text) {
        when {
          quote != null && c == quote -> quote = null
          quote != null -> current.append(c)
          c == '"' || c == '\'' -> {
            quote = c
            inToken = true
          }
          c.isWhitespace() -> {
            if (inToken) out += current.toString()
            current.clear()
            inToken = false
          }
          else -> {
            current.append(c)
            inToken = true
          }
        }
      }
      if (inToken) out += current.toString()
      return out
    }
  }
}

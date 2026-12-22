package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.io.composeAiCacheDir
import ee.schimke.composeai.simulator.scenario.SessionInputs
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A running simulator's control channel, open to more than whoever launched it: an agent joins the
 * session a person has in their IDE or on their desktop (`android-simulator attach`, the MCP
 * server's `simulator_attach`), and both drive it.
 *
 * Every launch with a control channel has one: a Unix socket in [dir], which only its owner can
 * enter, speaking the channel's own JSON lines. Commands of every client join the launcher's in one
 * stream, each under an id of this share's, so each reply goes back to the client that asked;
 * events go to all. A client that joins late is first told what it missed ([replay]): the launch
 * and what is ready. Each side is told what the other does, as `input` events ([SessionInputs]).
 *
 * `ANDROID_SIMULATOR_SHARE=0` turns it off.
 */
internal class LocalShare(
  /** A line for whoever launched the simulator; null when that is a window alone. */
  private val owner: ((String) -> Unit)?,
  private val pid: Long = ProcessHandle.current().pid(),
  private val dir: File = dir(),
) : AutoCloseable {

  private val commands = LinkedBlockingQueue<ByteArray>(MAX_QUEUED)
  private val clients = CopyOnWriteArrayList<Client>()
  private val pending = ConcurrentHashMap<String, Pending>()
  private val inputs = SessionInputs()
  private val clientIds = AtomicLong(1)
  private val wireIds = AtomicLong(1)
  private val closed = AtomicBoolean(false)
  private val socket = File(dir, "$pid.sock")
  private val about = File(dir, "$pid.json")
  @Volatile private var server: ServerSocketChannel? = null

  /** What a client that joins now has missed, by what it is about: the latest of each. */
  private val replay = LinkedHashMap<String, String>()

  /** Told as a client joins or leaves, by the name it gave. */
  @Volatile var onClient: (name: String, joined: Boolean) -> Unit = { _, _ -> }

  private class Pending(
    /** Null for the launcher's own command, whose reply is the launcher's. */
    val client: Client?,
    val id: JsonElement?,
    val command: JsonObject,
  )

  private inner class Client(val channel: SocketChannel) {
    val key = "client ${clientIds.getAndIncrement()}"
    @Volatile var name = AGENT
    private val out = LinkedBlockingQueue<String>(MAX_QUEUED)

    /** Queued, not sent here: one slow client must not hold up the simulator or the others. */
    fun send(line: String) {
      if (!out.offer(line)) runCatching { channel.close() }
    }

    private val writer =
      thread(name = "share-client-out", isDaemon = true, start = false) {
        runCatching {
          while (true) {
            val line = out.take()
            if (line === LAST_LINE) break
            channel.send("$line\n".toByteArray())
          }
        }
      }

    fun start() = writer.start()

    /** Ends the writer where it waits: closing the socket does not wake it from its queue. */
    fun stop() = writer.interrupt()

    /**
     * Its input has ended, which a client that only piped its commands in says at once: the replies
     * it is still owed go out, then the writer ends.
     */
    fun finish() {
      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OWED_MILLIS)
      while (
        writer.isAlive && pending.values.any { it.client === this } && System.nanoTime() < deadline
      ) {
        Thread.sleep(OWED_POLL_MILLIS)
      }
      out.offer(LAST_LINE)
      writer.join(FLUSH_MILLIS)
    }
  }

  /** Opens the socket, naming the session [name] for `attach` to list; false where it cannot. */
  fun open(name: String): Boolean = runCatching {
    SimulatorSession.ownerOnlyDir(dir)
    socket.delete()
    val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    server = channel
    channel.bind(UnixDomainSocketAddress.of(socket.toPath()))
    runCatching {
      Files.setPosixFilePermissions(socket.toPath(), PosixFilePermissions.fromString("rw-------"))
    }
    about.writeText(
      buildJsonObject {
        put("name", name)
        put("pid", pid)
        put("directory", File("").absolutePath)
        put("startedAtEpochMillis", System.currentTimeMillis())
      }
        .toString(),
    )
    Runtime.getRuntime().addShutdownHook(Thread { close() })
    thread(name = "share-accept", isDaemon = true) {
      while (!closed.get()) {
        val client = runCatching { channel.accept() }.getOrNull() ?: break
        thread(name = "share-client", isDaemon = true) { serve(client) }
      }
    }
  }
    .onFailure { close() }
    .isSuccess

  private fun serve(channel: SocketChannel) {
    val client = Client(channel)
    try {
      val lines = Channels.newInputStream(channel).bufferedReader(Charsets.UTF_8)
      val hello = lines.readLine()?.let(::parse) ?: return
      client.name = cleanName(hello.text("name")) ?: AGENT
      client.start()
      synchronized(replay) {
        replay.values.forEach(client::send)
        clients += client
      }
      announce(client, joined = true)
      while (true) {
        val line = lines.readLine() ?: break
        if (line.isNotBlank() && !command(client, line)) break
      }
      client.finish()
    } catch (_: java.io.IOException) {
      // The client went away.
    } finally {
      if (clients.remove(client)) announce(client, joined = false)
      pending.values.removeIf { it.client === client }
      client.stop()
      runCatching { channel.close() }
    }
  }

  private fun announce(client: Client, joined: Boolean) {
    broadcast(
      buildJsonObject {
        put("event", "agent")
        put("state", if (joined) "joined" else "left")
        put("name", client.name)
      }
        .toString(),
      except = client,
    )
    runCatching { onClient(client.name, joined) }
  }

  /** [client]'s command, into the stream; false when it leaves. */
  private fun command(client: Client, line: String): Boolean {
    val command = parse(line)
    if (command == null) {
      client.send(failure(null, "a command is one JSON object a line"))
      return true
    }
    // Leaving the session, not ending it: that is for whoever launched it.
    if (command.text("cmd") == "quit") {
      client.send(
        buildJsonObject {
          command["id"]?.let { put("id", it) }
          put("ok", true)
          put("result", "detached")
        }
          .toString(),
      )
      return false
    }
    if (command.text("cmd") == "hosts" && HOST_ANSWERS.any { it in command }) {
      client.send(
        failure(
          command["id"],
          "which hosts the app may reach is for whoever launched it to answer",
        ),
      )
      return true
    }
    val wire = "$ID_PREFIX${wireIds.getAndIncrement()}"
    pending[wire] = Pending(client, command["id"], command)
    val sent = JsonObject(command + ("id" to JsonPrimitive(wire))).toString()
    if (!commands.offer("$sent\n".toByteArray())) {
      pending.remove(wire)
      client.send(failure(command["id"], "too many commands queued"))
    }
    return true
  }

  /** A command of the launcher's own, noted for the others as it goes by. */
  fun ownerCommand(line: String) {
    if (clients.isEmpty()) return
    val command = parse(line) ?: return
    val id = (command["id"] as? JsonPrimitive)?.contentOrNull
    if (id == null) {
      tell(null, HOST, command, null)
    } else if (pending.size < MAX_QUEUED) {
      pending["$OWNER$id"] = Pending(null, command["id"], command)
    }
  }

  /** What the person at the session's window did: a command its shell sent for them. */
  fun person(line: String) {
    if (clients.isEmpty() && owner == null) return
    val command = parse(line) ?: return
    if (command.text("cmd") in PERSON) tell(null, "person", command, null)
  }

  /**
   * A line the simulator printed. True when it answers a client, which has it: the launcher never
   * asked, and is not shown it.
   */
  fun line(line: String): Boolean {
    if (line.contains(ID_PREFIX)) {
      val reply = parse(line)
      val asked = reply?.text("id")?.takeIf { it.startsWith(ID_PREFIX) }
      if (reply != null && asked != null) {
        // Answered after its client left: nobody's.
        val p = pending[asked] ?: return true
        // With the client's own id, or with none where it gave none.
        val own = if (p.id != null) reply + ("id" to p.id) else reply - "id"
        p.client?.send(JsonObject(own).toString())
        // Only once its reply is queued: a client that is leaving waits for this.
        pending.remove(asked)
        if (reply.ok()) tell(p.client, AGENT_BY, p.command, reply)
        return true
      }
    }
    if (line.contains("\"event\"")) {
      val event = parse(line)
      if (event?.text("event") != null) {
        synchronized(replay) {
          remember(event, line)
          clients.forEach { it.send(line) }
        }
        return false
      }
    }
    if (clients.isNotEmpty() && pending.keys.any { it.startsWith(OWNER) }) {
      val reply = parse(line)
      val id = (reply?.get("id") as? JsonPrimitive)?.contentOrNull
      val p = id?.let { pending.remove("$OWNER$it") }
      if (p != null && reply!!.ok()) tell(null, HOST, p.command, reply)
    }
    return false
  }

  private fun remember(event: JsonObject, line: String) {
    val name = event.text("event")!!
    if (name !in REPLAYED) return
    val device = event.text("device").orEmpty()
    when (name) {
      "exited" -> listOf("ready", "started").forEach { replay.remove("$it $device") }
      // Latest last, so a client hears them in the order they happened.
      else ->
        "$name $device"
          .let { key ->
            replay.remove(key)
            replay[key] = line
          }
    }
  }

  /** Tells everyone but who did it what [command] did. */
  private fun tell(from: Client?, by: String, command: JsonObject, reply: JsonObject?) {
    val device = command.text("device") ?: reply?.text("device")
    val done =
      inputs.describe(from?.key ?: by, device, command, reply?.get("result") as? JsonObject)
        ?: return
    broadcast(
      buildJsonObject {
        put("event", "input")
        device?.let { put("device", it) }
        put("by", by)
        from?.let { put("name", it.name) }
        done.forEach { (k, v) -> put(k, v) }
      }
        .toString(),
      except = from,
      // The launcher knows what it did itself.
      owner = by != HOST,
    )
  }

  private fun broadcast(line: String, except: Client?, owner: Boolean = true) {
    clients.forEach { if (it !== except) it.send(line) }
    if (owner) this.owner?.invoke(line)
  }

  /**
   * The commands of the launcher, read from [own], and of every client, as one stream; it ends when
   * [own] does. With no [own] it never ends: a window's session ends with its window.
   */
  fun input(own: InputStream?): InputStream {
    if (own != null) {
      thread(name = "share-stdin", isDaemon = true) {
        runCatching {
          own.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            ownerCommand(line)
            commands.put("$line\n".toByteArray())
          }
        }
        commands.put(END)
      }
    }
    return Merged()
  }

  private inner class Merged : InputStream() {
    private var line = ByteArray(0)
    private var at = 0
    private var ended = false

    override fun read(): Int {
      val one = ByteArray(1)
      return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      while (at == line.size) {
        if (ended) return -1
        line = commands.take()
        at = 0
        if (line === END) ended = true
      }
      val n = minOf(len, line.size - at)
      line.copyInto(b, off, at, at + n)
      at += n
      return n
    }

    override fun available(): Int = line.size - at
  }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    runCatching { server?.close() }
    clients.forEach { runCatching { it.channel.close() } }
    socket.delete()
    about.delete()
  }

  /** What prints whole lines to [to] as they come, but for the ones [line] keeps. */
  private inner class Tap(private val to: OutputStream) : OutputStream() {
    private val buffer = java.io.ByteArrayOutputStream()

    @Synchronized
    override fun write(b: Int) {
      if (b == '\n'.code) end() else buffer.write(b)
    }

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
      var from = off
      for (i in off until off + len) {
        if (b[i] == '\n'.code.toByte()) {
          buffer.write(b, from, i - from)
          end()
          from = i + 1
        }
      }
      buffer.write(b, from, off + len - from)
    }

    private fun end() {
      val bytes = buffer.toByteArray()
      buffer.reset()
      if (line(bytes.toString(Charsets.UTF_8).trimEnd('\r'))) return
      synchronized(to) {
        to.write(bytes)
        to.write('\n'.code)
        to.flush()
      }
    }

    override fun flush() = to.flush()
  }

  /** A session others can join, as `attach --list` prints it. */
  data class Running(
    val pid: Long,
    val name: String,
    val directory: String?,
    val startedAt: Long?,
  ) {
    fun json(): JsonObject = buildJsonObject {
      put("pid", pid)
      put("name", name)
      directory?.let { put("directory", it) }
      startedAt?.let { put("startedAtEpochMillis", it) }
    }
  }

  companion object {
    const val AGENT = "Agent"
    /** `0` keeps this launch to whoever started it. */
    const val SHARE_ENV = "ANDROID_SIMULATOR_SHARE"
    /** What to call the session, for a launcher that has a name for it (`start --session`). */
    const val NAME_ENV = "ANDROID_SIMULATOR_SESSION_NAME"
    private const val ID_PREFIX = "share-"
    private const val OWNER = "owner:"
    /** The launcher's channel: an IDE's view, or the agent that launched it. */
    private const val HOST = "host"
    private const val AGENT_BY = "agent"
    private val HOST_ANSWERS = listOf("allow", "deny", "forget")
    /** What a shell sends for a person's hand; the rest of its commands are its own. */
    private val PERSON =
      setOf(
        "touch",
        "tap",
        "longPress",
        "swipe",
        "key",
        "text",
        "back",
        "home",
        "rotate",
        "posture",
        "fold",
        "touchpad",
      )
    private const val MAX_QUEUED = 10_000
    private const val MAX_NAME = 40
    /** How long a client whose input ended is kept for the replies it is owed. */
    private const val OWED_MILLIS = 60_000L
    private const val OWED_POLL_MILLIS = 20L
    private const val FLUSH_MILLIS = 2_000L
    /** Ends a client's writer; compared by identity, so no line is taken for it. */
    private val LAST_LINE = String(charArrayOf())
    private val END = ByteArray(0)
    private val REPLAYED =
      setOf("launch", "started", "ready", "device", "installed", "installFailed", "exited")

    fun dir(): File = File(composeAiCacheDir("simulator"), "shared")

    fun enabled(env: Map<String, String> = System.getenv()): Boolean = env[SHARE_ENV] != "0"

    /**
     * Opens this process's own control channel, its stdin and stdout, to others: from here on
     * [System.in] carries their commands too, and [System.out] keeps back the answers to them.
     */
    fun ofStdio(name: String): LocalShare? {
      if (!enabled()) return null
      val out = System.out
      val share =
        LocalShare(
          owner = { line ->
            synchronized(out) {
              out.println(line)
              out.flush()
            }
          },
        )
      if (!share.open(System.getenv(NAME_ENV) ?: name)) return null
      System.setIn(share.input(System.`in`))
      System.setOut(PrintStream(share.Tap(out), true, Charsets.UTF_8))
      return share
    }

    /** For a window's session, which has no other channel: a person's, and whoever joins them. */
    fun ofWindow(name: String): LocalShare? {
      if (!enabled()) return null
      val share = LocalShare(owner = null)
      return share.takeIf { it.open(System.getenv(NAME_ENV) ?: name) }
    }

    /** The sessions running now, the latest first. What a killed one left behind is removed. */
    fun running(dir: File = dir()): List<Running> =
      dir
        .listFiles { f -> f.name.endsWith(".sock") }
        .orEmpty()
        .mapNotNull { socket ->
          val pid = socket.name.removeSuffix(".sock").toLongOrNull() ?: return@mapNotNull null
          val about = File(dir, "$pid.json")
          if (!ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) {
            socket.delete()
            about.delete()
            return@mapNotNull null
          }
          val json = runCatching { parse(about.readText()) }.getOrNull() ?: return@mapNotNull null
          Running(
            pid,
            json.text("name") ?: "$pid",
            json.text("directory"),
            (json["startedAtEpochMillis"] as? JsonPrimitive)?.longOrNull,
          )
        }
        .sortedByDescending { it.startedAt ?: 0 }

    fun connect(pid: Long, name: String, dir: File = dir()): SocketChannel {
      val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
      try {
        channel.connect(UnixDomainSocketAddress.of(File(dir, "$pid.sock").toPath()))
        val hello = buildJsonObject { put("name", name) }
        channel.send("$hello\n".toByteArray())
        return channel
      } catch (e: java.io.IOException) {
        channel.close()
        throw e
      }
    }

    /**
     * All of [bytes]. Not over `Channels.newOutputStream`, which before Java 19 waits for a read
     * under way on the same channel to finish.
     */
    fun SocketChannel.send(bytes: ByteArray) {
      val buffer = java.nio.ByteBuffer.wrap(bytes)
      while (buffer.hasRemaining()) write(buffer)
    }

    private fun parse(line: String): JsonObject? = runCatching {
      Json.parseToJsonElement(line) as? JsonObject
    }
      .getOrNull()

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.ok() = (this["ok"] as? JsonPrimitive)?.booleanOrNull == true

    private fun failure(id: JsonElement?, error: String) = buildJsonObject {
      id?.let { put("id", it) }
      put("ok", false)
      put("error", error)
    }
      .toString()

    fun cleanName(name: String?): String? =
      name?.filter { !it.isISOControl() }?.trim()?.take(MAX_NAME)?.ifEmpty { null }
  }
}

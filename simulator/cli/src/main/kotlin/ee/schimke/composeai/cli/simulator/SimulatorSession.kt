package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.io.composeAiCacheDir
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.OutputStreamWriter
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Built-in background session daemon and one-shot CLI client for driving `android-simulator` from
 * shell tools without MCP or a custom stdio harness:
 * - `android-simulator start [--session <name>] [<launch flags...>]`: starts a background daemon
 *   owning `--control stdio`, waits until all launched apps report `ready`, and prints JSON.
 * - `android-simulator cmd [--session <name>] [--device <dev>] <cmd> [--key value ...]`: sends one
 *   command, demultiplexing unsolicited async events and returning the `id`-matched reply JSON.
 * - `android-simulator events [--session <name>] [--since <seq>] [--device <dev>] [--event
 *   <type>]`: reads buffered async events (`ready`, `activity`, `datalayer`, etc.).
 * - `android-simulator logs [--session <name>] [--device <dev>] [--tail <n>]`: reads recent stderr
 *   / logcat lines.
 * - `android-simulator stop [--session <name> | --all]`: stops a running session (or all).
 * - `android-simulator sessions`: lists active sessions.
 */
internal object SimulatorSession {

  const val DEFAULT_SESSION = "default"
  private const val DEFAULT_START_TIMEOUT_MS = 180_000L

  /**
   * How long `stop` (and a `start` behind one) waits for a session to go: its daemon gives the
   * simulator 3 s to exit, then 2 s after a destroy.
   */
  internal const val STOP_TIMEOUT_MS = 15_000L
  private const val DEFAULT_CMD_TIMEOUT_MS = 30_000L
  private const val MAX_EVENTS = 1_000
  private const val MAX_LOGS = 2_000
  private val SESSION_NAME = Regex("[A-Za-z0-9._-]+")

  private val json = Json { ignoreUnknownKeys = true }

  /** Keys whose CLI flag values should always be kept as JSON strings (e.g. `--text 1234`). */
  private val STRING_KEYS =
    setOf(
      "action",
      "cls",
      "command",
      "component",
      "contentDescription",
      "desc",
      "descContains",
      "device",
      "email",
      "from",
      "id",
      "key",
      "label",
      "name",
      "package",
      "password",
      "path",
      "query",
      "ref",
      "resourceId",
      "text",
      "textContains",
      "to",
      "uri",
      "value",
    )

  /**
   * CLI distribution system properties forwarded when spawning the session daemon and simulator.
   */
  private val FORWARDED_SYSTEM_PROPERTIES =
    listOf(
      "composeai.cli.appHome",
      "composeai.cli.launcher",
      "composeai.cli.skikoDir",
      "composeai.cli.libSimulatorDir",
      "composeai.cli.libDex2jarDir",
      "composeai.cli.libRcjvmDir",
    )

  internal fun forwardedJvmArgs(
    includeX11Opens: Boolean,
    properties: (String) -> String? = System::getProperty,
    osName: String = System.getProperty("os.name").orEmpty(),
  ): List<String> = buildList {
    for (key in FORWARDED_SYSTEM_PROPERTIES) {
      val value = properties(key)?.takeIf { it.isNotBlank() } ?: continue
      add("-D$key=$value")
    }
    if (includeX11Opens && osName.startsWith("Linux")) {
      add("--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED")
    }
  }

  fun sessionsDir(): File = File(composeAiCacheDir("simulator"), "sessions")

  /**
   * [dir], made and kept the owner's alone (0700) where permissions are POSIX: it holds each
   * session's control socket, which drives a running simulator, and its daemon log. Without this
   * the socket's mode follows the umask, so a group-writable umask (002) would let the group
   * connect.
   */
  internal fun ownerOnlyDir(dir: File): File {
    dir.mkdirs()
    runCatching {
      java.nio.file.Files.setPosixFilePermissions(
        dir.toPath(),
        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
      )
    }
    return dir
  }

  fun socketFile(name: String, dir: File = sessionsDir()): File = File(dir, "$name.sock")

  fun logFile(name: String, dir: File = sessionsDir()): File = File(dir, "$name.daemon.log")

  internal fun validateSessionName(name: String): String {
    require(SESSION_NAME.matches(name)) {
      "invalid --session name '$name' (use letters, digits, '.', '_' or '-')"
    }
    return name
  }

  /** Entry point for `android-simulator start|cmd|events|logs|stop|sessions|session-daemon`. */
  fun runVerb(verb: String, args: List<String>, dir: File = sessionsDir()) {
    when (verb) {
      "start" -> runStart(args, dir)
      "cmd" -> runCmd(args, dir)
      "events" -> runEvents(args, dir)
      "logs" -> runLogs(args, dir)
      "stop" -> runStop(args, dir)
      "sessions" -> runSessions(args, dir)
      "session-daemon" -> Daemon.main(args.toTypedArray())
      else -> fail("unknown session verb: $verb")
    }
  }

  private fun runStart(args: List<String>, dir: File) {
    if ("--help" in args || "-h" in args) {
      println(START_USAGE)
      return
    }
    var sessionName = DEFAULT_SESSION
    var timeoutMs = DEFAULT_START_TIMEOUT_MS
    var window = false
    val launchArgs = mutableListOf<String>()
    var i = 0
    while (i < args.size) {
      val arg = args[i]
      when {
        arg == "--session" && i + 1 < args.size -> {
          sessionName = validateSessionName(args[i + 1])
          i += 2
        }
        arg.startsWith("--session=") -> {
          sessionName = validateSessionName(arg.removePrefix("--session="))
          i++
        }
        arg == "--timeout" && i + 1 < args.size -> {
          timeoutMs =
            args[i + 1].toLongOrNull()?.takeIf { it > 0 }
              ?: fail("invalid --timeout: ${args[i + 1]}")
          i += 2
        }
        arg.startsWith("--timeout=") -> {
          val raw = arg.removePrefix("--timeout=")
          timeoutMs = raw.toLongOrNull()?.takeIf { it > 0 } ?: fail("invalid --timeout: $raw")
          i++
        }
        arg == "--window" -> {
          window = true
          launchArgs += arg
          i++
        }
        else -> {
          launchArgs += arg
          i++
        }
      }
    }
    if (launchArgs.any { it == "--server" || it.startsWith("--server=") }) {
      // A session on a deployed service: `remote run` speaks the same `--control stdio`.
      launchArgs.addAll(0, listOf("remote", "run"))
    } else {
      if (launchArgs.none { it == "--control" || it.startsWith("--control=") }) {
        launchArgs += listOf("--control", "stdio")
      }
      if (!window && "--headless" !in launchArgs) {
        launchArgs += "--headless"
      }
    }

    ownerOnlyDir(dir)
    val socket = socketFile(sessionName, dir)
    if (socket.exists()) {
      // A session still stopping (a `stop` just returned, or another client's) is waited out: its
      // daemon deletes the socket when its simulator has gone, and would delete this one's. Then
      // ask again: another client's `start` may have put a session there meanwhile.
      fun probe() = runCatching {
        request(socket, buildJsonObject { put("op", "status") })
      }
        .getOrNull()
      var status = probe()
      if (status?.get("stopping")?.jsonPrimitive?.booleanOrNull == true) {
        if (!awaitStopped(socket, STOP_TIMEOUT_MS)) {
          fail("session '$sessionName' is still stopping after ${STOP_TIMEOUT_MS / 1000} s")
        }
        status = if (socket.exists()) probe() else null
      }
      val alive = status != null
      if (alive) {
        fail(
          "session '$sessionName' is already running; stop it with `android-simulator stop" +
            (if (sessionName == DEFAULT_SESSION) "" else " --session $sessionName") +
            "` or pass `--session <other>`",
        )
      }
      socket.delete()
    }

    val daemonLog = logFile(sessionName, dir)
    daemonLog.delete()
    val javaBin =
      File(System.getProperty("java.home"), if (isWindows()) "bin/java.exe" else "bin/java")
        .absolutePath
    val daemonCommand = buildList {
      add(javaBin)
      add("-Xmx128m")
      addAll(forwardedJvmArgs(includeX11Opens = false))
      add("-cp")
      add(System.getProperty("java.class.path"))
      add(Daemon::class.java.name)
      add("--session")
      add(sessionName)
      add("--socket")
      add(socket.absolutePath)
      add("--")
      addAll(launchArgs)
    }
    val proc =
      ProcessBuilder(daemonCommand)
        .directory(File(System.getProperty("user.dir") ?: "."))
        .redirectOutput(ProcessBuilder.Redirect.appendTo(daemonLog))
        .redirectErrorStream(true)
        .redirectInput(ProcessBuilder.Redirect.from(File(if (isWindows()) "NUL" else "/dev/null")))
        .start()

    val connectDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
    while (System.nanoTime() < connectDeadline) {
      if (socket.exists()) {
        val ok = runCatching { request(socket, buildJsonObject { put("op", "status") }) }.isSuccess
        if (ok) break
      }
      if (!proc.isAlive) {
        val logTail = daemonLog.takeIf { it.isFile }?.readText()?.trim().orEmpty()
        fail("session daemon exited early (status ${proc.exitValue()}):\n$logTail")
      }
      Thread.sleep(100)
    }

    val response =
      try {
        request(
          socket,
          buildJsonObject {
            put("op", "waitReady")
            put("timeoutMs", timeoutMs)
          },
        )
      } catch (e: Exception) {
        val logTail = daemonLog.takeIf { it.isFile }?.readText()?.trim().orEmpty()
        fail("failed waiting for session '$sessionName': ${e.message}\n$logTail")
      }
    println(response.toString())
    if (response["ok"]?.jsonPrimitive?.booleanOrNull == false) exitProcess(1)
  }

  private fun runCmd(args: List<String>, dir: File) {
    if (args.isEmpty() || "--help" in args || "-h" in args) {
      println(CMD_USAGE)
      return
    }
    val parsed = parseCmdCliArgs(args)
    val socket = socketFile(parsed.session, dir)
    if (!socket.exists()) {
      fail(
        "no running session '${parsed.session}'; start one with `android-simulator start <apk>`",
      )
    }
    val response =
      try {
        request(
          socket,
          buildJsonObject {
            put("op", "cmd")
            put("command", parsed.command)
            put("timeoutMs", parsed.timeoutMs)
          },
        )
      } catch (e: Exception) {
        fail("session '${parsed.session}' command failed: ${e.message}")
      }
    println(response.toString())
    if (response["ok"]?.jsonPrimitive?.booleanOrNull == false) exitProcess(1)
  }

  private fun runEvents(args: List<String>, dir: File) {
    if ("--help" in args || "-h" in args) {
      println(EVENTS_USAGE)
      return
    }
    val session = validateSessionName(args.flagValue("--session") ?: DEFAULT_SESSION)
    val since = args.flagValue("--since")?.toLongOrNull() ?: 0L
    val device = args.flagValue("--device")
    val eventType = args.flagValue("--event")
    val clear = "--clear" in args
    val socket = socketFile(session, dir)
    if (!socket.exists()) fail("no running session '$session'")
    val response =
      request(
        socket,
        buildJsonObject {
          put("op", "events")
          put("since", since)
          device?.let { put("device", it) }
          eventType?.let { put("event", it) }
          if (clear) put("clear", true)
        },
      )
    println(response.toString())
  }

  private fun runLogs(args: List<String>, dir: File) {
    if ("--help" in args || "-h" in args) {
      println(LOGS_USAGE)
      return
    }
    val session = validateSessionName(args.flagValue("--session") ?: DEFAULT_SESSION)
    val device = args.flagValue("--device")
    val tail = args.flagValue("--tail")?.toIntOrNull() ?: 200
    val socket = socketFile(session, dir)
    if (!socket.exists()) fail("no running session '$session'")
    val response =
      request(
        socket,
        buildJsonObject {
          put("op", "logs")
          put("tail", tail)
          device?.let { put("device", it) }
        },
      )
    val lines = response["lines"]?.jsonArray.orEmpty()
    for (line in lines) {
      println(line.jsonPrimitive.content)
    }
  }

  private fun runStop(args: List<String>, dir: File) {
    if ("--help" in args || "-h" in args) {
      println(STOP_USAGE)
      return
    }
    val all = "--all" in args
    val targets =
      if (all) {
        dir
          .listFiles { f -> f.name.endsWith(".sock") }
          ?.map { it.name.removeSuffix(".sock") }
          ?.sorted()
          .orEmpty()
      } else {
        listOf(validateSessionName(args.flagValue("--session") ?: DEFAULT_SESSION))
      }
    val stopped = mutableListOf<String>()
    for (name in targets) {
      val socket = socketFile(name, dir)
      if (!socket.exists()) continue
      val ok = runCatching { request(socket, buildJsonObject { put("op", "stop") }) }.isSuccess
      if (ok) {
        // The daemon answers before it has stopped its simulator; stopped is when it has gone.
        if (!awaitStopped(socket, STOP_TIMEOUT_MS)) {
          fail("session '$name' did not stop within ${STOP_TIMEOUT_MS / 1000} s")
        }
        stopped += name
      } else {
        socket.delete()
      }
    }
    println(
      buildJsonObject {
        put("ok", true)
        put("stopped", buildJsonArray { stopped.forEach { add(JsonPrimitive(it)) } })
      }
        .toString(),
    )
  }

  private fun runSessions(args: List<String>, dir: File) {
    if ("--help" in args || "-h" in args) {
      println("Usage: android-simulator sessions")
      return
    }
    val sockets = dir.listFiles { f -> f.name.endsWith(".sock") }?.sortedBy { it.name }.orEmpty()
    val live = mutableListOf<JsonObject>()
    for (socket in sockets) {
      val status = runCatching {
        request(socket, buildJsonObject { put("op", "status") })
      }
        .getOrNull()
      if (status != null) {
        live += status
      } else {
        socket.delete()
      }
    }
    println(
      buildJsonObject {
        put("ok", true)
        put("sessions", JsonArray(live))
      }
        .toString(),
    )
  }

  internal data class ParsedCmdArgs(
    val session: String,
    val timeoutMs: Long,
    val command: JsonObject,
  )

  /**
   * Parses `android-simulator cmd [--session <name>] [--device <dev>] [--timeout <ms>] (<json> |
   * <cmd> [--key value | key=value | --flag]...)` into a control-channel JSON object.
   */
  internal fun parseCmdCliArgs(args: List<String>): ParsedCmdArgs {
    var session = DEFAULT_SESSION
    var timeoutMs = DEFAULT_CMD_TIMEOUT_MS
    var device: String? = null
    val rest = mutableListOf<String>()
    var i = 0
    while (i < args.size) {
      val arg = args[i]
      when {
        rest.isEmpty() && arg == "--session" && i + 1 < args.size -> {
          session = validateSessionName(args[i + 1])
          i += 2
        }
        rest.isEmpty() && arg.startsWith("--session=") -> {
          session = validateSessionName(arg.removePrefix("--session="))
          i++
        }
        rest.isEmpty() && arg == "--timeout" && i + 1 < args.size -> {
          timeoutMs =
            args[i + 1].toLongOrNull()?.takeIf { it > 0 }
              ?: fail("invalid --timeout: ${args[i + 1]}")
          i += 2
        }
        rest.isEmpty() && arg.startsWith("--timeout=") -> {
          val raw = arg.removePrefix("--timeout=")
          timeoutMs = raw.toLongOrNull()?.takeIf { it > 0 } ?: fail("invalid --timeout: $raw")
          i++
        }
        rest.isEmpty() && arg == "--device" && i + 1 < args.size -> {
          device = args[i + 1]
          i += 2
        }
        rest.isEmpty() && arg.startsWith("--device=") -> {
          device = arg.removePrefix("--device=")
          i++
        }
        else -> {
          rest += arg
          i++
        }
      }
    }
    if (rest.isEmpty()) fail("cmd requires a command name or JSON object (see `cmd --help`)")

    val first = rest.first()
    if (first.trimStart().startsWith("{")) {
      val parsed = runCatching {
        json.parseToJsonElement(first).jsonObject
      }
        .getOrElse { fail("invalid JSON command: ${it.message}") }
      val withDevice =
        if (device != null && "device" !in parsed) {
          JsonObject(parsed + ("device" to JsonPrimitive(device)))
        } else {
          parsed
        }
      return ParsedCmdArgs(session, timeoutMs, withDevice)
    }

    val fields = linkedMapOf<String, JsonElement>("cmd" to JsonPrimitive(first))
    if (device != null) fields["device"] = JsonPrimitive(device)
    val arrayKeys = ARRAY_KEYS_BY_CMD[first].orEmpty()
    fun putField(key: String, value: JsonElement) {
      if (key in arrayKeys) {
        val incoming = if (value is JsonArray) value.toList() else listOf(value)
        val existing = (fields[key] as? JsonArray)?.toList().orEmpty()
        fields[key] = JsonArray(existing + incoming)
      } else {
        fields[key] = value
      }
    }
    var j = 1
    while (j < rest.size) {
      val token = rest[j]
      when {
        token.startsWith("--") -> {
          val body = token.removePrefix("--")
          val eq = body.indexOf('=')
          if (eq > 0) {
            val key = body.substring(0, eq)
            val raw = body.substring(eq + 1)
            putField(key, parseValue(key, raw))
            j++
          } else {
            val next = rest.getOrNull(j + 1)
            if (next != null && !next.startsWith("--")) {
              putField(body, parseValue(body, next))
              j += 2
            } else {
              putField(body, JsonPrimitive(true))
              j++
            }
          }
        }
        '=' in token -> {
          val eq = token.indexOf('=')
          val key = token.substring(0, eq)
          val raw = token.substring(eq + 1)
          putField(key, parseValue(key, raw))
          j++
        }
        else -> {
          fail("unexpected argument '$token'; pass `--key value`, `key=value`, or raw JSON")
        }
      }
    }
    return ParsedCmdArgs(session, timeoutMs, JsonObject(fields))
  }

  private val ARRAY_KEYS_BY_CMD: Map<String, Set<String>> =
    mapOf("permissions" to setOf("grant", "deny"))

  internal fun defaultDeviceName(formFactor: String?): String =
    when (formFactor) {
      "wear" -> "watch"
      "glimmer" -> "glasses"
      "car" -> "car"
      "xr" -> "xr"
      else -> "phone"
    }

  private fun parseValue(key: String, raw: String): JsonElement {
    if (key in STRING_KEYS) return JsonPrimitive(raw)
    val trimmed = raw.trim()
    if (trimmed == "true") return JsonPrimitive(true)
    if (trimmed == "false") return JsonPrimitive(false)
    if (trimmed == "null") return JsonNull
    trimmed.toLongOrNull()?.let {
      return JsonPrimitive(it)
    }
    trimmed.toDoubleOrNull()?.let {
      return JsonPrimitive(it)
    }
    if (
      (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
        (trimmed.startsWith("[") && trimmed.endsWith("]"))
    ) {
      runCatching {
        return json.parseToJsonElement(trimmed)
      }
        .getOrNull()
    }
    return JsonPrimitive(raw)
  }

  internal fun request(socket: File, payload: JsonObject): JsonObject {
    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
      channel.connect(UnixDomainSocketAddress.of(socket.toPath()))
      val writer = PrintStream(Channels.newOutputStream(channel), true, Charsets.UTF_8)
      val reader = Channels.newInputStream(channel).bufferedReader(Charsets.UTF_8)
      writer.println(payload.toString())
      val line = reader.readLine() ?: error("session daemon closed connection")
      return json.parseToJsonElement(line).jsonObject
    }
  }

  /**
   * Waits for the stopping session on [socket] to go: its daemon deletes the socket once its
   * simulator has exited, and one that answers no more has gone. A daemon that answers but is not
   * stopping is another session, started in its place (by another client): the one waited for has
   * gone too. A socket that refuses connections is left as it is, as a new daemon may be binding it
   * (a `start` deletes a stale one before it launches). False when it is still stopping after
   * [timeoutMs].
   */
  internal fun awaitStopped(socket: File, timeoutMs: Long): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
      if (!socket.exists()) return true
      val status =
        runCatching { request(socket, buildJsonObject { put("op", "status") }) }.getOrNull()
          ?: return true
      if (status["stopping"]?.jsonPrimitive?.booleanOrNull != true) return true
      if (System.nanoTime() >= deadline) return false
      Thread.sleep(100)
    }
  }

  private fun isWindows() = System.getProperty("os.name").orEmpty().startsWith("Windows")

  private fun fail(message: String): Nothing {
    System.err.println("android-simulator: $message")
    exitProcess(1)
  }

  /**
   * Background process owning one simulator's `--control stdio` channel and serving requests over a
   * Unix domain socket.
   */
  internal class Daemon(
    private val sessionName: String,
    private val socketFile: File,
    private val processStarter: () -> Process,
  ) : Closeable {

    private val closed = AtomicBoolean(false)

    /**
     * Set as a `stop` is accepted, before it is answered: from then on the session says it is
     * stopping, even before [close] has begun, so a client's first look after the answer cannot
     * take it for a session started in its place.
     */
    private val stopping = AtomicBoolean(false)

    private fun isStopping() = stopping.get() || closed.get()

    /** Runs between a `stop`'s answer and [close]: a test holds that moment open. */
    internal var afterStopAnswered: () -> Unit = {}
    private val nextCommandId = AtomicLong(1)
    private val nextEventSeq = AtomicLong(1)
    private val pending = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private val readyFuture = CompletableFuture<JsonObject>()
    private val expectedApps = mutableSetOf<String>()
    private val readyByDevice = linkedMapOf<String, JsonObject>()
    private val events = ArrayDeque<JsonObject>()
    private val logs = ArrayDeque<String>()
    private val stateLock = Any()
    private val writeLock = Any()

    @Volatile private var process: Process? = null
    @Volatile private var stdinWriter: BufferedWriter? = null
    @Volatile private var serverChannel: ServerSocketChannel? = null
    @Volatile private var exitCode: Int? = null

    /** Starts the simulator process and binds the Unix domain socket. */
    fun start() {
      socketFile.parentFile?.let(::ownerOnlyDir)
      socketFile.delete()
      val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
      server.bind(UnixDomainSocketAddress.of(socketFile.toPath()))
      // The socket itself too, should it ever live in a directory others can enter.
      runCatching {
        java.nio.file.Files.setPosixFilePermissions(
          socketFile.toPath(),
          java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
        )
      }
      serverChannel = server

      val proc = processStarter()
      process = proc
      stdinWriter = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))

      thread(name = "sim-session-stdout-$sessionName", isDaemon = true) {
        try {
          proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
              handleStdoutLine(line)
            }
          }
        } catch (_: Exception) {
          // Process ended or stream closed.
        }
        val code = runCatching { proc.waitFor() }.getOrDefault(-1)
        exitCode = code
        val err = buildJsonObject {
          put("ok", false)
          put("error", "simulator exited with status $code")
          put("logs", buildJsonArray { tailLogs(null, 40).forEach { add(JsonPrimitive(it)) } })
        }
        readyFuture.complete(err)
        for ((id, future) in pending) {
          if (pending.remove(id, future)) {
            future.complete(err)
          }
        }
        close()
      }

      thread(name = "sim-session-stderr-$sessionName", isDaemon = true) {
        try {
          proc.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
              synchronized(stateLock) {
                logs.addLast(line)
                while (logs.size > MAX_LOGS) logs.removeFirst()
              }
            }
          }
        } catch (_: Exception) {
          // Process ended or stream closed.
        }
      }

      // Accepts until close() closes the server, the last thing it does: a client that connects
      // while the session stops is answered that it is stopping, not left unread in the backlog.
      thread(name = "sim-session-accept-$sessionName", isDaemon = false) {
        while (true) {
          val client =
            try {
              server.accept()
            } catch (_: Exception) {
              break
            }
          thread(name = "sim-session-client-$sessionName", isDaemon = true) {
            try {
              handleClient(client)
            } catch (_: Exception) {
              // Client disconnected.
            } finally {
              runCatching { client.close() }
            }
          }
        }
      }
    }

    private fun handleStdoutLine(raw: String) {
      val trimmed = raw.trim()
      if (!trimmed.startsWith("{")) {
        if (trimmed.isNotEmpty()) {
          synchronized(stateLock) {
            logs.addLast(trimmed)
            while (logs.size > MAX_LOGS) logs.removeFirst()
          }
        }
        return
      }
      val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return
      val replyId = obj["id"]?.jsonPrimitive?.contentOrNull
      if (replyId != null) {
        val future = pending.remove(replyId)
        if (future != null) {
          future.complete(obj)
          return
        }
      }

      val eventName = obj["event"]?.jsonPrimitive?.contentOrNull
      val seq = nextEventSeq.getAndIncrement()
      val tagged = JsonObject(obj + ("seq" to JsonPrimitive(seq)))
      synchronized(stateLock) {
        events.addLast(tagged)
        while (events.size > MAX_EVENTS) events.removeFirst()
        when (eventName) {
          "launch" -> {
            obj["apps"]?.jsonArray?.forEach { app ->
              app.jsonPrimitive.contentOrNull?.let { expectedApps += it }
            }
          }
          "ready" -> {
            val device =
              obj["device"]?.jsonPrimitive?.contentOrNull
                ?: defaultDeviceName(obj["formFactor"]?.jsonPrimitive?.contentOrNull)
            readyByDevice[device] = obj
            val allReady =
              if (expectedApps.isNotEmpty()) expectedApps.all { it in readyByDevice } else true
            if (allReady && !readyFuture.isDone) {
              readyFuture.complete(buildReadySummary())
            }
          }
        }
      }
    }

    private fun buildReadySummary(): JsonObject = buildJsonObject {
      put("ok", true)
      put("session", sessionName)
      val apps =
        if (expectedApps.isNotEmpty()) expectedApps.toList() else readyByDevice.keys.toList()
      put("apps", buildJsonArray { apps.forEach { add(JsonPrimitive(it)) } })
      put("ready", JsonObject(readyByDevice.toMap()))
    }

    private fun handleClient(client: SocketChannel) {
      val reader = Channels.newInputStream(client).bufferedReader(Charsets.UTF_8)
      val writer = PrintStream(Channels.newOutputStream(client), true, Charsets.UTF_8)
      val line = reader.readLine() ?: return
      val req = runCatching {
        json.parseToJsonElement(line).jsonObject
      }
        .getOrElse {
          writer.println(
            buildJsonObject {
              put("ok", false)
              put("error", "invalid request JSON")
            },
          )
          return
        }
      val op = req["op"]?.jsonPrimitive?.contentOrNull
      if (isStopping() && op != "status") {
        writer.println(
          buildJsonObject {
            put("ok", false)
            put("error", "session '$sessionName' is stopping")
          }
            .toString(),
        )
        return
      }
      val reply =
        when (op) {
          "status" -> handleStatus()
          "waitReady" ->
            handleWaitReady(req["timeoutMs"]?.jsonPrimitive?.longOrNull ?: DEFAULT_START_TIMEOUT_MS)
          "cmd" -> handleCmd(req)
          "events" -> handleEvents(req)
          "logs" -> handleLogs(req)
          "stop" -> {
            stopping.set(true)
            writer.println(buildJsonObject { put("ok", true) }.toString())
            afterStopAnswered()
            close()
            return
          }
          else ->
            buildJsonObject {
              put("ok", false)
              put("error", "unknown op: $op")
            }
        }
      writer.println(reply.toString())
    }

    private fun handleStatus(): JsonObject =
      synchronized(stateLock) {
        buildJsonObject {
          put("ok", true)
          put("session", sessionName)
          put("stopping", isStopping())
          put("pid", process?.pid() ?: -1L)
          put("running", process?.isAlive == true)
          put("ready", readyFuture.isDone && exitCode == null)
          val apps =
            if (expectedApps.isNotEmpty()) expectedApps.toList() else readyByDevice.keys.toList()
          put("apps", buildJsonArray { apps.forEach { add(JsonPrimitive(it)) } })
          put("eventsBuffered", events.size)
          put("logsBuffered", logs.size)
        }
      }

    private fun handleWaitReady(timeoutMs: Long): JsonObject =
      try {
        readyFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
      } catch (_: TimeoutException) {
        buildJsonObject {
          put("ok", false)
          put("error", "timed out waiting for simulator ready after ${timeoutMs}ms")
          put("logs", buildJsonArray { tailLogs(null, 40).forEach { add(JsonPrimitive(it)) } })
        }
      }

    private fun handleCmd(req: JsonObject): JsonObject {
      val rawCmd =
        req["command"]?.jsonObject
          ?: return buildJsonObject {
            put("ok", false)
            put("error", "missing command object")
          }
      val timeoutMs = req["timeoutMs"]?.jsonPrimitive?.longOrNull ?: DEFAULT_CMD_TIMEOUT_MS
      val id = rawCmd["id"]?.jsonPrimitive?.contentOrNull ?: "s-${nextCommandId.getAndIncrement()}"
      val commandWithId =
        if ("id" in rawCmd) rawCmd else JsonObject(rawCmd + ("id" to JsonPrimitive(id)))
      val future = CompletableFuture<JsonObject>()
      pending[id] = future
      try {
        synchronized(writeLock) {
          val writer = stdinWriter ?: throw IllegalStateException("simulator stdin is closed")
          writer.write(commandWithId.toString())
          writer.newLine()
          writer.flush()
        }
      } catch (e: Exception) {
        pending.remove(id, future)
        return buildJsonObject {
          put("ok", false)
          put("error", "failed sending command: ${e.message}")
        }
      }
      return try {
        future.get(timeoutMs, TimeUnit.MILLISECONDS)
      } catch (_: TimeoutException) {
        pending.remove(id, future)
        buildJsonObject {
          put("ok", false)
          put("id", id)
          put("error", "command timed out after ${timeoutMs}ms")
        }
      }
    }

    private fun handleEvents(req: JsonObject): JsonObject {
      val since = req["since"]?.jsonPrimitive?.longOrNull ?: 0L
      val device = req["device"]?.jsonPrimitive?.contentOrNull
      val eventType = req["event"]?.jsonPrimitive?.contentOrNull
      val clear = req["clear"]?.jsonPrimitive?.booleanOrNull == true
      return synchronized(stateLock) {
        val matched = events.filter { e ->
          val seq = e["seq"]?.jsonPrimitive?.longOrNull ?: 0L
          seq > since &&
            (device == null || e["device"]?.jsonPrimitive?.contentOrNull == device) &&
            (eventType == null || e["event"]?.jsonPrimitive?.contentOrNull == eventType)
        }
        val lastSeq = events.lastOrNull()?.get("seq")?.jsonPrimitive?.longOrNull ?: since
        if (clear) events.clear()
        buildJsonObject {
          put("ok", true)
          put("events", JsonArray(matched))
          put("lastSeq", lastSeq)
        }
      }
    }

    private fun handleLogs(req: JsonObject): JsonObject {
      val device = req["device"]?.jsonPrimitive?.contentOrNull
      val tail = (req["tail"]?.jsonPrimitive?.intOrNull ?: 200).coerceAtLeast(0)
      val lines = tailLogs(device, tail)
      return buildJsonObject {
        put("ok", true)
        put("lines", buildJsonArray { lines.forEach { add(JsonPrimitive(it)) } })
      }
    }

    private fun tailLogs(device: String?, tail: Int): List<String> =
      synchronized(stateLock) {
        val filtered =
          if (device == null) logs.toList()
          else logs.filter { it.startsWith("[$device] ") || it.startsWith("[$device/") }
        if (tail == 0 || filtered.size <= tail) filtered else filtered.takeLast(tail)
      }

    override fun close() {
      if (!closed.compareAndSet(false, true)) return
      runCatching { stdinWriter?.close() }
      process?.let { proc ->
        runCatching {
          if (!proc.waitFor(3, TimeUnit.SECONDS)) {
            proc.toHandle().descendants().forEach { runCatching { it.destroy() } }
            proc.destroy()
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
              proc.toHandle().descendants().forEach { runCatching { it.destroyForcibly() } }
              proc.destroyForcibly()
            }
          }
        }
      }
      runCatching { serverChannel?.close() }
      runCatching { socketFile.delete() }
    }

    companion object {
      @JvmStatic
      fun main(args: Array<String>) {
        val list = args.toList()
        val sep = list.indexOf("--")
        val own = if (sep >= 0) list.subList(0, sep) else list
        val launchArgs = if (sep >= 0) list.subList(sep + 1, list.size) else emptyList()
        val sessionName = own.flagValue("--session") ?: DEFAULT_SESSION
        val socketPath = own.flagValue("--socket")?.let(::File) ?: socketFile(sessionName)
        val javaBin =
          File(System.getProperty("java.home"), if (isWindows()) "bin/java.exe" else "bin/java")
            .absolutePath
        val childCommand = buildList {
          add(javaBin)
          addAll(forwardedJvmArgs(includeX11Opens = true))
          add("-cp")
          add(System.getProperty("java.class.path"))
          add("ee.schimke.composeai.cli.simulator.SimulatorMainKt")
          addAll(launchArgs)
        }
        val daemon =
          Daemon(sessionName, socketPath) {
            ProcessBuilder(childCommand)
              .directory(File(System.getProperty("user.dir") ?: "."))
              .apply { environment()[LocalShare.NAME_ENV] = sessionName }
              .start()
          }
        Runtime.getRuntime().addShutdownHook(Thread { daemon.close() })
        daemon.start()
      }
    }
  }

  private val START_USAGE =
    """
    Usage: android-simulator start [--session <name>] [--timeout <ms>] [--window] <launch args...>
           android-simulator start [--session <name>] --server <url> <app> [--mode phone|watch|paired]

    Starts a background simulator session owning `--control stdio`, waits until all launched
    apps report `ready`, and prints a JSON summary. Defaults to `--headless`; pass `--window`
    to show a desktop window. Drive it with `cmd`, `events`, `logs`, and `stop`. With
    `--server`, the session runs on that simulator service (`android-simulator remote run`).
    """
      .trimIndent()

  private val CMD_USAGE =
    """
    Usage:
      android-simulator cmd [--session <name>] [--device <dev>] [--timeout <ms>] <cmd> [--key value ...]
      android-simulator cmd [--session <name>] [--device <dev>] [--timeout <ms>] '{"cmd":"tap","text":"Settings"}'

    Sends one control-channel command to a running session, demultiplexing unsolicited async
    events and printing the `id`-matched reply JSON.
    """
      .trimIndent()

  private val EVENTS_USAGE =
    """
    Usage: android-simulator events [--session <name>] [--since <seq>] [--device <dev>] [--event <type>] [--clear]

    Prints buffered async events (`ready`, `activity`, `datalayer`, etc.) from a running session.
    """
      .trimIndent()

  private val LOGS_USAGE =
    """
    Usage: android-simulator logs [--session <name>] [--device <dev>] [--tail <n>]

    Prints recent stderr / logcat lines from a running session.
    """
      .trimIndent()

  private val STOP_USAGE =
    """
    Usage: android-simulator stop [--session <name> | --all]

    Stops a running simulator session (default: `default`) or all active sessions, and returns once
    its simulator has exited (at most 15 s).
    """
      .trimIndent()
}

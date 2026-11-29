package ee.schimke.composeai.cli.simulator

import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * A `--state` file's `services`: the servers an app talks to, started by the launcher before the
 * simulator and stopped when it exits. A Home Assistant container, a mock API, anything whose
 * readiness is a URL or a port.
 *
 * ```yaml
 * services:
 *   - name: homeassistant
 *     command: [docker, run, --rm, --name, ha-sim, -p, "8123:8123", ghcr.io/home-assistant/home-assistant:stable]
 *     ready: { url: "http://127.0.0.1:8123/manifest.json", timeoutSeconds: 300 }
 *     setup:
 *       - [python3, onboard.py, --url, "http://127.0.0.1:8123"]
 *     stop: [docker, stop, ha-sim]
 * ```
 *
 * A service already ready (its URL answers, its port accepts) is reused, not started, and its
 * `setup` is not run: a running server is taken as set up, as `--firebase-emulator` reuses a
 * running Hub. `reuse: false` starts it regardless.
 */
internal object FixtureServices {

  internal data class Ready(
    val url: String? = null,
    val host: String = "127.0.0.1",
    val port: Int? = null,
    val timeoutMs: Long = 120_000,
  ) {
    override fun toString() = url ?: "$host:$port"
  }

  internal data class Spec(
    val name: String,
    /** The command line, or null for a service that is only waited for (started elsewhere). */
    val command: List<String>?,
    val dir: File,
    val env: Map<String, String>,
    val ready: Ready?,
    val setup: List<List<String>>,
    val stop: List<String>?,
    val reuse: Boolean,
  )

  /** `services` of [file]: a list of service objects. Fails naming the file and the entry. */
  fun parse(value: JsonElement, file: File): List<Spec> {
    val list =
      value as? JsonArray
        ?: throw IllegalArgumentException("--state $file: services must be a list of services")
    return list.mapIndexed { i, element ->
      val o =
        element as? JsonObject
          ?: throw IllegalArgumentException("--state $file: services[$i] must be an object")
      val where = "--state $file: services[$i]"
      val name = o.string("name") ?: throw IllegalArgumentException("$where needs a name")
      for (key in o.keys) {
        require(key in KEYS) {
          "$where ($name): unknown key '$key' (one of ${KEYS.joinToString()})"
        }
      }
      val command = o["command"]?.let { commandLine(it, "$where ($name).command") }
      val ready = (o["ready"] as? JsonObject)?.let { ready(it, "$where ($name).ready") }
      require(command != null || ready != null) {
        "$where ($name): needs a command to start, or ready to wait for"
      }
      val setup =
        when (val s = o["setup"]) {
          null -> emptyList()
          is JsonArray -> s.mapIndexed { j, step -> commandLine(step, "$where ($name).setup[$j]") }
          else -> throw IllegalArgumentException("$where ($name).setup must be a list of commands")
        }
      val dir =
        o.string("dir")?.let {
          File(it).let { d -> if (d.isAbsolute) d else File(file.parentFile, it) }
        } ?: file.parentFile
      val env =
        (o["env"] as? JsonObject)
          ?.mapValues { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull
              ?: throw IllegalArgumentException("$where ($name).env.$k must be a string")
          }
          .orEmpty()
      Spec(
        name = name,
        command = command,
        dir = dir.absoluteFile.normalize(),
        env = env,
        ready = ready,
        setup = setup,
        stop = o["stop"]?.let { commandLine(it, "$where ($name).stop") },
        reuse = (o["reuse"] as? JsonPrimitive)?.booleanOrNull ?: true,
      )
    }
  }

  private val KEYS = setOf("name", "command", "dir", "env", "ready", "setup", "stop", "reuse")

  /** A list of strings is the argv; a string runs through `sh -c`. */
  private fun commandLine(value: JsonElement, where: String): List<String> =
    when (value) {
      is JsonPrimitive ->
        value.contentOrNull
          ?.takeIf { value.isString && it.isNotBlank() }
          ?.let { listOf("sh", "-c", it) }
          ?: throw IllegalArgumentException("$where must be a command")
      is JsonArray ->
        value
          .map {
            (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content
              ?: throw IllegalArgumentException("$where must be a list of strings")
          }
          .also { require(it.isNotEmpty()) { "$where is empty" } }
      else -> throw IllegalArgumentException("$where must be a command: a string or a list")
    }

  private fun ready(o: JsonObject, where: String): Ready {
    val url = o.string("url")
    val port = (o["port"] as? JsonPrimitive)?.intOrNull
    require((url == null) != (port == null)) { "$where takes a url or a port" }
    url?.let {
      val scheme = runCatching { URI(it).scheme }.getOrNull()
      require(scheme == "http" || scheme == "https") { "$where.url must be http(s): $it" }
    }
    val seconds = (o["timeoutSeconds"] as? JsonPrimitive)?.longOrNull ?: 120
    return Ready(
      url = url,
      host = o.string("host") ?: "127.0.0.1",
      port = port,
      timeoutMs = seconds * 1000,
    )
  }

  private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

  /** Whether [ready] answers now: any HTTP status below 500, or a TCP connection accepted. */
  internal fun isReady(ready: Ready): Boolean =
    if (ready.url != null) {
      runCatching {
          val c = URI(ready.url).toURL().openConnection() as HttpURLConnection
          c.connectTimeout = 1_000
          c.readTimeout = 2_000
          c.instanceFollowRedirects = false
          try {
            c.responseCode in 100..499
          } finally {
            c.disconnect()
          }
        }
        .getOrDefault(false)
    } else {
      runCatching {
          Socket().use { it.connect(InetSocketAddress(ready.host, ready.port!!), 1_000) }
          true
        }
        .getOrDefault(false)
    }

  /**
   * Starts [specs] in order: each is up (and set up) before the next starts, so a later service can
   * depend on an earlier one. On a failure, what was started is stopped and the error names the
   * service and the tail of its log.
   */
  fun start(specs: List<Spec>, logDir: File, verbose: Boolean = false): Running {
    val running = Running()
    try {
      for (spec in specs) startOne(spec, logDir, verbose, running)
    } catch (e: Exception) {
      running.close()
      throw e
    }
    return running
  }

  /**
   * Starts [spec] and registers it with [running] as soon as its process exists, before waiting for
   * it or setting it up: the launcher being stopped meanwhile (the shutdown hook) still stops it,
   * and runs its `stop`. A failure here is cleaned up by [start] closing [running].
   */
  private fun startOne(spec: Spec, logDir: File, verbose: Boolean, running: Running) {
    val say = { line: String ->
      System.err.println("android-simulator: service ${spec.name}: $line")
    }
    if (spec.reuse && spec.ready != null && isReady(spec.ready)) {
      say("reusing what answers at ${spec.ready}")
      running.add(Started(spec, process = null, log = null))
      return
    }
    if (spec.command == null) {
      // Only waited for: something else starts it.
      await(spec, null, null)
      say("ready at ${spec.ready}")
      running.add(Started(spec, process = null, log = null))
      return
    }
    logDir.mkdirs()
    val log = File(logDir, "${spec.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}.log")
    if (verbose) say("starting ${spec.command.joinToString(" ")} (log: $log)")
    val process =
      try {
        ProcessBuilder(spec.command)
          .directory(spec.dir)
          .redirectErrorStream(true)
          .redirectOutput(log)
          .also { it.environment().putAll(spec.env) }
          .start()
      } catch (e: Exception) {
        throw IllegalStateException(
          "service ${spec.name}: cannot start ${spec.command[0]}: ${e.message}",
          e,
        )
      }
    running.add(Started(spec, process, log))
    await(spec, process, log)
    for (step in spec.setup) run(spec, step, log, running)
    say(if (spec.ready != null) "ready at ${spec.ready}" else "started")
  }

  private fun await(spec: Spec, process: Process?, log: File?) {
    val ready = spec.ready ?: return
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ready.timeoutMs)
    while (System.nanoTime() < deadline) {
      if (isReady(ready)) return
      if (process != null && !process.isAlive) {
        throw IllegalStateException(
          "service ${spec.name} exited (status ${process.exitValue()}) before $ready answered" +
            tail(log),
        )
      }
      Thread.sleep(250)
    }
    throw IllegalStateException(
      "service ${spec.name}: $ready did not answer within ${ready.timeoutMs / 1000}s" + tail(log),
    )
  }

  /**
   * Runs one setup [step], registered with [running] while it runs: a launcher stopped meanwhile
   * ends it and what it started, rather than leaving it changing fixture data after its service is
   * gone.
   */
  private fun run(spec: Spec, step: List<String>, log: File, running: Running) {
    log.appendText("\n# setup: ${step.joinToString(" ")}\n")
    val p =
      ProcessBuilder(step)
        .directory(spec.dir)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        .also { it.environment().putAll(spec.env) }
        .start()
    val timeoutMs = spec.ready?.timeoutMs ?: 120_000
    val finished = running.whileRunning(p) { p.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }
    if (!finished) {
      terminate(p.toHandle())
      throw IllegalStateException("service ${spec.name}: setup ${step[0]} timed out" + tail(log))
    }
    if (p.exitValue() != 0) {
      throw IllegalStateException(
        "service ${spec.name}: setup ${step.joinToString(" ")} failed (status ${p.exitValue()})" +
          tail(log),
      )
    }
  }

  private fun tail(log: File?): String {
    if (log == null || !log.isFile) return ""
    val lines = log.readLines().takeLast(20)
    return if (lines.isEmpty()) "" else "\n${lines.joinToString("\n")}\n(log: $log)"
  }

  internal class Started(val spec: Spec, val process: Process?, val log: File?) : Closeable {
    private val closed = java.util.concurrent.atomic.AtomicBoolean()

    /** Stops it once: from [Running.close] or the shutdown hook, whichever comes first. */
    override fun close() {
      val process = process ?: return
      if (!closed.compareAndSet(false, true)) return
      spec.stop?.let { stop ->
        runCatching {
          ProcessBuilder(stop)
            .directory(spec.dir)
            .redirectErrorStream(true)
            .redirectOutput(
              log?.let { ProcessBuilder.Redirect.appendTo(it) } ?: ProcessBuilder.Redirect.DISCARD,
            )
            .also { it.environment().putAll(spec.env) }
            .start()
            .waitFor(30, TimeUnit.SECONDS)
        }
      }
      terminate(process.toHandle())
    }
  }

  /**
   * Ends [root] and everything under it: each is asked to stop, waited for (the whole tree, not
   * only [root]: a shell that exits at once on SIGTERM can leave a child that ignores it), and
   * killed if it outlives [graceMs]. The tree is taken before anything is signalled, so a child
   * whose parent exits first is still found.
   */
  internal fun terminate(root: ProcessHandle, graceMs: Long = 10_000) {
    val tree = listOf(root) + root.descendants().toList()
    tree.forEach { it.destroy() }
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs)
    for (handle in tree) {
      val left = deadline - System.nanoTime()
      if (left <= 0) break
      runCatching { handle.onExit().get(left, TimeUnit.NANOSECONDS) }
    }
    tree.filter { it.isAlive }.forEach { it.destroyForcibly() }
  }

  /** The services this launch started, stopped in reverse order on [close] or at JVM exit. */
  internal class Running : Closeable {
    private val started = mutableListOf<Started>()
    private val stopping = Any()

    /** Setup steps running now, ended first on a stop. */
    private val setups = mutableSetOf<Process>()
    private val hook = Thread({ stopAll() }, "android-simulator-services-stop")

    init {
      Runtime.getRuntime().addShutdownHook(hook)
    }

    val names: List<String>
      get() = synchronized(started) { started.map { it.spec.name } }

    internal fun add(s: Started) = synchronized(started) { started += s }

    /** Whether [name] was started by this launch (rather than reused). */
    fun startedHere(name: String) =
      synchronized(started) { started.any { it.spec.name == name && it.process != null } }

    /** Runs [block] with [process] registered as a running setup step. */
    internal fun <T> whileRunning(process: Process, block: () -> T): T {
      synchronized(setups) { setups += process }
      try {
        return block()
      } finally {
        synchronized(setups) { setups -= process }
      }
    }

    override fun close() {
      runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
      stopAll()
    }

    /**
     * Ends the setup steps, then the services. One stop at a time: the shutdown hook and a [close]
     * on another thread (a setup step that failed because the hook ended it) can both get here, and
     * whichever comes second waits for the first to finish. The JVM exits once the hook returns,
     * without waiting for other threads, so the hook must not return while another thread is still
     * stopping services. Both collections are claimed before anything is ended.
     */
    private fun stopAll() =
      synchronized(stopping) {
        val steps = synchronized(setups) { setups.toList().also { setups.clear() } }
        val all = synchronized(started) { started.reversed().also { started.clear() } }
        steps.forEach { runCatching { terminate(it.toHandle()) } }
        all.forEach { runCatching { it.close() } }
      }
  }
}

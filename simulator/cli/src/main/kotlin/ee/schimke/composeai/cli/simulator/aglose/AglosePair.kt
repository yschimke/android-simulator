package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.PairedLaunch
import java.io.BufferedReader
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `--pair` on apksim: a phone and its watch, each app in an [AgloseBridge] process of its own, and
 * the two joined by the Wearable Data Layer over a socket of this launch's. To a client it is the
 * session that [PairedLaunch] makes of two simulators: a command goes to the device it names, every
 * line comes back with its device, and either ending ends both.
 */
internal class AglosePair(
  private val devices: List<Pair<String, List<String>>>,
  private val control: Boolean,
  private val input: BufferedReader = System.`in`.bufferedReader(Charsets.UTF_8),
  private val output: (String) -> Unit = PairedLaunch::emit,
  private val log: (String) -> Unit = PairedLaunch::log,
) {
  /** The devices' processes until one ends, whose exit code is this one's. */
  fun run(): Int {
    if (control) output(PairedLaunch.launchEvent(devices.map { it.first }))
    val ended = CompletableFuture<Int>()
    val running = LinkedHashMap<String, Process>()
    val hook = Thread { synchronized(running) { running.values.forEach { it.destroy() } } }
    Runtime.getRuntime().addShutdownHook(hook)
    val readers = mutableListOf<Thread>()
    try {
      for ((name, command) in devices) {
        val process = ProcessBuilder(command).start()
        synchronized(running) { running[name] = process }
        if (control) output(PairedLaunch.startedEvent(name, process.pid()))
        val out =
          reader(process.inputReader(Charsets.UTF_8), "$name-out") {
            if (control) output(PairedLaunch.tag(it, name)) else log(PairedLaunch.prefix(it, name))
          }
        readers += out
        readers +=
          reader(process.errorReader(Charsets.UTF_8), "$name-err") {
            log(PairedLaunch.prefix(it, name))
          }
        process.onExit().thenAccept {
          // What it said last comes before the word that it ended.
          out.join(DRAIN_MS)
          if (control) output(PairedLaunch.exitedEvent(name, it.exitValue()))
          ended.complete(it.exitValue())
        }
      }
      if (control) {
        thread(isDaemon = true, name = "pair-in") {
          input.forEachLine { if (it.isNotBlank()) send(it, running) }
          // As one app's bridge: a client that is gone ends it.
          running.values.forEach { runCatching { it.outputStream.close() } }
        }
      }
      return ended.get()
    } finally {
      running.values.forEach { it.destroy() }
      running.values.forEach {
        if (!it.waitFor(END_SECONDS, TimeUnit.SECONDS)) it.destroyForcibly()
      }
      readers.forEach { it.join(DRAIN_MS) }
      runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
    }
  }

  private fun send(line: String, running: Map<String, Process>) {
    val request = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()
    val name = PairedLaunch.deviceOf(line) ?: devices.first().first
    val process = running[name]
    if (process == null) {
      val error =
        listOfNotNull(request?.get("id")?.let { "id" to it }) +
          ("ok" to JsonPrimitive(false)) +
          ("error" to JsonPrimitive("no device $name; ${running.keys} are running"))
      output(JsonObject(error.toMap()).toString())
      return
    }
    runCatching {
      val out = process.outputStream
      // One app's bridge has one device, and refuses a field that says so.
      out.write("${request?.let { JsonObject(it - "device") } ?: line}\n".toByteArray())
      out.flush()
    }
  }

  private fun reader(from: BufferedReader, name: String, line: (String) -> Unit): Thread =
    thread(isDaemon = true, name = name) { runCatching { from.forEachLine(line) } }

  companion object {
    const val PHONE = "phone"
    const val WATCH = "watch"
    private const val DRAIN_MS = 1_000L
    private const val END_SECONDS = 10L

    /** Runs [launch] until one of its apps ends. */
    fun run(launch: AgloseLaunch.Paired, env: (String) -> String? = System::getenv): Int {
      // Once, and not by each device's process.
      AgloseLaunch.install(env)?.let { throw IllegalStateException(it) }
      val shared = Files.createTempDirectory("aglose-pair-").toFile()
      try {
        val socket = File(shared, "dl.sock")
        // For a launch that is stopped, which does not come to the end of this.
        listOf(shared, socket).forEach { it.deleteOnExit() }
        return AglosePair(
            listOf(
              PHONE to command(launch.phone + listOf(AgloseBridge.PEER, "listen:$socket")),
              WATCH to command(launch.watch + listOf(AgloseBridge.PEER, "connect:$socket")),
            ),
            control = "--no-control" !in launch.phone,
          )
          .run()
      } finally {
        shared.deleteRecursively()
      }
    }

    /** This command line tool again as `aglose-bridge`. */
    private fun command(bridgeArgs: List<String>): List<String> =
      listOf(File(System.getProperty("java.home"), "bin/java").path) +
        (if ("--window" in bridgeArgs) emptyList()
        else listOf("-Xmx192m", "-XX:+UseSerialGC", "-Djava.awt.headless=true")) +
        AgloseDesktop.cliProperties() +
        listOf("-cp", System.getProperty("java.class.path"), AgloseDesktop.MAIN_CLASS) +
        "aglose-bridge" +
        bridgeArgs
  }
}

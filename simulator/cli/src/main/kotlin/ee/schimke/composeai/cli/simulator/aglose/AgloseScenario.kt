package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.io.File
import java.io.IOException
import java.io.Reader
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The bridge as a scenario's runner has a simulator: request lines in, reply and event lines out.
 * It runs as a process of its own, since its stdout is the protocol's and the runner's is a report.
 */
internal object AgloseScenario {
  /** What only the scenario's runner reads, with a value and without. */
  val RUNNER_VALUES =
    setOf(
      "--report-dir",
      "--input-mode",
      "--store-device",
      "--store-layout",
      "--store-locale",
      "--store-out",
    )
  val RUNNER_FLAGS = setOf("--store-clean", "--no-store-clean", "--update-goldens")

  /** [args] with a scenario's own [state] files, before any on the command line as those win. */
  fun withState(args: List<String>, state: List<File>): List<String> =
    state.flatMap { listOf("--state", it.path) } + args

  /**
   * Why [scenario] is the simulator's when its launch names no backend, or null when apksim can run
   * it: a command that the bridge lacks, a page in the browser, or a golden or a screen's
   * fingerprint, which only the engine that recorded it draws the same again.
   */
  fun needsSimulator(scenario: ScenarioRunner.ScenarioSpec): String? {
    if (ScenarioRunner.comparesGoldens(scenario)) return "the scenario compares goldens"
    for (step in scenario.steps) {
      if ("browser" in step) return "the scenario has a `browser` step"
      if ((step["waitFor"] as? JsonObject)?.containsKey("screen") == true) {
        return "the scenario waits for a recorded screen"
      }
    }
    return ScenarioRunner.commandsOf(scenario).firstNotNullOfOrNull { command ->
      val cmd = command["cmd"]?.jsonPrimitive?.contentOrNull ?: return@firstNotNullOfOrNull null
      AgloseBridge.missing(cmd, command.keys)?.let { "the scenario uses $it, which apksim lacks" }
    }
  }

  /** Runs [command] until [input] ends or it does, and answers its exit status. */
  fun run(command: List<String>, input: Reader, output: (String) -> Unit): Int {
    val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val stop = Thread { process.destroy() }
    Runtime.getRuntime().addShutdownHook(stop)
    thread(isDaemon = true, name = "aglose-scenario") {
      try {
        process.outputStream.bufferedWriter().use { to ->
          input.forEachLine {
            to.write(it)
            to.newLine()
            to.flush()
          }
        }
      } catch (_: IOException) {
        // The bridge has ended, or the runner has no more to ask.
      }
      // The end of its input is the bridge's sign to quit.
      if (!process.waitFor(QUIT_SECONDS, TimeUnit.SECONDS)) process.destroy()
    }
    process.inputStream.bufferedReader().forEachLine(output)
    return process.waitFor().also { runCatching { Runtime.getRuntime().removeShutdownHook(stop) } }
  }

  private const val QUIT_SECONDS = 10L
}

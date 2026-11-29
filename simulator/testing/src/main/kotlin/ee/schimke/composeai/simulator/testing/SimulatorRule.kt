package ee.schimke.composeai.simulator.testing

import java.io.File
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * A JUnit 4 rule that starts the simulator before each test and closes it after; a failing test
 * leaves a screenshot, the UI tree and the simulator's stderr tail in [artifacts]
 * (`<class>.<method>.png`, `.nodes.json`, `.stderr.txt`). [artifacts] defaults to `$SIM_ARTIFACTS`
 * when it is set (the reusable `simulator-tests` workflow sets it, and uploads it), else
 * `build/simulator-test`.
 *
 * ```
 * @get:Rule val simulator = SimulatorRule { Simulator.start(File("app-debug.apk"), launcher = true) }
 *
 * @Test fun opensSettings() {
 *   simulator.sim.tap("Settings")
 *   simulator.sim.waitFor("Dark theme")
 * }
 * ```
 *
 * The test is skipped (an assumption failure) when the simulator cannot run on this host — no
 * `ANDROID_SIMULATOR_HOME`, Java 21 or `android.jar` — so a suite still passes where it is absent.
 */
public class SimulatorRule(
  private val artifacts: File = defaultArtifacts(),
  private val start: () -> Simulator,
) : TestRule {
  private var current: Simulator? = null

  /** The running simulator, inside a test. */
  public val sim: Simulator
    get() = checkNotNull(current) { "the simulator runs only inside a test" }

  override fun apply(base: Statement, description: Description): Statement =
    object : Statement() {
      override fun evaluate() {
        val reason = ee.schimke.composeai.simulator.launch.AppSimulatorLauncher.unavailableReason()
        org.junit.Assume.assumeTrue("the simulator is unavailable: $reason", reason == null)
        val simulator = start()
        current = simulator
        try {
          base.evaluate()
        } catch (failure: Throwable) {
          val name = "${description.className}.${description.methodName}"
          runCatching { simulator.screenshot(File(artifacts, "$name.png")) }
          runCatching {
            File(artifacts, "$name.nodes.json")
              .writeText(
                simulator.command("hierarchy", "flat" to true, timeoutMillis = 20_000).toString(),
              )
          }
          runCatching {
            File(artifacts, "$name.stderr.txt")
              .writeText(simulator.session.stderrTail(simulator.device).joinToString("\n"))
          }
          throw failure
        } finally {
          current = null
          simulator.close()
        }
      }
    }
}

/** `$SIM_ARTIFACTS` when set (and not blank), else `build/simulator-test`. */
internal fun defaultArtifacts(getenv: (String) -> String? = System::getenv): File =
  File(getenv("SIM_ARTIFACTS")?.takeIf { it.isNotBlank() } ?: "build/simulator-test")

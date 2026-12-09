package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import ee.schimke.composeai.simulator.scenario.ScenarioTestExporter
import java.io.File
import kotlin.system.exitProcess

/**
 * `android-simulator scenario ...`: subcommands for working with declarative scenario files.
 *
 * Currently supports:
 * - `export --to compose-test|espresso [--package <pkg>] [--class <Name>] [--activity <Activity>]
 *   [-o <file>] <scenario.yaml>`
 */
internal class ScenarioCommand(private val args: List<String>) {

  fun run() {
    if (args.isEmpty() || args.first() in setOf("-h", "--help", "help")) {
      println(USAGE)
      return
    }
    when (val verb = args.first()) {
      "export" -> export(args.drop(1))
      else -> {
        System.err.println("android-simulator scenario: unknown subcommand '$verb'")
        System.err.println(USAGE)
        exitProcess(2)
      }
    }
  }

  private fun export(rest: List<String>) {
    if (rest.isEmpty() || "-h" in rest || "--help" in rest) {
      println(USAGE)
      return
    }
    val toValue = rest.flagValue("--to") ?: "compose-test"
    val target = runCatching {
      ScenarioTestExporter.Target.parse(toValue)
    }
      .getOrElse {
        System.err.println("android-simulator scenario export: ${it.message}")
        exitProcess(2)
      }
    val pkg = rest.flagValue("--package") ?: "com.example.regression"
    val cls = rest.flagValue("--class")
    val activity = rest.flagValue("--activity")
    val outFile = (rest.flagValue("--output") ?: rest.flagValue("-o"))?.let(::File)

    val valueFlags = setOf("--to", "--package", "--class", "--activity", "--output", "-o")
    val positionals = buildList {
      var i = 0
      while (i < rest.size) {
        val a = rest[i]
        when {
          a in valueFlags -> i += 2
          a.startsWith("-") -> i++
          else -> {
            add(a)
            i++
          }
        }
      }
    }
    val scenarioPath = positionals.firstOrNull()
    if (scenarioPath == null) {
      System.err.println("android-simulator scenario export: missing <scenario.yaml>")
      exitProcess(2)
    }
    val scenarioFile = File(scenarioPath)
    if (!scenarioFile.isFile) {
      System.err.println("android-simulator scenario export: no such file: $scenarioFile")
      exitProcess(2)
    }
    val spec = runCatching {
      ScenarioRunner.parseScenarioFile(ScenarioRecordings.scenarioFile(scenarioFile))
    }
      .getOrElse {
        System.err.println("android-simulator scenario export: ${it.message}")
        exitProcess(2)
      }
    val code =
      ScenarioTestExporter.export(
        spec,
        ScenarioTestExporter.Options(
          target = target,
          packageName = pkg,
          className = cls,
          activityClass = activity,
        ),
      )
    if (outFile != null) {
      outFile.absoluteFile.parentFile?.mkdirs()
      outFile.writeText(code)
      System.err.println("android-simulator scenario export: wrote ${outFile.absolutePath}")
    } else {
      print(code)
    }
  }

  companion object {
    val USAGE =
      """
      Usage:
        android-simulator scenario export --to compose-test|espresso [options] <scenario.yaml>

      Options:
        --to compose-test|espresso   Target test framework (default: compose-test)
        --package <pkg>              Package name for the generated Kotlin test
        --class <ClassName>          Test class name (default: derived from scenario name)
        --activity <fqcn>            Activity class for createAndroidComposeRule / ActivityScenarioRule
        -o, --output <file>          Write generated Kotlin test to <file> instead of stdout
      """
        .trimIndent()
  }
}

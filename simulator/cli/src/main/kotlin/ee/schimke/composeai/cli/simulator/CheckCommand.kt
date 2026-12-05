package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import ee.schimke.composeai.simulator.testing.CheckOutcome
import ee.schimke.composeai.simulator.testing.CommonChecks
import ee.schimke.composeai.simulator.testing.Simulator
import ee.schimke.composeai.simulator.testing.writeJUnitXml
import java.io.File
import kotlin.system.exitProcess

/**
 * `android-simulator check <app.apk> [--out <dir>] [--only <a,b>] [launch options]`: the common
 * checks ([CommonChecks]) on any APK, with no configuration. It launches the app through this same
 * CLI (so `--state` fixtures, `--form-factor` and every other launch option apply), writes a
 * screenshot per step and `check-results.xml` (JUnit) to `--out`, and exits 1 when a check fails.
 */
internal class CheckCommand(private val args: List<String>) {

  fun run() {
    if ("--help" in args || "-h" in args) {
      println(USAGE)
      return
    }
    val own =
      setOf("--out", "--only", "--junit", "--max-labels", "--locales", "--allow-untranslated")
    // The launch's options: everything but check's own options and their values, so a value
    // (`--only firstFrame`) is never taken for the APK.
    val rest = withoutOptions(args, own)
    val apkArg =
      firstSimulatorPositional(rest) ?: fail("check takes an APK: ${USAGE.lines().first().trim()}")
    val apk = File(apkArg).absoluteFile
    if (!apk.isFile) fail("no such APK: $apk")
    val out = File(args.flagValue("--out") ?: "build/simulator-check").absoluteFile
    val junit =
      args.flagValue("--junit")?.let { File(it).absoluteFile } ?: File(out, "check-results.xml")
    val only =
      args.flagValue("--only")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
    runCatching { CommonChecks.requireKnown(only) }.onFailure { fail(it.message.orEmpty()) }
    val maxLabels = args.flagValue("--max-labels")?.toIntOrNull() ?: 8
    val locales =
      args
        .flagValue("--locales")
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() } ?: CommonChecks.DEFAULT_LOCALES
    val allowUntranslated =
      args
        .flagValue("--allow-untranslated")
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.toSet()
        .orEmpty()
    // Everything else is a launch option, passed on as given.
    val launch = rest.toMutableList().apply { remove(apkArg) }
    val cli =
      DesktopCommand.launcherScript()?.let { listOf(it.path) }
        ?: fail("cannot find this install's android-simulator launcher to start the app with")

    out.mkdirs()
    System.err.println("android-simulator check: ${apk.name}, results in $out")
    val results =
      Simulator.startCli(listOf(apk), args = launch, cli = cli, stderr = File(out, "simulator.log"))
        .use { sim -> CommonChecks(sim, out, maxLabels, locales, allowUntranslated).run(only) }
    writeJUnitXml("android-simulator check ${apk.nameWithoutExtension}", results, junit)
    for (r in results) {
      val mark =
        when (r.outcome) {
          CheckOutcome.PASSED -> "PASS"
          CheckOutcome.FAILED -> "FAIL"
          CheckOutcome.SKIPPED -> "SKIP"
        }
      println(
        "$mark ${r.name}${if (r.message.isEmpty()) "" else ": " + r.message.lines().joinToString("\n    ")}",
      )
    }
    val failed = results.count { it.outcome == CheckOutcome.FAILED }
    println("${results.size} checks, $failed failed; JUnit XML: $junit")
    if (failed > 0) exitProcess(1)
  }

  private fun fail(message: String): Nothing {
    System.err.println("android-simulator check: $message")
    exitProcess(2)
  }

  companion object {
    /** [args] without each of [options] (`--out x` or `--out=x`) and its value. */
    internal fun withoutOptions(args: List<String>, options: Set<String>): List<String> =
      buildList {
        var i = 0
        while (i < args.size) {
          val arg = args[i]
          when {
            arg in options -> i += 2
            options.any { arg.startsWith("$it=") } -> i++
            else -> {
              add(arg)
              i++
            }
          }
        }
      }

    val USAGE =
      """
      android-simulator check <app.apk> [--out <dir>] [--only <check,…>] [--locales <locale,…>] [--allow-untranslated <str,…>] [--junit <file>] [--max-labels <n>] [launch options]

      Runs the common checks against the app with no configuration: firstFrame, navigation, recreate,
      darkTheme, fontScale, rightToLeft, textOverflow, localization, offline, notifications,
      unhandledIntents, deniedPermissions, ignoredPermissions. Writes a screenshot per step and
      check-results.xml (JUnit) to --out (default build/simulator-check) and exits 1 when a check
      fails. Launch options (--state, --form-factor, --browser, …) apply to the app's launch.

      --locales sets the locales checked by `localization` (default: en-XA,ar-XB on-the-fly
      pseudolocales; accepts any BCP-47 tag such as de-DE, ja-JP, ar-SA).

      With --findings <rules> (all, a group such as a11y or wear, or rule ids), each step's screen is
      also judged by those rules, and every rule is a result of its own (findings:<rule id>), failed
      when a warning or error rule found something, naming the Android skill that fixes it.
      """
        .trimIndent()
  }
}

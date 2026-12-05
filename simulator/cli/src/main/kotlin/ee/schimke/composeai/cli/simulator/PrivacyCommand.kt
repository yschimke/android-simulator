package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import ee.schimke.composeai.simulator.testing.CheckOutcome
import ee.schimke.composeai.simulator.testing.CheckResult
import ee.schimke.composeai.simulator.testing.Simulator
import ee.schimke.composeai.simulator.testing.writeJUnitXml
import java.io.File
import kotlin.system.exitProcess
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * `android-simulator privacy <app.apk> [--out <dir>] [--declared <file>] [--consent-label <label>]
 * [--wait <ms>] [--tap <label>] [--junit <file>] [launch options]`:
 *
 * Launches the APK with `--privacy-canaries` and `--inspect-network`, records sensitive API reads
 * and canary egress across HTTP requests, Firebase/Ads SDK calls, written files, logcat lines and
 * inter-app intents, attributes each access and egress to its SDK, optionally checks consent
 * ordering (`noTrackingBeforeConsent`) and compares observed egress against a Play Data Safety
 * declaration CSV/JSON, and writes `privacy-report.json` + `privacy-report.html`.
 */
internal class PrivacyCommand(private val args: List<String>) {

  fun run() {
    if ("--help" in args || "-h" in args) {
      println(USAGE)
      return
    }
    val own = setOf("--out", "--declared", "--consent-label", "--wait", "--tap", "--junit")
    val rest = CheckCommand.withoutOptions(args, own)
    val apkArg =
      firstSimulatorPositional(rest)
        ?: fail("privacy takes an APK: ${USAGE.lines().first().trim()}")
    val apk = File(apkArg).absoluteFile
    if (!apk.isFile) fail("no such APK: $apk")

    val out = File(args.flagValue("--out") ?: "build/simulator-privacy").absoluteFile
    val declared = args.flagValue("--declared")?.let { File(it).absoluteFile }
    if (declared != null && !declared.isFile) fail("no such --declared file: $declared")
    val consentLabel = args.flagValue("--consent-label")
    val waitMs = args.flagValue("--wait")?.toLongOrNull() ?: 1500L
    val taps = args.flagValuesAll("--tap")
    val junit = args.flagValue("--junit")?.let { File(it).absoluteFile }

    val launch =
      rest.toMutableList().apply {
        remove(apkArg)
        if ("--privacy-canaries" !in this) add("--privacy-canaries")
        if ("--inspect-network" !in this) add("--inspect-network")
      }
    val cli =
      DesktopCommand.launcherScript()?.let { listOf(it.path) }
        ?: fail("cannot find this install's android-simulator launcher to start the app with")

    out.mkdirs()
    System.err.println("android-simulator privacy: ${apk.name}, report in $out")

    var consentSummary: PrivacyReport.ConsentSummary? = null
    val finalSnapshot: JsonObject =
      Simulator.startCli(
          listOf(apk),
          args = launch,
          cli = cli,
          stderr = File(out, "simulator.log"),
        )
        .use { sim ->
          if (waitMs > 0) {
            Thread.sleep(waitMs)
            runCatching { sim.command("wait", "until" to "still", "ms" to 1000) }
          }
          if (consentLabel != null) {
            val pre = sim.command("privacy", "scan" to true)
            val violations = pre["preConsentViolations"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            consentSummary =
              PrivacyReport.ConsentSummary(
                checked = true,
                label = consentLabel,
                passed = violations.isEmpty(),
                violations = violations,
              )
            runCatching { sim.tap(consentLabel) }
            sim.command("privacy", "consentGranted" to true, "consentLabel" to consentLabel)
            if (waitMs > 0) {
              Thread.sleep(waitMs)
              runCatching { sim.command("wait", "until" to "still", "ms" to 1000) }
            }
          }
          for (label in taps) {
            runCatching { sim.tap(label) }
            if (waitMs > 0) {
              Thread.sleep(minOf(waitMs, 1000L))
              runCatching { sim.command("wait", "until" to "still", "ms" to 1000) }
            }
          }
          sim.command("privacy", "scan" to true)
        }

    val built =
      PrivacyReport.build(
        apkName = apk.name,
        privacySnapshot = finalSnapshot,
        consent = consentSummary,
        declaredFile = declared,
      )
    val (jsonFile, htmlFile) = PrivacyReport.write(built, out)

    // Console summary
    println("Privacy audit: ${apk.name}")
    if (built.sdkSummaries.isEmpty()) {
      println("  No canary egress detected.")
    } else {
      println("  Canary egress (${built.sdkSummaries.size}):")
      for (line in built.sdkSummaries) println("    - $line")
    }
    var failed = false
    if (consentSummary != null) {
      if (consentSummary.passed) {
        println("  PASS noTrackingBeforeConsent (before \"${consentSummary.label}\")")
      } else {
        failed = true
        println(
          "  FAIL noTrackingBeforeConsent (${consentSummary.violations.size} pre-consent violation(s) before \"${consentSummary.label}\"):",
        )
        for (v in consentSummary.violations) {
          val summary =
            (v["summary"] as? JsonPrimitive)?.contentOrNull
              ?: "${((v["sdk"] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull ?: "unknown"} -> ${(v["destination"] as? JsonPrimitive)?.contentOrNull ?: "unknown"}"
          println("    - $summary")
        }
      }
    }
    val comp = built.comparison
    if (comp != null) {
      if (comp.undeclared.isEmpty()) {
        println("  PASS Data Safety declaration (${comp.declaredFile}): no undeclared egress")
      } else {
        failed = true
        println("  FAIL Data Safety declaration (${comp.undeclared.size} undeclared data type(s)):")
        for (u in comp.undeclared) {
          println(
            "    - ${u.category} / ${u.dataType} via ${u.sdks.joinToString()} -> ${u.destinations.joinToString()}",
          )
        }
      }
    }
    println("  JSON report: $jsonFile")
    println("  HTML report: $htmlFile")

    if (junit != null) {
      val checks = buildList {
        if (consentSummary != null) {
          add(
            CheckResult(
              name = "noTrackingBeforeConsent",
              outcome = if (consentSummary.passed) CheckOutcome.PASSED else CheckOutcome.FAILED,
              message =
                if (consentSummary.passed) "clean before \"${consentSummary.label}\""
                else "${consentSummary.violations.size} pre-consent violation(s)",
            ),
          )
        }
        if (comp != null) {
          add(
            CheckResult(
              name = "dataSafetyDeclaration",
              outcome = if (comp.undeclared.isEmpty()) CheckOutcome.PASSED else CheckOutcome.FAILED,
              message =
                if (comp.undeclared.isEmpty()) "all observed categories declared"
                else comp.undeclared.joinToString("; ") { "${it.category}/${it.dataType}" },
            ),
          )
        }
        if (isEmpty()) {
          add(
            CheckResult(
              name = "privacyAudit",
              outcome = CheckOutcome.PASSED,
              message = "${built.sdkSummaries.size} egress hit(s) recorded",
            ),
          )
        }
      }
      writeJUnitXml("android-simulator privacy ${apk.nameWithoutExtension}", checks, junit)
    }
    if (failed) exitProcess(1)
  }

  private fun fail(message: String): Nothing {
    System.err.println("android-simulator privacy: $message")
    exitProcess(2)
  }

  companion object {
    val USAGE =
      """
      android-simulator privacy <app.apk> [--out <dir>] [--declared <file>] [--consent-label <label>] [--wait <ms>] [--tap <label>] [--junit <file>] [launch options]

      Audits what data the app collects and sends, attributed per SDK:
        1. Seeds unique canary data (--privacy-canaries): account email & name, phone number,
           precise location, contacts, Android ID, Advertising ID, IMEI, clipboard & shared file.
        2. Logs reads of sensitive APIs with calling stacks and scans HTTP requests, Firebase/Ads
           telemetry, written files, logcat lines and inter-app intents for raw/encoded/hashed canaries.
        3. Attributes each access and egress to an SDK using package prefixes and APK Maven metadata.
        4. With --consent-label <label>, fails (exit 1) if any tracker request or canary leaves
           before <label> is tapped, then taps <label> and continues the audit.
        5. With --declared <csv|json>, compares observed egress against a Play Data Safety
           declaration and fails (exit 1) if any sent data type is undeclared.
        6. Writes privacy-report.json and privacy-report.html to --out (default build/simulator-privacy).
      """
        .trimIndent()
  }
}

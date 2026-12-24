package ee.schimke.composeai.simulator.testing

import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** How one check came out. */
public enum class CheckOutcome {
  PASSED,
  FAILED,
  SKIPPED,
}

/** One check's result: [message] says what it found, [screenshots] what it saw. */
public data class CheckResult(
  public val name: String,
  public val outcome: CheckOutcome,
  public val message: String = "",
  public val screenshots: List<File> = emptyList(),
  public val durationMillis: Long = 0,
)

/**
 * Checks that need nothing from the app but its APK (`android-simulator check`): the first frame, a
 * navigation sweep, configuration changes (re-creation, dark theme, 2× font, right to left),
 * offline, notifications, and the requests nothing answers. Each check is independent: one that
 * fails records why and the next runs. Screenshots go to [out].
 *
 * Run it on a [Simulator] started on the app, after its first activity is up:
 * ```
 * Simulator.startCli(listOf(apk)).use { sim -> CommonChecks(sim, File("build/checks")).run() }
 * ```
 */
public class CommonChecks(
  private val sim: Simulator,
  private val out: File,
  /** At most this many labels on the first screen are opened by the navigation sweep. */
  private val maxLabels: Int = 8,
  /** Locales checked by `localization` (default: on-the-fly pseudolocales `en-XA`, `ar-XB`). */
  private val locales: List<String> = DEFAULT_LOCALES,
  /** Brand names or intentionally untranslated strings excluded from `localization`. */
  private val allowUntranslated: Set<String> = emptySet(),
) {

  /** The checks in order; [only] runs the named ones, each of which must be one of [NAMES]. */
  public fun run(only: Set<String>? = null): List<CheckResult> {
    requireKnown(only)
    val checks =
      listOf<Pair<String, () -> String>>(
        "firstFrame" to ::firstFrame,
        "navigation" to ::navigation,
        "recreate" to ::recreate,
        "dontKeepActivities" to ::dontKeepActivities,
        "darkTheme" to { configuration("darkTheme", "+night", "+notnight") },
        "fontScale" to ::fontScale,
        "rightToLeft" to { configuration("rightToLeft", "+ldrtl", "+ldltr") },
        "displayCutout" to ::displayCutout,
        "textOverflow" to ::textOverflow,
        "localization" to ::localization,
        "offline" to ::offline,
        "notifications" to ::notifications,
        "unhandledIntents" to ::unhandledIntents,
        // After deniedPermissions, so requests only its restart reaches are covered too.
        "deniedPermissions" to ::deniedPermissions,
        "ignoredPermissions" to ::ignoredPermissions,
      )
    check(checks.map { it.first } == NAMES) { "NAMES is out of step with the checks" }
    val results =
      checks.filter { only == null || it.first in only }.map { (name, check) -> run(name, check) }
    val withFindings = if (only == null || FINDINGS in only) results + findings() else results
    return if (only != null && NO_TRACKING_BEFORE_CONSENT in only) {
      withFindings + listOfNotNull(noTrackingBeforeConsent())
    } else if (only == null) {
      val consent = noTrackingBeforeConsent(skipIfDisabled = true)
      if (consent != null) withFindings + consent else withFindings
    } else {
      withFindings
    }
  }

  /** Whether the simulator answers `findings` (null until asked). */
  private var findingsSupported: Boolean? = null

  /**
   * Every finding of this run, once per rule and subject: from each scan's answer and from the
   * session's `finding` events, so what one simulator JVM found outlives a restart into another.
   */
  private val found = linkedMapOf<String, JsonObject>()

  private fun keep(finding: JsonObject) {
    val id = finding.string("id") ?: return
    found.putIfAbsent(id + "\u0000" + finding.string("subject"), finding)
  }

  /**
   * Judges the screen as it is now for the findings rules the launch turned on (`--findings`): each
   * step's screen is the one its perturbation (dark theme, 2x font, right to left) shows.
   */
  private fun scanFindings(): JsonObject? {
    if (findingsSupported == false) return null
    return runCatching { sim.command("findings", "scan" to true) }
      .onSuccess { answer ->
        findingsSupported = true
        answer["findings"]?.jsonArray?.forEach { keep(it.jsonObject) }
      }
      .onFailure { findingsSupported = false }
      .getOrNull()
  }

  /**
   * One result per findings rule the launch turned on: failed when a `warn` or `error` rule found
   * something, passed (listing what it found) for an `info` rule; skipped, as one `findings`
   * result, when no rule is on.
   */
  internal fun findings(): List<CheckResult> {
    val answer =
      scanFindings()
        ?: return listOf(
          CheckResult(FINDINGS, CheckOutcome.SKIPPED, "this simulator has no findings command"),
        )
    val enabled = answer["enabled"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
    if (enabled.isEmpty()) {
      return listOf(
        CheckResult(
          FINDINGS,
          CheckOutcome.SKIPPED,
          "no findings rules are on: launch with --findings all (or a group, e.g. a11y,wear)",
        ),
      )
    }
    sim.events.filter { it.string("event") == "finding" }.forEach(::keep)
    // Another backend may have no answer to a rule: that is no pass.
    val unchecked = answer["unchecked"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
    val byRule = found.values.groupBy { it.string("id") }
    return enabled.map { id ->
      val hits = byRule[id].orEmpty()
      val name = "$FINDINGS:$id"
      if (hits.isEmpty() && id in unchecked) {
        return@map CheckResult(name, CheckOutcome.SKIPPED, "this backend does not check it")
      }
      if (hits.isEmpty()) return@map CheckResult(name, CheckOutcome.PASSED, "nothing found")
      val first = hits.first()
      val skill = first["skill"] as? JsonObject
      val fix =
        if (skill != null) {
          "fix: the ${skill.string("id")} skill, ${skill.string("section")}" +
            " (${skill.string("install")})"
        } else {
          "see ${first.string("doc")}"
        }
      val message =
        (hits.take(MAX_FINDINGS_LISTED).map { hit ->
            val activity = hit.string("activity")?.let { " [$it]" } ?: ""
            "${hit.string("summary")}$activity"
          } +
            listOfNotNull(
              (hits.size - MAX_FINDINGS_LISTED).takeIf { it > 0 }?.let { "... and $it more" },
              first.string("rule"),
              fix,
            ))
          .joinToString("\n")
      val outcome =
        if (first.string("severity") == "info") CheckOutcome.PASSED else CheckOutcome.FAILED
      CheckResult(name, outcome, message)
    }
  }

  /**
   * Fails when a request to a known tracker host or a privacy canary leaves before consent is
   * granted. Skipped when `--privacy-canaries` was not enabled on the launch.
   */
  internal fun noTrackingBeforeConsent(skipIfDisabled: Boolean = false): CheckResult? {
    val start = System.currentTimeMillis()
    val answer =
      runCatching { sim.command("privacy", "scan" to true) }.getOrNull()
        ?: return if (skipIfDisabled) {
          null
        } else {
          CheckResult(
            NO_TRACKING_BEFORE_CONSENT,
            CheckOutcome.SKIPPED,
            "this simulator has no privacy command",
            durationMillis = System.currentTimeMillis() - start,
          )
        }
    val enabled = answer["enabled"]?.jsonPrimitive?.booleanOrNull == true
    if (!enabled) {
      return if (skipIfDisabled) {
        null
      } else {
        CheckResult(
          NO_TRACKING_BEFORE_CONSENT,
          CheckOutcome.SKIPPED,
          "privacy audit is off: launch with --privacy-canaries",
          durationMillis = System.currentTimeMillis() - start,
        )
      }
    }
    val violations = answer["preConsentViolations"]?.jsonArray.orEmpty()
    val duration = System.currentTimeMillis() - start
    if (violations.isEmpty()) {
      return CheckResult(
        NO_TRACKING_BEFORE_CONSENT,
        CheckOutcome.PASSED,
        "no tracker calls or canary egress before consent",
        durationMillis = duration,
      )
    }
    val lines =
      violations.take(MAX_FINDINGS_LISTED).map { el ->
        val v = el.jsonObject
        v.string("summary")
          ?: buildString {
            val sdk = (v["sdk"] as? JsonObject)?.string("id") ?: "unknown"
            val dest = v.string("destination") ?: "unknown"
            val detail = v.string("detail")
            append("$sdk -> $dest")
            if (detail != null) append(" ($detail)")
          }
      } +
        listOfNotNull(
          (violations.size - MAX_FINDINGS_LISTED).takeIf { it > 0 }?.let { "... and $it more" },
        )
    return CheckResult(
      NO_TRACKING_BEFORE_CONSENT,
      CheckOutcome.FAILED,
      lines.joinToString("\n"),
      durationMillis = duration,
    )
  }

  public companion object {
    private const val SKIP = "skip:"

    /** Every check's name, in the order [run] runs them. */
    public val NAMES: List<String> =
      listOf(
        "firstFrame",
        "navigation",
        "recreate",
        "dontKeepActivities",
        "darkTheme",
        "fontScale",
        "rightToLeft",
        "displayCutout",
        "textOverflow",
        "localization",
        "offline",
        "notifications",
        "unhandledIntents",
        "deniedPermissions",
        "ignoredPermissions",
      )

    /** Default locales for the `localization` check: on-the-fly pseudolocales. */
    public val DEFAULT_LOCALES: List<String> = listOf("en-XA", "ar-XB")

    /** Fails on a name in [only] that is no check, so a misspelling never runs nothing. */
    public fun requireKnown(only: Set<String>?) {
      val known = NAMES + FINDINGS + NO_TRACKING_BEFORE_CONSENT
      val unknown = only.orEmpty() - known.toSet()
      require(unknown.isEmpty()) {
        "no check named ${unknown.joinToString()}; the checks are ${known.joinToString()}"
      }
    }

    /**
     * The runtime findings (`--findings`), after the other checks: one result per rule, named
     * `findings:<rule id>`.
     */
    public const val FINDINGS: String = "findings"

    /**
     * Consent ordering check (`--privacy-canaries`): fails when a request to a known tracker host
     * or a canary leaves before consent is accepted.
     */
    public const val NO_TRACKING_BEFORE_CONSENT: String = "noTrackingBeforeConsent"

    private const val MAX_FINDINGS_LISTED = 10

    private val OVERFLOW_FLAGS =
      setOf(
        "textOverflow",
        "ellipsized",
        "clipped",
        "overflowWidth",
        "overflowHeight",
        "textOverlap",
      )
  }

  private val shots = mutableListOf<File>()

  private fun run(name: String, check: () -> String): CheckResult {
    shots.clear()
    val start = System.currentTimeMillis()
    // An earlier check may have left the app (Back from its first screen, a crash): each starts
    // with the app on screen.
    runCatching { if (sim.activity() == null) restart() }
    val result =
      try {
        val message = check()
        if (message.startsWith(SKIP)) {
          CheckResult(name, CheckOutcome.SKIPPED, message.removePrefix(SKIP), shots.toList())
        } else {
          CheckResult(name, CheckOutcome.PASSED, message, shots.toList())
        }
      } catch (e: CheckFailed) {
        CheckResult(name, CheckOutcome.FAILED, e.message.orEmpty(), shots.toList())
      } catch (e: Exception) {
        CheckResult(
          name,
          CheckOutcome.FAILED,
          "${e::class.simpleName}: ${e.message}",
          shots.toList(),
        )
      }
    return result.copy(durationMillis = System.currentTimeMillis() - start)
  }

  private class CheckFailed(message: String) : Exception(message)

  private fun fail(message: String): Nothing = throw CheckFailed(message)

  private fun shot(name: String): File =
    sim.screenshot(File(out, "$name.png")).also {
      shots += it
      scanFindings()
    }

  /** Fails with the app's errors since [mark], each as its kind and message. */
  private fun noErrors(mark: Int, doing: String) {
    val errors = sim.appErrors(mark)
    if (errors.isNotEmpty()) fail("$doing: ${errors.joinToString("; ") { describe(it) }}")
  }

  // -- the checks ------------------------------------------------------------------------------

  /** The first activity is up and drawn, and nothing failed getting there. */
  private fun firstFrame(): String {
    sim.waitStill()
    shot("first-frame")
    noErrors(0, "starting the app")
    val activity = sim.activity() ?: fail("no activity on screen")
    val texts = sim.texts()
    return "$activity, ${texts.size} labels"
  }

  /**
   * Each clickable label on the first screen opens without an error, and Back comes back to the
   * first screen.
   */
  private fun navigation(): String {
    sim.waitStill()
    val home = sim.activity()
    val homeTexts = sim.texts().toSet()
    val labels = clickableLabels(sim.nodes()).distinct().take(maxLabels)
    if (labels.isEmpty()) return "${SKIP}no clickable labels on the first screen"
    val problems = mutableListOf<String>()
    var opened = 0
    val left = mutableListOf<String>()
    val gone = mutableListOf<String>()
    labels.forEachIndexed { i, label ->
      if (sim.activity() == null) restart()
      // The first screen may have changed since (a message pushed the label down, onboarding is
      // done after a restart): scroll to the label, and skip it if it isn't there any more.
      if (sim.find(label).isEmpty()) runCatching { sim.scrollTo(label) }
      if (sim.find(label).isEmpty()) {
        gone += label
        return@forEachIndexed
      }
      val mark = sim.mark()
      runCatching { sim.tap(label) }
        .onFailure {
          problems += "\"$label\": ${it.message}"
          return@forEachIndexed
        }
      shot("navigation-${i + 1}-${safe(label)}")
      // The app's errors from the tap, and later from Back, all since [mark]: each reported once.
      val reported = mutableSetOf<JsonObject>()
      fun errorsSoFar() =
        sim
          .appErrors(mark)
          .filter { reported.add(it) }
          .forEach { problems += "\"$label\": ${describe(it)}" }
      errorsSoFar()
      // A tap that changed nothing on screen (a text field taking focus, a toggle) is not
      // navigation, and Back from the first screen would leave the app.
      if (sim.activity() == home && sim.texts().toSet() == homeTexts) return@forEachIndexed
      opened++
      sim.back()
      errorsSoFar()
      val back = sim.activity()
      when {
        // Back from where the label led left the app: a one-way flow (onboarding's "Skip"), as
        // a device does it. Noted, not failed; the sweep starts the app again.
        back == null -> {
          left += label
          restart()
        }
        back != home ||
          (homeTexts.isNotEmpty() && (homeTexts intersect sim.texts().toSet()).isEmpty()) -> {
          problems +=
            "\"$label\": Back went to $back showing ${sim.texts().take(5)}, not the first screen"
          // Return to where the sweep started, for the next label.
          repeat(3) { if (sim.activity() != null && sim.activity() != home) sim.back() }
          if (sim.activity() == null) restart()
        }
      }
    }
    if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    return "$opened of ${labels.size} labels opened a screen and Back returned: ${labels.joinToString()}" +
      (if (left.isEmpty()) "" else "; Back left the app after: ${left.joinToString()}") +
      (if (gone.isEmpty()) "" else "; no longer on the first screen: ${gone.joinToString()}")
  }

  /** The top activity re-created from its saved state, as a configuration change does. */
  private fun recreate(): String {
    sim.waitStill()
    val before = sim.activity()
    val texts = sim.texts().toSet()
    val mark = sim.mark()
    sim.command("recreate")
    sim.waitStill()
    shot("recreated")
    noErrors(mark, "re-creating ${before}")
    val after = sim.activity()
    if (after != before) fail("re-creating $before left $after on top")
    val lost = texts - sim.texts().toSet()
    return if (lost.isEmpty()) "the screen came back the same"
    else "the screen came back without: ${lost.take(5).joinToString()}"
  }

  /**
   * Developer options' "Don't keep activities": the first screen's activity, left for another
   * through one of its labels, is destroyed with only its saved state; Back creates it again from
   * that state. The screen comes back without an error and with its text.
   */
  private fun dontKeepActivities(): String {
    sim.waitStill()
    val home = sim.activity() ?: fail("no activity on screen")
    val texts = sim.texts().toSet()
    val labels = clickableLabels(sim.nodes()).distinct().take(maxLabels)
    if (labels.isEmpty()) return "${SKIP}no clickable labels on the first screen"
    fun dontKeep(on: Boolean) {
      sim.command(
        "settings",
        "namespace" to "global",
        "key" to "always_finish_activities",
        "value" to if (on) 1 else 0,
      )
    }
    var mark = sim.mark()
    dontKeep(true)
    try {
      for (label in labels) {
        if (sim.activity() != home) break
        if (sim.find(label).isEmpty()) continue
        if (runCatching { sim.tap(label) }.isFailure) continue
        val opened = sim.activity()
        if (opened == home) {
          // Not another activity (a toggle, a Compose destination): nothing was left behind.
          if (sim.texts().toSet() != texts) sim.back()
          continue
        }
        if (opened == null) {
          // A fresh simulator: the developer option and the events start over with it.
          restart()
          mark = sim.mark()
          dontKeep(true)
          continue
        }
        shot("dont-keep-activities-away")
        noErrors(mark, "leaving $home for $opened")
        sim.back()
        sim.waitStill()
        shot("dont-keep-activities-back")
        noErrors(mark, "creating $home again from its saved state")
        val back = sim.activity()
        if (back != home) fail("Back from $opened (\"$label\") went to $back, not $home")
        val lost = texts - sim.texts().toSet()
        if (lost.isNotEmpty()) {
          fail(
            "$home, destroyed behind $opened (\"$label\"), came back without: " +
              lost.take(5).joinToString(),
          )
        }
        return "$home, destroyed behind $opened (\"$label\"), came back the same from its saved state"
      }
      return "${SKIP}no label on the first screen opens another activity"
    } finally {
      dontKeep(false)
    }
  }

  /** A qualifier set and reset as configuration changes, with a screenshot of each. */
  private fun configuration(name: String, on: String, off: String): String {
    val mark = sim.mark()
    sim.command("qualifiers", "value" to on)
    sim.waitStill()
    shot(name)
    sim.command("qualifiers", "value" to off)
    sim.waitStill()
    noErrors(mark, "with $on")
    return "drawn with $on"
  }

  /**
   * The emulator's `tall` cutout, turned upright and then to landscape, where no status bar covers
   * it: a screenshot each, and the findings rules the launch turned on (`e2e.under-cutout` among
   * them) judge both screens. Back to no cutout and the rotation it had after.
   */
  private fun displayCutout(): String {
    val mark = sim.mark()
    val answer =
      try {
        sim.command("display", "cutout" to "tall")
      } catch (e: Exception) {
        return "${SKIP}this simulator has no display cutouts: ${e.message}"
      }
    if (answer["cutout"] == null) return "${SKIP}this simulator has no display cutouts"
    val rotation = answer["rotation"]?.jsonPrimitive?.intOrNull ?: 0
    try {
      // Upright first, whatever an earlier step or the launch left: the cutout at the top.
      sim.command("rotate", "value" to "portrait")
      sim.waitStill()
      shot("cutout-tall")
      scanFindings()
      sim.command("rotate", "value" to "landscape")
      sim.waitStill()
      shot("cutout-tall-landscape")
      scanFindings()
    } finally {
      sim.command("rotate", "value" to rotation)
      sim.command("display", "cutout" to "none")
      sim.waitStill()
    }
    noErrors(mark, "with a display cutout")
    return "drawn with the tall cutout, upright and in landscape"
  }

  private fun fontScale(): String {
    val mark = sim.mark()
    sim.command("fontScale", "value" to 2.0)
    sim.waitStill()
    shot("font-scale-2")
    sim.command("fontScale", "value" to 1.0)
    sim.waitStill()
    noErrors(mark, "at 2× font")
    return "drawn at 2× font"
  }

  /**
   * Overflow detection on the current screen: ellipsized TextViews, clipped text, Compose
   * `TextLayoutResult` visual overflow, and overlapping sibling text bounds.
   */
  private fun textOverflow(): String {
    sim.waitStill()
    shot("text-overflow")
    val hits =
      sim.nodes().mapNotNull { node ->
        val text = node.string("text") ?: return@mapNotNull null
        val bad = flags(node).filter { it in OVERFLOW_FLAGS }
        if (bad.isEmpty()) null else "\"$text\" (${bad.joinToString()})"
      }
    if (hits.isNotEmpty()) fail(hits.distinct().joinToString("\n"))
    return "no overflowing or overlapping text"
  }

  /**
   * Localization QA across [locales] (default: on-the-fly pseudolocales `en-XA` and `ar-XB`):
   * switches locale on the fly, captures a screenshot per locale, and reports text overflows,
   * missing translations, and hard-coded strings.
   */
  private fun localization(): String {
    if (locales.isEmpty()) {
      return "${SKIP}no locales configured: pass --locales (or --only localization)"
    }
    val baseline =
      runCatching { sim.command("localization") }.getOrNull()
        ?: return "${SKIP}this simulator has no localization command"
    val initialLocale = baseline.string("locale")?.takeIf { it.isNotEmpty() } ?: "en-US"
    val problems = mutableListOf<String>()
    val checked = mutableListOf<String>()
    try {
      for (locale in locales) {
        val mark = sim.mark()
        sim.command("qualifiers", "value" to localeQualifier(locale))
        sim.waitStill()
        shot("localization-${safe(locale)}")
        checked += locale
        val errors = sim.appErrors(mark)
        errors.forEach { problems += "[$locale] ${describe(it)}" }
        val args =
          if (allowUntranslated.isEmpty()) emptyArray()
          else
            arrayOf(
              "allowList" to
                kotlinx.serialization.json.JsonArray(
                  allowUntranslated.map { kotlinx.serialization.json.JsonPrimitive(it) },
                ),
            )
        val report = sim.command("localization", *args)
        report["overflows"]?.jsonArray?.forEach { entry ->
          val o = entry.jsonObject
          val text = o.string("text") ?: ""
          val reasons = o["flags"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
          problems += "[$locale] overflow: \"$text\" (${reasons.joinToString()})"
        }
        report["missingTranslations"]?.jsonArray?.forEach { entry ->
          val o = entry.jsonObject
          val text = o.string("text") ?: ""
          val res = o.string("resource")?.let { " (R.string.$it)" } ?: ""
          problems += "[$locale] missing translation: \"$text\"$res"
        }
        report["hardCodedStrings"]?.jsonArray?.forEach { entry ->
          val o = entry.jsonObject
          val text = o.string("text") ?: ""
          problems += "[$locale] hard-coded string: \"$text\""
        }
      }
    } finally {
      runCatching {
        sim.command("qualifiers", "value" to localeQualifier(initialLocale))
        sim.waitStill()
      }
    }
    if (problems.isNotEmpty()) fail(problems.distinct().joinToString("\n"))
    return "checked ${checked.joinToString()} with no overflows, missing translations, or hard-coded strings"
  }

  private fun localeQualifier(locale: String): String {
    val parts = locale.split('-', '_')
    if (parts.size == 1) return "+${parts[0].lowercase()}"
    val region = parts[1].removePrefix("r").uppercase()
    return "+${parts[0].lowercase()}-r$region"
  }

  /** No network: the app keeps running (its requests fail, as offline). */
  private fun offline(): String {
    val mark = sim.mark()
    try {
      sim.command("network", "mode" to "offline")
      sim.waitStill(5000)
      shot("offline")
      sim.command("recreate")
      sim.waitStill(5000)
      noErrors(mark, "offline")
    } finally {
      sim.command("network", "mode" to "wifi")
    }
    return "ran offline without errors"
  }

  /** Each notification posted has a channel, and tapping it opens the app without an error. */
  private fun notifications(): String {
    val posted = sim.notifications()
    if (posted.isEmpty()) return "${SKIP}the app posted no notification"
    val problems = mutableListOf<String>()
    var opened = 0
    for (n in posted) {
      val key = n.string("key") ?: continue
      val title = n.string("title") ?: key
      if (n.string("channel").isNullOrBlank()) problems += "\"$title\" has no channel"
      // A notification with nothing to open (an informational one) is not tapped.
      if (n["contentIntent"]?.jsonPrimitive?.booleanOrNull == false) continue
      opened++
      val mark = sim.mark()
      runCatching { sim.command("notification", "key" to key, "op" to "tap") }
        .onFailure { problems += "tapping \"$title\": ${it.message}" }
      sim.waitStill()
      sim.appErrors(mark).forEach { problems += "tapping \"$title\": ${describe(it)}" }
    }
    shot("notifications")
    if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    return "${posted.size} notifications, each with a channel; $opened tapped, each opening the app"
  }

  /** Intents the app started that nothing handles, over the whole run so far. */
  private fun unhandledIntents(): String {
    val unhandled =
      sim.appErrors().filter {
        it.string("kind") in setOf("startActivity", "startService", "bindService", "broadcast")
      }
    if (unhandled.isNotEmpty())
      fail(unhandled.distinctBy { describe(it) }.joinToString("\n") { describe(it) })
    return "every intent the app started was handled"
  }

  /** Permission requests the platform ignores (FINE without COARSE, say), over the run so far. */
  private fun ignoredPermissions(): String {
    val ignored = permissionResults(sim.events).filter { it.string("by") == "ignored" }
    if (ignored.isNotEmpty()) {
      fail(
        ignored
          .distinctBy { it.string("permission") }
          .joinToString("\n") { "${it.string("permission")}: ${it.string("reason") ?: "ignored"}" },
      )
    }
    return "no permission request was ignored"
  }

  /**
   * Every runtime permission revoked and denied, then a fresh start: the app copes without them.
   * `reset` revokes what the app was already granted (on its start, in the navigation sweep) and
   * clears earlier answers, which `policy` alone would leave in place across the restart.
   */
  private fun deniedPermissions(): String {
    val mark = sim.mark()
    if (!restartable()) return "${SKIP}a fresh start needs the CLI's `restart` (Simulator.startCli)"
    sim.permissions("reset" to true, "policy" to "deny")
    sim.command("restart", timeoutMillis = 300_000)
    sim.waitStill(5000)
    shot("permissions-denied")
    val requested = permissionResults(sim.events.drop(mark)).mapNotNull { it.string("permission") }
    noErrors(mark, "with every permission denied")
    return if (requested.isEmpty()) "started with every permission denied"
    else "started with every permission denied (asked for: ${requested.distinct().joinToString()})"
  }

  // -- helpers ---------------------------------------------------------------------------------

  /**
   * The app again: a fresh simulator JVM with its data kept, through the CLI's `restart`; a session
   * without the CLI (Simulator.start) launches its activity again instead.
   */
  private fun restart() {
    if (restartable()) sim.command("restart", timeoutMillis = 300_000) else sim.command("launch")
    sim.waitStill()
  }

  /**
   * Whether the session has `restart`: the CLI's supervisor does, a bare simulator JVM does not.
   */
  private fun restartable(): Boolean = sim.session is CliSession

  /** Each per-permission result of the `permissions` events among [events]. */
  internal fun permissionResults(events: List<JsonObject>): List<JsonObject> =
    events
      .filter { it.string("event") == "permissions" }
      .flatMap { event ->
        runCatching { event["results"]!!.jsonArray.map { it.jsonObject } }.getOrDefault(emptyList())
      }

  /**
   * What a user reads on each clickable thing: its own text or description, else the first label
   * inside its bounds. Compose's unmerged tree puts a button's label on a child node after it.
   */
  internal fun clickableLabels(nodes: List<JsonObject>): List<String> {
    val out = mutableListOf<String>()
    nodes.forEachIndexed { i, node ->
      // A text field takes focus and the keyboard, not the user somewhere else.
      if ("clickable" !in flags(node) || "editable" in flags(node)) return@forEachIndexed
      val own = node.string("text") ?: node.string("desc")
      if (!own.isNullOrBlank()) {
        out += own
        return@forEachIndexed
      }
      val box = bounds(node) ?: return@forEachIndexed
      for (inner in nodes.drop(i + 1)) {
        if ("clickable" in flags(inner)) break
        val b = bounds(inner) ?: continue
        if (b[0] < box[0] || b[1] < box[1] || b[2] > box[2] || b[3] > box[3]) continue
        val label = inner.string("text") ?: inner.string("desc")
        if (!label.isNullOrBlank()) {
          out += label
          break
        }
      }
    }
    return out
  }

  private fun bounds(node: JsonObject): List<Int>? = runCatching {
    node["bounds"]!!.jsonArray.map { it.toString().toInt() }
  }
    .getOrNull()
    ?.takeIf { it.size == 4 }

  private fun flags(node: JsonObject): List<String> = runCatching {
    node["flags"]!!.jsonArray.map { it.toString().trim('"') }
  }
    .getOrDefault(emptyList())

  private fun describe(error: JsonObject): String {
    val intent = error["intent"] as? JsonObject
    val what =
      listOfNotNull(
          error.string("message"),
          intent?.string("action"),
          intent?.string("data"),
          intent?.string("component"),
        )
        .joinToString(" ")
    return "${error.string("kind") ?: "error"}${if (what.isEmpty()) "" else ": $what"}"
  }

  private fun safe(label: String) = label.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').take(40)
}

/** Writes [results] as one JUnit XML test suite, which CI systems show per check. */
public fun writeJUnitXml(suite: String, results: List<CheckResult>, file: File) {
  fun esc(s: String) =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
  val failures = results.count { it.outcome == CheckOutcome.FAILED }
  val skipped = results.count { it.outcome == CheckOutcome.SKIPPED }
  val time = results.sumOf { it.durationMillis } / 1000.0
  val xml = buildString {
    append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
    append(
      "<testsuite name=\"${esc(suite)}\" tests=\"${results.size}\" failures=\"$failures\" " +
        "errors=\"0\" skipped=\"$skipped\" time=\"$time\">\n",
    )
    for (r in results) {
      append(
        "  <testcase classname=\"${esc(suite)}\" name=\"${esc(r.name)}\" time=\"${r.durationMillis / 1000.0}\">\n",
      )
      when (r.outcome) {
        CheckOutcome.FAILED ->
          append(
            "    <failure message=\"${esc(r.message.lineSequence().first())}\">${esc(r.message)}</failure>\n",
          )
        CheckOutcome.SKIPPED -> append("    <skipped message=\"${esc(r.message)}\"/>\n")
        CheckOutcome.PASSED -> Unit
      }
      val out =
        listOfNotNull(r.message.takeIf { r.outcome == CheckOutcome.PASSED && it.isNotEmpty() }) +
          r.screenshots.map { "screenshot: ${it.path}" }
      if (out.isNotEmpty()) append("    <system-out>${esc(out.joinToString("\n"))}</system-out>\n")
      append("  </testcase>\n")
    }
    append("</testsuite>\n")
  }
  file.absoluteFile.parentFile?.mkdirs()
  file.writeText(xml)
}

package ee.schimke.composeai.simulator.scenario

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Matches simulator `error` events (with `exception`, `message`, `stack`, and optional `causes`)
 * against a scenario's `expect: { crash: ... }` assertion, and extracts crash expectations from
 * live events or pasted stack traces.
 */
object CrashMatcher {

  private val FRAMEWORK_PREFIXES =
    listOf(
      "java.",
      "javax.",
      "jdk.",
      "sun.",
      "kotlin.",
      "kotlinx.",
      "android.",
      "androidx.",
      "com.android.",
      "dalvik.",
      "org.robolectric.",
      "ee.schimke.composeai.simulator.",
    )

  /**
   * Evaluates `expect.crash`:
   * - `false`: passes when no app crash occurred.
   * - `true`: passes when any app crash occurred.
   * - `{ exception, frame, frames, message }`: passes when an `error` event matches every given
   *   field (simple or full exception name; substring match on any stack frame or cause frame).
   */
  fun evaluate(
    expected: JsonElement,
    events: List<JsonObject>,
    fallbackError: String? = null,
  ): ScenarioRunner.AssertionOutcome {
    val errors = ScenarioPhoneSteps.appErrors(events).toMutableList()
    if (fallbackError != null && errors.isEmpty()) {
      errors += buildJsonObject {
        put("event", "error")
        put("kind", "crash")
        put("message", fallbackError)
      }
    }

    val bool = (expected as? JsonPrimitive)?.booleanOrNull
    if (bool != null) {
      val hasCrash = errors.isNotEmpty()
      val passed = hasCrash == bool
      return ScenarioRunner.AssertionOutcome(
        key = "crash",
        passed = passed,
        expected = expected,
        actual = if (hasCrash) summarize(errors.first()) else "no crash",
        detail = if (passed) null else errors.firstOrNull()?.toString()?.take(400),
      )
    }

    val spec =
      expected as? JsonObject
        ?: return ScenarioRunner.AssertionOutcome(
          key = "crash",
          passed = false,
          expected = expected,
          actual = "invalid crash spec (expected boolean or object)",
        )

    val matched = errors.firstOrNull { matchesEvent(it, spec) }
    return ScenarioRunner.AssertionOutcome(
      key = "crash",
      passed = matched != null,
      expected = expected,
      actual =
        when {
          matched != null -> summarize(matched)
          errors.isNotEmpty() ->
            "unmatched errors: ${errors.joinToString("; ", transform = ::summarize)}"
          else -> "no crash"
        },
      detail = if (matched != null) null else errors.firstOrNull()?.toString()?.take(400),
    )
  }

  /** True when [event] satisfies every constraint in [spec]. */
  fun matchesEvent(event: JsonObject, spec: JsonObject): Boolean {
    val wantException = (spec["exception"] as? JsonPrimitive)?.contentOrNull
    val wantMessage = (spec["message"] as? JsonPrimitive)?.contentOrNull
    val wantFrames = buildList {
      (spec["frame"] as? JsonPrimitive)?.contentOrNull?.let(::add)
      (spec["frames"] as? JsonArray)?.forEach { el ->
        (el as? JsonPrimitive)?.contentOrNull?.let(::add)
      }
    }

    val exceptions = collectExceptions(event)
    val messages = collectMessages(event)
    val frames = collectFrames(event)

    if (wantException != null) {
      val ok =
        exceptions.any { matchesExceptionName(it, wantException) } ||
          messages.any { it.contains(wantException) }
      if (!ok) return false
    }
    if (wantMessage != null) {
      if (messages.none { it.contains(wantMessage) }) return false
    }
    for (frame in wantFrames) {
      val ok = frames.any { it.contains(frame) } || messages.any { it.contains(frame) }
      if (!ok) return false
    }
    return true
  }

  /**
   * Builds a concise `crash` expectation object (`exception` + first app `frame`) from a live
   * simulator `error` event, or null if the event carries no exception or stack information.
   */
  fun extractExpectation(event: JsonObject): JsonObject? {
    val rawException = (event["exception"] as? JsonPrimitive)?.contentOrNull
    val frames = collectFrames(event)
    val message = (event["message"] as? JsonPrimitive)?.contentOrNull
    if (rawException == null && frames.isEmpty() && message == null) return null

    val exceptionName = rawException?.substringAfterLast('.')?.substringAfterLast('$')
    val primaryFrame =
      frames.firstOrNull { frame -> FRAMEWORK_PREFIXES.none { frame.startsWith(it) } }
        ?: frames.firstOrNull()
    val cleanFrame = primaryFrame?.substringBefore('(')?.trim()

    return buildJsonObject {
      if (!exceptionName.isNullOrBlank()) put("exception", exceptionName)
      if (!cleanFrame.isNullOrBlank()) put("frame", cleanFrame)
      if (exceptionName.isNullOrBlank() && cleanFrame.isNullOrBlank() && !message.isNullOrBlank()) {
        put("message", message.take(120))
      }
    }
  }

  /**
   * Parses a pasted JVM/Android stack trace (e.g. from Play Console, Crashlytics, or logcat) into a
   * `crash` expectation object (`{ exception, frame }`).
   */
  fun parseStackTrace(stackTrace: String): JsonObject {
    var exceptionName: String? = null
    val frames = mutableListOf<String>()
    val exceptionRegex =
      Regex("""(?:Caused by:\s*)?([A-Za-z0-9_$.]+(?:Exception|Error|Throwable))(?::.*)?""")
    val frameRegex = Regex("""^\s*at\s+([A-Za-z0-9_$.<>]+)\(.*\)\s*$""")

    for (rawLine in stackTrace.lines()) {
      val line = rawLine.trim()
      if (line.isEmpty()) continue
      val frameMatch = frameRegex.matchEntire(line)
      if (frameMatch != null) {
        frames += frameMatch.groupValues[1]
        continue
      }
      if (exceptionName == null || line.startsWith("Caused by:")) {
        val exMatch = exceptionRegex.find(line)
        if (exMatch != null) {
          exceptionName = exMatch.groupValues[1].substringAfterLast('.')
        }
      }
    }

    val primaryFrame =
      frames.firstOrNull { frame -> FRAMEWORK_PREFIXES.none { frame.startsWith(it) } }
        ?: frames.firstOrNull()

    return buildJsonObject {
      exceptionName?.let { put("exception", it) }
      primaryFrame?.let { put("frame", it) }
    }
  }

  private fun matchesExceptionName(actual: String, expected: String): Boolean =
    actual == expected || actual.endsWith(".$expected") || actual.endsWith("$$expected")

  private fun collectExceptions(event: JsonObject): List<String> = buildList {
    (event["exception"] as? JsonPrimitive)?.contentOrNull?.let(::add)
    (event["causes"] as? JsonArray)?.forEach { cause ->
      ((cause as? JsonObject)?.get("exception") as? JsonPrimitive)?.contentOrNull?.let(::add)
    }
  }

  private fun collectMessages(event: JsonObject): List<String> = buildList {
    (event["message"] as? JsonPrimitive)?.contentOrNull?.let(::add)
    (event["causes"] as? JsonArray)?.forEach { cause ->
      ((cause as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull?.let(::add)
    }
  }

  private fun collectFrames(event: JsonObject): List<String> = buildList {
    (event["stack"] as? JsonArray)?.forEach { el ->
      (el as? JsonPrimitive)?.contentOrNull?.let(::add)
    }
    (event["causes"] as? JsonArray)?.forEach { cause ->
      ((cause as? JsonObject)?.get("stack") as? JsonArray)?.forEach { el ->
        (el as? JsonPrimitive)?.contentOrNull?.let(::add)
      }
    }
  }

  private fun summarize(event: JsonObject): String {
    val ex = (event["exception"] as? JsonPrimitive)?.contentOrNull
    val msg = (event["message"] as? JsonPrimitive)?.contentOrNull
    val topFrame = ((event["stack"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull
    return when {
      ex != null && topFrame != null -> "$ex at $topFrame"
      ex != null && msg != null -> "$ex: $msg"
      msg != null -> msg.take(200)
      else -> event.toString().take(200)
    }
  }
}

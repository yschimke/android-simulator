package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.simulator.errors.ErrorReport
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The `errors` command: the app's own from its log, as it arrives, and what apksim counts itself:
 * requests that failed, and what of the framework it has nothing behind. The app's go on over a
 * restart; apksim starts counting again with each process, so its counts are the present one's.
 */
internal class AgloseErrors(private val app: () -> AgloseApp) {
  private val counted = LinkedHashMap<Pair<String, String>, Long>()
  private var dropped = 0L

  /** The gaps at the last `clear`, of this process: apksim cannot forget them. */
  private var cleared = emptyMap<String, Long>()

  @Synchronized
  fun started() {
    cleared = emptyMap()
  }

  fun logged(line: AgloseApp.LogLine) {
    val crash = AgloseCrash.of(line)
    if (crash != null) add("uncaught", "${crash.exception} (thread ${crash.thread})")
    else add(line.tag, withoutStack(line.message))
  }

  /** apksim ended the app for holding its main thread. */
  fun stalled(why: String) = add("anr", why)

  @Synchronized
  private fun add(area: String, message: String) {
    val key = area.trim() to message.trim()
    if (key in counted || counted.size < MAX) counted.merge(key, 1, Long::plus) else dropped++
  }

  @Synchronized
  fun handle(request: JsonObject): JsonObject =
    when (val op = request.string("op") ?: "list") {
      "list" -> report(request.int("max") ?: Int.MAX_VALUE)
      "clear" -> {
        cleared = gaps()
        app().command("network failures clear")
        counted.clear()
        dropped = 0
        buildJsonObject { put("cleared", true) }
      }
      else -> throw IllegalArgumentException("errors op is list or clear, not $op")
    }

  private fun report(max: Int): JsonObject {
    // An app that has ended answers nothing, and what it logged is still to be read.
    val apksim = reading {
      gaps()
        .mapValues { (name, count) -> count - (cleared[name] ?: 0) }
        .filterValues { it > 0 }
        .map { (name, count) -> ErrorReport.Entry(ErrorReport.SIMULATOR, "gap", name, count) }
    }
      .orEmpty()
    val (network, unlisted) = reading(::failures) ?: (emptyList<ErrorReport.Entry>() to 0L)
    val entries =
      apksim +
        network +
        counted.map { (key, count) ->
          ErrorReport.Entry(ErrorReport.APP, key.first, key.second, count)
        }
    val missed = dropped + unlisted
    return buildJsonObject {
      put(
        "errors",
        JsonArray(
          entries.take(max).map {
            buildJsonObject {
              put("source", it.source)
              put("area", it.area)
              put("message", it.message)
              put("count", it.count)
            }
          },
        ),
      )
      put(
        "counts",
        buildJsonObject {
          for (source in listOf(ErrorReport.SIMULATOR, ErrorReport.NETWORK, ErrorReport.APP)) {
            put(source, entries.count { it.source == source })
          }
        },
      )
      put("truncated", entries.size > max)
      put("dropped", missed)
      put(
        "summary",
        JsonArray(ErrorReport.summary(entries, missed, SUMMARY_LINES).map(::JsonPrimitive)),
      )
    }
  }

  private fun <T> reading(read: () -> T): T? = runCatching(read).getOrNull()

  /** `CLASS.method(ARGS)RESULT: xN`, one for each native method that has nothing behind it. */
  private fun gaps(): Map<String, Long> =
    GAP.findAll(app().command("gaps")).associate { it.groupValues[1] to it.groupValues[2].toLong() }

  /** `N failed: LAST | LAST`: the newest few, and how many came before those. */
  private fun failures(): Pair<List<ErrorReport.Entry>, Long> {
    val answer = app().command("network failures")
    val total =
      answer.substringBefore(' ').toLongOrNull() ?: return emptyList<ErrorReport.Entry>() to 0L
    val listed = answer.substringAfter(" failed: ", "").split(" | ").filter(String::isNotBlank)
    val entries =
      listed
        .groupingBy { it }
        .eachCount()
        .map { (line, count) ->
          ErrorReport.Entry(ErrorReport.NETWORK, "request", line, count.toLong())
        }
    return entries to (total - listed.size).coerceAtLeast(0)
  }

  companion object {
    val FIELDS = mapOf("errors" to setOf("op", "max"))

    /** As many as the simulator's report keeps, and its summary shows. */
    private const val MAX = 1_000
    private const val SUMMARY_LINES = 25
    private val GAP = Regex("([\\w.$]+\\([^)\\s]*\\)\\S*): x(\\d+)")

    /** What was logged, and an exception's own line, without the stack that `logcat` has. */
    internal fun withoutStack(message: String): String {
      val stack = message.indexOf("\n\tat ")
      if (stack < 0) return message
      val head = message.substring(0, stack)
      val exception = head.lastIndexOf('\n')
      return if (exception < 0) head
      else head.substring(0, exception) + ": " + head.substring(exception + 1)
    }
  }
}

/**
 * The app's errors from its log, an exception's stack with what was logged with it. apksim gives a
 * line at a time and not where an entry starts, so a message of several lines is several errors.
 * The last one is known to be whole when another comes, or at [flush].
 */
internal class AgloseLogEntries(private val entry: (AgloseApp.LogLine) -> Unit) {
  private var first: AgloseApp.LogLine? = null
  private val lines = mutableListOf<String>()

  @Synchronized
  fun add(line: AgloseApp.LogLine) {
    if (!continues(line)) flush()
    if (line.level != 'E' && line.level != 'F') return
    if (first == null) first = line
    lines += line.message
  }

  @Synchronized
  fun flush() {
    val line = first ?: return
    val message = lines.joinToString("\n")
    first = null
    lines.clear()
    entry(line.copy(message = message))
  }

  private fun continues(line: AgloseApp.LogLine): Boolean {
    val of = first ?: return false
    if (line.tag != of.tag || line.level != of.level || line.thread != of.thread) return false
    if (STACK.containsMatchIn(line.message)) return true
    // A crash's own lines, and the exception that a message was logged with.
    return lines.none(STACK::containsMatchIn) &&
      (of.message.startsWith(AgloseCrash.FATAL) || EXCEPTION.matches(line.message))
  }

  companion object {
    private val STACK = Regex("^\\s+(at |\\.\\.\\. \\d+ more|Suppressed: )|^Caused by: ")
    private val EXCEPTION = Regex("(?:[a-z][\\w$]*\\.)+[A-Z][\\w$]*(?:: .*)?")
  }
}

/** An uncaught exception, as `AndroidRuntime` logs it when it ends the app. */
internal class AgloseCrash(val thread: String, val exception: String, val stack: List<String>) {
  /** The first frame in [pkg]'s own code, through the causes too. */
  fun frame(pkg: String?): String? {
    if (pkg.isNullOrEmpty()) return null
    return stack.firstOrNull { it.startsWith("$pkg.") }
  }

  companion object {
    const val FATAL = "FATAL EXCEPTION: "

    fun of(line: AgloseApp.LogLine): AgloseCrash? {
      if (line.tag != "AndroidRuntime" || !line.message.startsWith(FATAL)) return null
      val lines = line.message.lines()
      val rest = lines.drop(1).dropWhile { it.startsWith("Process: ") }
      return AgloseCrash(
        thread = lines.first().removePrefix(FATAL),
        exception = rest.firstOrNull().orEmpty(),
        stack = rest.filter { it.startsWith("\tat ") }.map { it.removePrefix("\tat ") },
      )
    }
  }
}

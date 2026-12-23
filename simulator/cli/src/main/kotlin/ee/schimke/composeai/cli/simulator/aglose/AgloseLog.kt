package ee.schimke.composeai.cli.simulator.aglose

import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The app's log, kept as it arrives, for the control protocol's `logcat` `dump` and `clear` with
 * the simulator's own fields. It holds the last [capacity] lines, and goes on over a restart.
 */
internal class AgloseLog(private val capacity: Int = CAPACITY) {
  /** One process of the app. Its first lines come before the client says its [pid]. */
  class Run {
    @Volatile var pid = 0L
  }

  private class Entry(val line: AgloseApp.LogLine, val time: String, val run: Run)

  private val entries = ArrayDeque<Entry>()

  /** The index of the first entry kept: what a viewer's `since` counts from. */
  private var first = 0

  /** Counts the clears, from a random start: a viewer's of another run does not match it. */
  private var generation = Random.nextInt(1 shl 30)

  @Synchronized
  fun add(line: AgloseApp.LogLine, run: Run) {
    if (entries.size == capacity) {
      entries.removeFirst()
      first++
    }
    entries += Entry(line, TIME.format(line.time.atZone(ZoneId.systemDefault())), run)
  }

  fun handle(request: JsonObject): JsonObject =
    when (val op = request.string("op") ?: "dump") {
      "dump" -> dump(request)
      "clear" -> clear()
      else ->
        throw IllegalArgumentException(
          "logcat: the aglose backend's `op` is dump or clear, not $op",
        )
    }

  @Synchronized
  private fun clear(): JsonObject {
    entries.clear()
    first = 0
    generation++
    return buildJsonObject { put("cleared", true) }
  }

  @Synchronized
  private fun dump(request: JsonObject): JsonObject {
    val since = request.int("since") ?: 0
    val next = first + entries.size
    val reset =
      since > 0 && ((request.int("generation") ?: generation) != generation || since > next)
    val matches = filter(request)
    val matched =
      entries.drop(if (reset) 0 else (since - first).coerceAtLeast(0)).filter { matches(it.line) }
    val shown = matched.takeLast((request.int("tail") ?: MAX_DUMP).coerceIn(0, MAX_DUMP))
    return buildJsonObject {
      put(
        "lines",
        JsonArray(
          shown.map {
            val line = it.line
            JsonPrimitive(
              String.format(
                Locale.ROOT,
                "%s %5d %5d %c %s: %s",
                it.time,
                it.run.pid,
                line.thread,
                line.level,
                line.tag,
                line.message,
              ),
            )
          },
        ),
      )
      put(
        "entries",
        JsonArray(
          shown.map {
            buildJsonObject {
              put("time", it.time)
              put("level", it.line.level.toString())
              put("tag", it.line.tag)
              put("message", it.line.message)
              put("pid", it.run.pid)
            }
          },
        ),
      )
      put("matched", matched.size)
      put("truncated", shown.size < matched.size)
      put("next", next)
      put("reset", reset)
      put("generation", generation)
    }
  }

  private fun filter(request: JsonObject): (AgloseApp.LogLine) -> Boolean {
    val byTag =
      (request["filters"] as? JsonObject).orEmpty().mapValues { (tag, level) ->
        priority((level as? JsonPrimitive)?.content ?: "$tag: $level")
      }
    val fallback = priority(request.string("default") ?: "V")
    val regex = request.string("regex")?.toRegex()
    return { line ->
      LEVELS.indexOf(line.level) >= (byTag[line.tag] ?: fallback) &&
        regex?.containsMatchIn(line.message) != false
    }
  }

  private fun priority(level: String): Int =
    when (val name = level.uppercase(Locale.ROOT)) {
      "S" -> Int.MAX_VALUE
      "A" -> LEVELS.indexOf('F')
      else -> {
        require(name.length == 1 && name in LEVELS) { "logcat: unknown log level $level" }
        LEVELS.indexOf(name)
      }
    }

  companion object {
    val FIELDS = setOf("op", "filters", "default", "regex", "tail", "since", "generation")

    private const val CAPACITY = 20_000

    /** The simulator's own cap. */
    private const val MAX_DUMP = 5_000
    private const val LEVELS = "VDIWEF"
    private val TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
  }
}

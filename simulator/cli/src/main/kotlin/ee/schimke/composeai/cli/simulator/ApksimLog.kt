package ee.schimke.composeai.cli.simulator

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * apksim's log as the control protocol's `logcat` answers it. apksim gives the last lines of its
 * buffer, unnumbered; a viewer polls from an index (`since`), so each read is joined to the last by
 * the lines they share.
 */
internal class ApksimLog(private val capacity: Int = CAPACITY) {
  private var lines: List<String> = emptyList()

  /** The index of [lines]' first: what a viewer's `since` counts from. */
  private var first = 0

  /** The latest line read, kept over a [clear] so that what was cleared is not read as new. */
  private var tail: List<String> = emptyList()
  private var generation = kotlin.random.Random.nextInt(1 shl 30)

  /** [read]: apksim's last lines now. Those after the ones already here are added. */
  @Synchronized
  fun update(read: List<String>) {
    val known = tail
    val end =
      if (known.isEmpty()) 0
      else
        (read.size downTo 1).firstOrNull { end ->
          val n = minOf(end, known.size)
          read.subList(end - n, end) == known.takeLast(n)
        } ?: 0
    val all = lines + read.drop(end)
    lines = all.takeLast(capacity)
    first += all.size - lines.size
    if (read.isNotEmpty()) tail = read.takeLast(JOIN)
  }

  /** [line], from a log that is followed: always a new one. */
  @Synchronized
  fun append(line: String) {
    if (lines.size >= capacity) first++
    lines = (lines + line).takeLast(capacity)
  }

  @Synchronized
  fun clear(): JsonObject {
    lines = emptyList()
    first = 0
    generation++
    return buildJsonObject { put("cleared", true) }
  }

  @Synchronized
  fun dump(request: JsonObject): JsonObject {
    fun int(key: String) = (request[key] as? JsonPrimitive)?.intOrNull
    fun string(key: String) = (request[key] as? JsonPrimitive)?.contentOrNull
    val since = int("since") ?: 0
    val next = first + lines.size
    val reset = since > 0 && ((int("generation") ?: generation) != generation || since > next)
    val least = LEVELS.indexOf(string("default") ?: "V")
    require(least >= 0) { "logcat: `default` is one of $LEVELS" }
    val regex = string("regex")?.toRegex()
    val matched =
      lines
        .drop(if (reset) 0 else (since - first).coerceAtLeast(0))
        .map { it to THREADTIME.matchEntire(it)?.groupValues }
        .filter { (line, parts) ->
          LEVELS.indexOf(parts?.get(3) ?: "V") >= least &&
            regex?.containsMatchIn(parts?.get(5) ?: line) != false
        }
    val shown = matched.takeLast((int("tail") ?: int("lines") ?: CAPACITY).coerceAtLeast(0))
    return buildJsonObject {
      put("lines", JsonArray(shown.map { JsonPrimitive(it.first) }))
      put(
        "entries",
        JsonArray(
          shown.map { (line, parts) ->
            buildJsonObject {
              put("time", parts?.get(1).orEmpty())
              put("level", parts?.get(3) ?: "V")
              put("tag", parts?.get(4)?.trim().orEmpty())
              put("message", parts?.get(5) ?: line)
              parts?.get(2)?.toLongOrNull()?.let { put("pid", it) }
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

  companion object {
    val FIELDS = setOf("op", "tail", "lines", "since", "generation", "default", "regex")

    /** The lines asked of apksim each time, and kept. */
    const val CAPACITY = 2_000
    /** How many of the last lines must match for a read to join the one before it. */
    private const val JOIN = 8
    private const val LEVELS = "VDIWEF"

    /** `12-24 12:03:35.981 20354 20355 W tag: message`. */
    private val THREADTIME =
      Regex("""(\d\d-\d\d \d\d:\d\d:\d\d\.\d+)\s+(\d+)\s+\d+\s+([VDIWEF])\s+(.*?): ?(.*)""")
  }
}

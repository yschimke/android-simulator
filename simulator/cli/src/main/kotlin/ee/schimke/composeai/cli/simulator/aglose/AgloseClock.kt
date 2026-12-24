package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The device's wall clock (`clock`), which outlives the app: a restarted one is started with it, so
 * its `Application.onCreate()` reads it too. apksim's uptime clock is not part of it.
 */
internal class AgloseClock(
  time: String? = null,
  private var zone: String? = null,
  private val sleep: (Long) -> Unit = Thread::sleep,
  private val app: () -> AgloseApp,
) {
  /** Where a stopped clock stands. */
  private var frozenAt: Instant? = null
  /** What a running one is ahead of this machine's, when it was set. */
  private var aheadMs: Long? = null

  init {
    time?.let { set(Instant.parse(it.removeSuffix(FROZEN)), it.endsWith(FROZEN)) }
  }

  /** The launch options for the app's next start. */
  fun options(): List<String> =
    (zone?.let { listOf("--timezone", it) } ?: emptyList()) +
      (frozenAt?.let { listOf("--clock", "$it$FROZEN") }
        ?: aheadMs?.let { listOf("--clock", "${System.currentTimeMillis() + it}") }
        ?: emptyList())

  fun handle(request: JsonObject): JsonObject {
    val time = request.string("time")
    val millis = request["timeMillis"]?.let { it.jsonPrimitive.longOrNull }
    val advanceMs = request.int("advanceMs") ?: 0
    require(advanceMs in 0..MAX_ADVANCE_MS) {
      "clock: `advanceMs` waits on apksim, so it is 0 to $MAX_ADVANCE_MS, not $advanceMs"
    }
    request.string("timeZone")?.let {
      try {
        ZoneId.of(it)
      } catch (e: DateTimeException) {
        throw IllegalArgumentException("clock: unknown `timeZone` $it", e)
      }
      app().command("timezone $it")
      zone = it
    }
    if (request.boolean("reset") == true) {
      app().command("clock real")
      frozenAt = null
      aheadMs = null
    }
    val frozen = request.boolean("frozen")
    val at = time?.let { parse(it, zone) } ?: millis?.let(Instant::ofEpochMilli)
    if (at != null || frozen != null && frozen != (frozenAt != null)) {
      tell(at ?: now(), frozen ?: (frozenAt != null))
    }
    if (advanceMs > 0) {
      sleep(advanceMs.toLong())
      frozenAt?.let { tell(it.plusMillis(advanceMs.toLong()), true) }
    }
    return buildJsonObject {
      put("time", now().toString())
      put("timeMillis", now().toEpochMilli())
      put("timeZone", zone ?: app().command("timezone").substringBefore(' '))
      put("frozen", frozenAt != null)
    }
  }

  private fun now(): Instant =
    frozenAt ?: Instant.ofEpochMilli(System.currentTimeMillis() + (aheadMs ?: 0))

  private fun tell(at: Instant, frozen: Boolean) {
    val answer = app().command("clock $at" + if (frozen) " frozen" else "")
    // An older build takes the time, says nothing of the word it does not know, and runs on.
    check(!frozen || "(frozen)" in answer) { "clock: this apksim build cannot stop its clock" }
    set(at, frozen)
  }

  private fun set(at: Instant, frozen: Boolean) {
    frozenAt = at.takeIf { frozen }
    aheadMs = if (frozen) null else at.toEpochMilli() - System.currentTimeMillis()
  }

  companion object {
    /** Says in apksim's `--clock` that the clock stands still. */
    const val FROZEN = ",frozen"
    private const val MAX_ADVANCE_MS = 60_000

    val FIELDS =
      mapOf(
        "clock" to setOf("time", "timeMillis", "timeZone", "frozen", "advanceMs", "reset"),
      )

    /** Whether the apksim that [launcher] starts takes a clock that stands still. */
    fun stops(launcher: File): Boolean = runCatching {
      "[$FROZEN]" in launcher.readText()
    }
      .getOrDefault(false)

    /** An ISO-8601 [time], one with no offset in [zone] or this machine's. */
    fun parse(time: String, zone: String?): Instant = runCatching {
      Instant.parse(time)
    }
      .recoverCatching { OffsetDateTime.parse(time).toInstant() }
      .recoverCatching {
        LocalDateTime.parse(time)
          .atZone(zone?.let(ZoneId::of) ?: ZoneId.systemDefault())
          .toInstant()
      }
      .getOrElse { throw IllegalArgumentException("clock: `time` is ISO-8601, not $time") }
  }
}

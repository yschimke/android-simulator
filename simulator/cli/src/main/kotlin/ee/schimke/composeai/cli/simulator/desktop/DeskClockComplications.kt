package ee.schimke.composeai.cli.simulator.desktop

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * What each of the desk clock's complication slots shows, and the desktop's data behind it.
 *
 * A slot's choice is one of:
 * - `weather`, `battery`, `sun` (the next sunrise or sunset): **the desktop's own data**, sent as
 *   the simulator's inline complications and refreshed as it changes: the weather from [OpenMeteo]
 *   where the host is, the host's battery ([HostData.battery]);
 * - `<package>/<class>[@<type>]`: a `ComplicationDataSourceService`, the face's own or another
 *   installed APK's, bound as a watch binds one;
 * - `none`: the slot empty.
 *
 * Choices come from `--complication` (this launch), else from the right-click menu (kept in the
 * face's profile, [stateFile]), else the default: the face's own sources in its slots' order, then
 * the desktop's weather, battery and sun in the slots left. The watch also gets the host's time
 * zone and clock format (`clock`), its battery (`battery`) and the weather (`weather`), which Watch
 * Face Format faces read whatever their slots hold.
 */
internal class DeskClockComplications(
  private val face: DeskClock.Face,
  private val send: (JsonObject) -> CompletableFuture<JsonObject>,
  private val log: (String) -> Unit,
  /** `--complication`'s choices, by slot: they win over the menu's. */
  private val launchChoices: Map<Int, String> = emptyMap(),
  private val stateFile: File? = null,
  /** `--weather`: a place, `<lat>,<lon>`, or null for no weather. */
  private val weatherPlace: String? = HostData.placeOfZone(),
  private val weather: OpenMeteo = OpenMeteo(),
  private val battery: () -> HostData.Battery? = { HostData.battery() },
  private val zone: () -> ZoneId = ZoneId::systemDefault,
  private val is24Hour: Boolean = HostData.is24Hour(),
  private val fahrenheit: Boolean = HostData.fahrenheit(),
) {

  /** A slot of the face: its id, the wire types it takes, and where it is on the face. */
  data class Slot(val id: Int, val types: List<Int>, val where: String)

  /** One choice for a slot, as the menu shows it. */
  data class Option(val value: String, val label: String)

  @Volatile private var slots: List<Slot> = emptyList()
  /** Every slot's id, disabled ones too, in the face's order: a WFF default's position is in it. */
  @Volatile private var allSlotIds: List<Int> = emptyList()
  /** The menu's choices, by slot, as kept in [stateFile]. */
  private val saved: MutableMap<Int, String> = readSaved().toMutableMap()
  /** What each slot was last given, to send only changes. */
  private val applied = mutableMapOf<Int, String>()
  @Volatile private var report: OpenMeteo.Report? = null
  @Volatile private var weatherProblem: String? = null
  @Volatile private var lastBattery: HostData.Battery? = null
  private val hostBattery: Boolean
  private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "desk-clock-complications").apply { isDaemon = true }
  }

  init {
    lastBattery = battery()
    hostBattery = lastBattery != null
  }

  /** The face is set: read its slots, give the watch the desktop's data, and fill the slots. */
  fun start(faceWidthPx: Int) {
    executor.execute {
      slots = readSlots(faceWidthPx)
      sendClock()
      lastBattery?.let(::sendBattery)
      apply()
      // The weather first, at once; then every half hour, or sooner after a failure.
      if (weatherPlace != null) executor.execute(::refreshWeather)
      executor.scheduleWithFixedDelay(::tick, TICK_S, TICK_S, TimeUnit.SECONDS)
    }
  }

  fun close() {
    executor.shutdownNow()
  }

  // ---- the menu --------------------------------------------------------------------------------

  fun slots(): List<Slot> = slots

  /** What [slot] can show: the default, none, the face's sources, and the desktop's data. */
  fun options(slot: Slot): List<Option> = buildList {
    add(Option(DEFAULT, "Face default"))
    add(Option(NONE, "None"))
    for (source in face.complicationSources) {
      add(Option("${face.packageName}/$source", source.substringAfterLast('.') + " (this face)"))
    }
    if (weatherPlace != null) {
      add(Option(WEATHER, "Weather here (desktop)"))
      add(Option(SUN, "Sunrise / sunset (desktop)"))
    }
    if (hostBattery) add(Option(BATTERY, "Battery (desktop)"))
    // A launch's choice that is none of these: another APK's source.
    launchChoices[slot.id]?.takeIf { c -> none { it.value == c } }?.let { add(Option(it, it)) }
  }

  /** [slot]'s choice as the menu has it: a launch's or the menu's, else [DEFAULT]. */
  fun choice(slot: Int): String = launchChoices[slot] ?: saved[slot] ?: DEFAULT

  /** Chooses [value] for [slot] (the menu, or the `desktop` command), keeps it, and applies it. */
  fun choose(slot: Int, value: String) {
    synchronized(saved) {
      if (value == DEFAULT) saved.remove(slot) else saved[slot] = value
      writeSaved()
    }
    executor.execute(::apply)
  }

  /** The slots, what each shows, and the desktop data's state, for the `desktop` command. */
  fun describe(): JsonObject = buildJsonObject {
    val effective = effective()
    put(
      "slots",
      JsonArray(
        slots.map { slot ->
          buildJsonObject {
            put("id", slot.id)
            put("where", slot.where)
            put("choice", choice(slot.id))
            put("shows", effective[slot.id] ?: NONE)
          }
        },
      ),
    )
    put("weatherPlace", weatherPlace)
    report?.let {
      put("weather", "${it.temperature.roundToInt()}${it.unit} ${it.condition} at ${it.place.name}")
    }
    weatherProblem?.let { put("weatherProblem", it) }
    lastBattery?.let { put("battery", "${it.level}%" + if (it.charging) " charging" else "") }
  }

  // ---- choosing --------------------------------------------------------------------------------

  /**
   * What each slot shows: its choice, or else its default. The defaults are the face's own sources
   * in its slots' order, then the desktop's weather, battery and sun, given out by position
   * whatever the other slots chose: a slot left to its default does not change because another's
   * choice did.
   */
  fun effective(): Map<Int, String> {
    val available =
      listOfNotNull(
        WEATHER.takeIf { weatherPlace != null },
        BATTERY.takeIf { hostBattery },
        SUN.takeIf { weatherPlace != null },
      )
    // A WFF face's own defaults, by position: the desktop's stand-in where it has one, the face's
    // own provider otherwise; slots with no default take the desktop's data left over.
    val wff = face.slotDefaults
    val standIns = wff.filter { it != null && it in available }.toSet()
    val defaults =
      face.complicationSources.map { "${face.packageName}/$it" } + (available - standIns)
    var next = 0
    return slots.associate { slot ->
      val c = choice(slot.id)
      val own = wffDefault(slot.id)
      val default =
        if (own != null) own.takeIf { it in available } ?: NONE
        else defaults.getOrNull(next++) ?: NONE
      slot.id to if (c == DEFAULT) default else c
    }
  }

  /**
   * A WFF slot's own default ([DeskClock.Face.slotDefaults]): by its XML `slotId` where the host
   * reports the same ids, else by its position among all the face's slots (disabled ones too): a
   * runtime may number them its own way (Google's adds 10).
   */
  private fun wffDefault(slotId: Int): String? {
    val wff = face.slotDefaults
    if (wff.isEmpty()) return null
    val ids = face.slotIds
    val byId = ids.isNotEmpty() && allSlotIds.isNotEmpty() && allSlotIds.all { it in ids }
    val index = if (byId) ids.indexOf(slotId) else allSlotIds.indexOf(slotId)
    return wff.getOrNull(index)
  }

  private fun apply() {
    val effective = effective()
    for (slot in slots) {
      val want = effective[slot.id] ?: NONE
      if (applied[slot.id] == want && want !in HOST) continue
      if (applied[slot.id] != want && applied[slot.id] != null) unbind(slot)
      // A slot chosen empty is cleared the first time too: the face may fill it itself (a WFF
      // face's default provider, a flavor). One left to an empty default is left to the face.
      if (want == NONE && applied[slot.id] == null && choice(slot.id) == NONE) unbind(slot)
      val ok =
        when (want) {
          NONE -> true
          in HOST -> showHost(slot, want)
          else -> bind(slot, want)
        }
      applied[slot.id] = if (ok) want else NONE
    }
  }

  private fun unbind(slot: Slot) {
    call(
      buildJsonObject {
        put("cmd", "watchface")
        put("op", "uncomplication")
        put("slot", slot.id)
      },
    )
  }

  /** A data source in [slot], as `<type>` or else the first of the slot's types it takes. */
  private fun bind(slot: Slot, spec: String): Boolean {
    val component = spec.substringBefore('@')
    val type = spec.substringAfter('@', "").ifEmpty { null }
    val types =
      type?.let { listOf(it.toIntOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(it)) }
        ?: slot.types.takeIf { it.isNotEmpty() }?.map(::JsonPrimitive)
        ?: listOf(null)
    val ok = types.any { t ->
      call(
        buildJsonObject {
          put("cmd", "watchface")
          put("op", "complication")
          put("slot", slot.id)
          put("component", component)
          t?.let { put("type", it) }
        },
      ) != null
    }
    if (!ok) log("android-simulator: no complication $component in slot ${slot.id}")
    return ok
  }

  // ---- the desktop's data ----------------------------------------------------------------------

  private fun showHost(slot: Slot, kind: String): Boolean {
    val data = hostComplication(kind) ?: return false
    val type = pickType(slot.types, data["value"] != null) ?: return false
    return call(
      JsonObject(
        data +
          mapOf(
            "cmd" to JsonPrimitive("watchface"),
            "op" to JsonPrimitive("complication"),
            "slot" to JsonPrimitive(slot.id),
            "type" to JsonPrimitive(type),
          ),
      ),
    ) != null
  }

  /** The complication [kind] shows now: text, title, and a value in a range where it has one. */
  fun hostComplication(kind: String): JsonObject? =
    when (kind) {
      // Before the first forecast, nothing: the slot stays as the face has it until one comes.
      WEATHER ->
        report?.let { r ->
          buildJsonObject {
            put("text", "${r.temperature.roundToInt()}°")
            put("title", OpenMeteo.label(r.condition))
            put("value", r.temperature)
            put("min", minOf(r.low, r.temperature))
            put("max", maxOf(r.high, r.temperature))
          }
        }
      BATTERY ->
        lastBattery?.let { b ->
          buildJsonObject {
            put("text", "${b.level}%")
            put("title", if (b.charging) "Charging" else "Battery")
            put("value", b.level)
            put("min", 0)
            put("max", 100)
          }
        }
      SUN -> {
        val r = report
        val next = r?.let { nextSunEvent(it, LocalDateTime.now(it.zone ?: zone())) }
        next?.let { (title, time) ->
          buildJsonObject {
            put("text", clock(time))
            put("title", title)
          }
        }
      }
      else -> null
    }

  /** The next of [report]'s sunrise and sunset after [now]; tomorrow's sunrise as today's. */
  fun nextSunEvent(report: OpenMeteo.Report, now: LocalDateTime): Pair<String, LocalDateTime>? {
    val rise = report.sunrise ?: return null
    val set = report.sunset ?: return null
    return when {
      now.isBefore(rise) -> "Sunrise" to rise
      now.isBefore(set) -> "Sunset" to set
      else -> "Sunrise" to rise.plusDays(1)
    }
  }

  private fun clock(time: LocalDateTime): String =
    time.format(DateTimeFormatter.ofPattern(if (is24Hour) "HH:mm" else "h:mm"))

  private fun tick() {
    val b = if (hostBattery) battery() else null
    if (b != null && b != lastBattery) {
      lastBattery = b
      sendBattery(b)
    }
    val since = System.nanoTime() - lastWeatherNanos
    if (weatherPlace != null && since >= nextWeatherNanos) refreshWeather()
    // Each minute: the battery's level, and the sun's next event, may have moved.
    refreshHostSlots()
  }

  @Volatile private var lastWeatherNanos = 0L
  @Volatile private var nextWeatherNanos = 0L
  private var place: OpenMeteo.Place? = null

  private fun refreshWeather() {
    lastWeatherNanos = System.nanoTime()
    try {
      val p = place ?: weather.place(weatherPlace!!).also { place = it }
      val r = weather.forecast(p, fahrenheit)
      report = r
      weatherProblem = null
      nextWeatherNanos = OpenMeteo.REFRESH.toNanos()
      call(OpenMeteo.command(r))
      refreshHostSlots()
    } catch (e: Exception) {
      val reason = e.message ?: e.javaClass.simpleName
      if (reason != weatherProblem) log("android-simulator: no weather for $weatherPlace: $reason")
      weatherProblem = reason
      nextWeatherNanos = RETRY.toNanos()
    }
  }

  /**
   * The slots showing the desktop's data, sent again with what it is now. A slot that could not
   * show it yet (a slot taking only a ranged value, before the first forecast gave the weather one)
   * is tried again, so it fills when the data comes.
   */
  private fun refreshHostSlots() {
    val effective = effective()
    for (slot in slots) {
      val kind = effective[slot.id] ?: continue
      if (kind !in HOST) continue
      if (applied[slot.id] == kind || applied[slot.id] == NONE) {
        if (showHost(slot, kind)) applied[slot.id] = kind
      }
    }
  }

  private fun sendClock() {
    call(
      buildJsonObject {
        put("cmd", "clock")
        put("timeZone", zone().id)
        put("is24Hour", is24Hour)
      },
    )
  }

  private fun sendBattery(b: HostData.Battery) {
    call(
      buildJsonObject {
        put("cmd", "battery")
        put("level", b.level)
        put("plugged", if (b.charging) "ac" else "none")
      },
    )
  }

  // ---- the face's slots ------------------------------------------------------------------------

  private fun readSlots(width: Int): List<Slot> {
    val status =
      call(
        buildJsonObject {
          put("cmd", "watchface")
          put("op", "status")
        },
      ) ?: return emptyList()
    val all = (status["slots"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    allSlotIds = all.mapNotNull { it["id"]?.jsonPrimitive?.intOrNull }
    return all
      .filter { it["enabled"]?.jsonPrimitive?.booleanOrNull != false }
      .mapNotNull { slot ->
        val id = slot["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
        val types =
          (slot["supportedTypes"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.intOrNull }
        val bounds = slot["bounds"] as? JsonObject
        val x = bounds?.get("centerX")?.jsonPrimitive?.intOrNull
        val y = bounds?.get("centerY")?.jsonPrimitive?.intOrNull
        Slot(id, types, if (x == null || y == null) "" else where(x, y, width))
      }
  }

  private fun call(command: JsonObject): JsonObject? = runCatching {
    send(command).get(COMMAND_TIMEOUT_S, TimeUnit.SECONDS)
  }
    .getOrNull()

  // ---- the menu's choices, kept --------------------------------------------------------------

  private fun readSaved(): Map<Int, String> =
    stateFile
      ?.takeIf { it.isFile }
      ?.let { f ->
        runCatching {
          (Json.parseToJsonElement(f.readText()) as JsonObject)["slots"]
            .let { it as? JsonObject }
            .orEmpty()
            .mapNotNull { (k, v) -> k.toIntOrNull()?.let { it to v.jsonPrimitive.content } }
            .toMap()
        }
          .getOrNull()
      }
      .orEmpty()

  private fun writeSaved() {
    val file = stateFile ?: return
    runCatching {
      file.parentFile?.mkdirs()
      file.writeText(
        buildJsonObject {
          put(
            "slots",
            JsonObject(saved.entries.associate { (k, v) -> "$k" to JsonPrimitive(v) }),
          )
        }
          .toString(),
      )
    }
  }

  companion object {
    const val DEFAULT = "default"
    const val NONE = "none"
    const val WEATHER = "weather"
    const val BATTERY = "battery"
    const val SUN = "sun"
    val HOST = setOf(WEATHER, BATTERY, SUN)
    private const val TICK_S = 60L
    private const val COMMAND_TIMEOUT_S = 30L
    private val RETRY = java.time.Duration.ofMinutes(15)

    // The wire types (androidx.wear.watchface.complications.data.ComplicationType's).
    private const val SHORT_TEXT = 3
    private const val LONG_TEXT = 4
    private const val RANGED_VALUE = 5

    /**
     * The type to show the desktop's data as in a slot taking [types]: a ranged value where the
     * data has one and the slot takes it, else short text, else long text; null when the slot takes
     * none of those (images only).
     */
    fun pickType(types: List<Int>, hasValue: Boolean): Int? =
      when {
        types.isEmpty() -> SHORT_TEXT
        hasValue && RANGED_VALUE in types -> RANGED_VALUE
        SHORT_TEXT in types -> SHORT_TEXT
        LONG_TEXT in types -> LONG_TEXT
        hasValue && RANGED_VALUE in types -> RANGED_VALUE
        else -> null
      }

    /** Where ([x], [y]) is on a face [width] across: top, bottom, left, right or centre. */
    fun where(x: Int, y: Int, width: Int): String {
      if (width <= 0) return ""
      val dx = x - width / 2.0
      val dy = y - width / 2.0
      if (kotlin.math.hypot(dx, dy) < width * 0.12) return "centre"
      return if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
        if (dx < 0) "left" else "right"
      } else if (dy < 0) "top" else "bottom"
    }

    /** `--complication <slot>=<choice>` as a slot and its choice; null when it is not one. */
    fun parseChoice(spec: String): Pair<Int, String>? {
      val slot = spec.substringBefore('=').trim().toIntOrNull() ?: return null
      val choice = spec.substringAfter('=', "").trim()
      if (choice.isEmpty()) return null
      if (choice !in HOST && choice != NONE && '/' !in choice) return null
      return slot to choice
    }
  }
}

private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())

private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())

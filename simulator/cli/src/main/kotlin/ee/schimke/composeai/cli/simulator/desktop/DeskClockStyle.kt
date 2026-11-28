package ee.schimke.composeai.cli.simulator.desktop

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * The desk clock's face style: what the face lets its wearer choose, as a watch's face editor shows
 * it. An androidx face's user style settings (lists, colours, on/off) and a Watch Face Format
 * face's configurations and flavors come from `watchface op:status` (`configurations`, `flavors`)
 * and are set with `watchface op:config`.
 *
 * Choices come from `--style <setting>=<option>` and `--flavor <id>` (this launch), else from the
 * right-click menu (kept in the face's profile, [stateFile]), else the face's defaults. They are
 * applied when the face is set, before its complications are.
 */
internal class DeskClockStyle(
  private val send: (JsonObject) -> CompletableFuture<JsonObject>,
  private val log: (String) -> Unit,
  private val launchValues: Map<String, String> = emptyMap(),
  private val launchFlavor: String? = null,
  private val stateFile: File? = null,
) {

  /** One setting: [kind] `LIST`, `COLOR` or `BOOLEAN`, its options and the one chosen. */
  data class Setting(
    val id: String,
    val name: String,
    val kind: String,
    val options: List<Option>,
    val value: String,
  )

  /** One option: [colors] (`#AARRGGBB`) for a colour's swatch. */
  data class Option(val id: String, val name: String, val colors: List<String> = emptyList())

  data class Flavor(val id: String, val name: String)

  @Volatile private var settings: List<Setting> = emptyList()
  @Volatile private var flavors: List<Flavor> = emptyList()
  @Volatile private var flavor: String? = null
  private val saved: Saved = readSaved()
  private val executor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "desk-clock-style").apply { isDaemon = true }
  }

  /** The face is set: put back the chosen style, then read what it offers. Blocks until done. */
  fun start() {
    executor
      .submit {
        val flavorChoice = launchFlavor ?: saved.flavor
        // A launch's flavor sets the settings, as choosing one does: the menu's earlier
        // settings no longer apply, the launch's own `--style` still do.
        val values = if (launchFlavor != null) launchValues else saved.values + launchValues
        if (flavorChoice != null || values.isNotEmpty()) {
          config(
            buildJsonObject {
              flavorChoice?.let { put("flavor", it) }
              if (values.isNotEmpty()) {
                put("values", JsonObject(values.mapValues { JsonPrimitive(it.value) }))
              }
            },
          )
        }
        refresh()
      }
      .get(START_TIMEOUT_S, TimeUnit.SECONDS)
  }

  fun close() {
    executor.shutdownNow()
  }

  fun settings(): List<Setting> = settings

  fun flavors(): List<Flavor> = flavors

  fun flavor(): String? = flavor

  /** Chooses [option] for [setting], keeps it and applies it. */
  fun choose(setting: String, option: String) {
    synchronized(saved) {
      saved.values[setting] = option
      writeSaved()
    }
    executor.execute {
      config(
        buildJsonObject {
          put("configId", setting)
          put("value", option)
        },
      )
      refresh()
    }
  }

  /** Chooses a Watch Face Format flavor (a preset of settings and complications). */
  fun chooseFlavor(id: String) {
    synchronized(saved) {
      saved.flavor = id
      // A flavor sets the settings: the ones chosen before it no longer apply.
      saved.values.clear()
      writeSaved()
    }
    executor.execute {
      config(buildJsonObject { put("flavor", id) })
      refresh()
    }
  }

  /** Back to the face's own defaults, forgetting the choices. */
  fun reset() {
    synchronized(saved) {
      saved.values.clear()
      saved.flavor = null
      writeSaved()
    }
    executor.execute {
      config(buildJsonObject { put("reset", true) })
      refresh()
    }
  }

  fun describe(): JsonObject = buildJsonObject {
    put(
      "settings",
      JsonArray(
        settings.map {
          buildJsonObject {
            put("id", it.id)
            put("name", it.name)
            put("kind", it.kind)
            put("value", it.value)
            put("options", JsonArray(it.options.map { o -> JsonPrimitive(o.id) }))
          }
        },
      ),
    )
    flavor?.let { put("flavor", it) }
    if (flavors.isNotEmpty()) put("flavors", JsonArray(flavors.map { JsonPrimitive(it.id) }))
  }

  private fun config(fields: JsonObject) {
    runCatching {
      send(
          JsonObject(
            fields + mapOf("cmd" to JsonPrimitive("watchface"), "op" to JsonPrimitive("config")),
          ),
        )
        .get(COMMAND_TIMEOUT_S, TimeUnit.SECONDS)
    }
      .onFailure { log("android-simulator: the face's style $fields: ${it.message}") }
  }

  private fun refresh() {
    val status =
      runCatching {
        send(
            buildJsonObject {
              put("cmd", "watchface")
              put("op", "status")
            },
          )
          .get(COMMAND_TIMEOUT_S, TimeUnit.SECONDS)
      }
        .getOrNull() ?: return
    settings = parseSettings(status)
    flavors = parseFlavors(status)
    flavor = (status["flavor"] as? JsonPrimitive)?.contentOrNull
  }

  // ---- kept ------------------------------------------------------------------------------------

  private class Saved(var flavor: String?, val values: MutableMap<String, String>)

  private fun readSaved(): Saved {
    val json =
      stateFile
        ?.takeIf { it.isFile }
        ?.let { runCatching { Json.parseToJsonElement(it.readText()) as JsonObject }.getOrNull() }
    val values =
      (json?.get("values") as? JsonObject)
        ?.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull.orEmpty() }
        ?.filterValues { it.isNotEmpty() }
        .orEmpty()
    return Saved((json?.get("flavor") as? JsonPrimitive)?.contentOrNull, values.toMutableMap())
  }

  private fun writeSaved() {
    val file = stateFile ?: return
    runCatching {
      file.parentFile?.mkdirs()
      file.writeText(
        buildJsonObject {
          saved.flavor?.let { put("flavor", it) }
          put("values", JsonObject(saved.values.mapValues { JsonPrimitive(it.value) }))
        }
          .toString(),
      )
    }
  }

  companion object {
    private const val COMMAND_TIMEOUT_S = 30L
    private const val START_TIMEOUT_S = 60L

    /** `watchface op:status`'s `configurations` as settings. */
    fun parseSettings(status: JsonObject): List<Setting> =
      (status["configurations"] as? JsonArray).orEmpty().mapNotNull { element ->
        val s = element as? JsonObject ?: return@mapNotNull null
        val id = s.str("id") ?: return@mapNotNull null
        val kind = s.str("kind")?.uppercase() ?: "LIST"
        val options =
          (s["options"] as? JsonArray).orEmpty().mapNotNull { o ->
            val opt = o as? JsonObject ?: return@mapNotNull null
            val oid = opt.str("id") ?: return@mapNotNull null
            Option(
              oid,
              opt.str("displayName")?.takeIf { it.isNotBlank() } ?: oid,
              (opt["colors"] as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
              },
            )
          }
        Setting(
          id,
          s.str("displayName")?.takeIf { it.isNotBlank() } ?: id,
          kind,
          options,
          s.str("value") ?: s.str("defaultValue").orEmpty(),
        )
      }

    /** `watchface op:status`'s `flavors`: a Watch Face Format face's presets. */
    fun parseFlavors(status: JsonObject): List<Flavor> =
      (status["flavors"] as? JsonArray).orEmpty().mapNotNull { element ->
        val f = element as? JsonObject ?: return@mapNotNull null
        val id = f.str("id") ?: return@mapNotNull null
        Flavor(id, f.str("displayName")?.takeIf { it.isNotBlank() } ?: id)
      }

    /** Whether a `BOOLEAN` setting's [value] is on. */
    fun isOn(value: String): Boolean = value.equals("true", ignoreCase = true) || value == "1"

    /** `--style <setting>=<option>` as a pair; null when it is not one. */
    fun parseStyle(spec: String): Pair<String, String>? {
      val id = spec.substringBefore('=', "").trim()
      val value = spec.substringAfter('=', "").trim()
      return if (id.isEmpty() || value.isEmpty()) null else id to value
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
  }
}

private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())

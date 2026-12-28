package ee.schimke.composeai.cli.simulator.aglose

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * A phone's home screen under the app: its icons, the app drawer and the app's shortcuts. apksim
 * has one on a phone started with `--launcher`, and says so when it was not. Its widgets are
 * [AgloseSurfaces]' and it takes no place of its own for an icon, so none is given here.
 */
internal class AglosePhone(private val app: () -> AgloseApp) {

  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "drawer" -> drawer(request.string("action") ?: "open")
      "shortcuts" -> shortcuts(request)
      "shortcut" -> {
        val id = request.string("shortcutId")
        requireNotNull(id) { "shortcut: `shortcutId` is required" }
        act("launcher shortcut $id")
        buildJsonObject {
          put("shortcut", described(info()).first { it.string("shortcutId") == id })
        }
      }
      else -> error("unreachable: $cmd")
    }

  /** What is on the home screen, as the simulator's `home` answers it. */
  fun shown(): JsonObject {
    val info = info()
    val icons =
      info.list("apps").map {
        buildJsonObject {
          put("kind", "app")
          put("label", it["label"] ?: JsonNull)
          put("activity", it.string("component")?.let(::className))
        }
      }
    val pinned =
      info
        .list("shortcuts")
        .filter { it.boolean("pinned") == true }
        .map {
          buildJsonObject {
            put("kind", "shortcut")
            put("label", it["label"] ?: JsonNull)
            put("activity", it.string("activity")?.let(::className))
            put("shortcutId", it["id"] ?: JsonNull)
          }
        }
    val widgets =
      Json.parseToJsonElement(act("widget info")).jsonObject.list("widgets").map {
        JsonObject(mapOf("kind" to Json.parseToJsonElement("\"widget\"")) + it)
      }
    return buildJsonObject { put("items", JsonArray(icons + pinned + widgets)) }
  }

  private fun drawer(action: String): JsonObject {
    require(action == "open" || action == "close") {
      "drawer: `action` is open or close, not $action"
    }
    if (action == "open") act("launcher apps")
    // Only a drawer is closed: an app in front stays there.
    else if (act("launcher status") == "apps") act("launcher home")
    return buildJsonObject { put("surface", surface(act("launcher status"))) }
  }

  private fun shortcuts(request: JsonObject): JsonObject {
    val named = request.string("activity")?.let(::className)
    fun of(info: JsonObject) =
      described(info).filter {
        named == null || it["activity"]?.jsonPrimitive?.contentOrNull?.endsWith(named) == true
      }
    when (val action = request.string("action") ?: "list") {
      "list" -> {}
      "open" -> {
        act("launcher home")
        val apps = info().list("apps")
        val icon =
          requireNotNull(
            apps.firstOrNull {
              named == null || className(it.string("component").orEmpty()).endsWith(named)
            },
          ) {
            "shortcuts: the app has no launcher activity $named"
          }
        val (left, top, right, bottom) =
          requireNotNull(icon["bounds"]) { "shortcuts: the icon is not on the home screen" }
            .jsonArray
            .map { it.jsonPrimitive.content.toInt() }
        val at = "${(left + right) / 2} ${(top + bottom) / 2}"
        act("swipe $at $at $LONG_PRESS_MS")
      }
      else -> throw IllegalArgumentException("shortcuts: `action` is list or open, not $action")
    }
    return buildJsonObject { put("shortcuts", JsonArray(of(info()))) }
  }

  private fun described(info: JsonObject): List<JsonObject> =
    info.list("shortcuts").map {
      buildJsonObject {
        put("shortcutId", it["id"] ?: JsonNull)
        put("shortLabel", it["label"] ?: JsonNull)
        put("longLabel", it["longLabel"] ?: JsonNull)
        put("enabled", it["enabled"] ?: JsonNull)
        put("pinned", it["pinned"] ?: JsonNull)
        put("activity", it.string("activity")?.let(::className))
      }
    }

  private fun info(): JsonObject = Json.parseToJsonElement(act("launcher info")).jsonObject

  private fun JsonObject.list(key: String): List<JsonObject> =
    this[key]?.jsonArray.orEmpty().map { it.jsonObject }

  private fun act(line: String): String = app().command(line)

  companion object {
    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "drawer" to setOf("action"),
        "shortcuts" to setOf("action", "activity"),
        "shortcut" to setOf("shortcutId"),
      )

    private const val LONG_PRESS_MS = 900

    private val SURFACES = mapOf("app" to "app", "home" to "home", "apps" to "drawer")

    /** apksim's name of what is in front as the simulator has it; null for the lock screen. */
    fun surface(status: String): String? = SURFACES[status]

    /** "app/.Main" as the class it names; a class as it is. */
    fun className(component: String): String {
      val (name, cls) = component.split('/', limit = 2).takeIf { it.size == 2 } ?: return component
      return if (cls.startsWith(".")) name + cls else cls
    }
  }
}

package ee.schimke.composeai.cli.simulator.aglose

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The watch's own screens around the app: its list of apps, its tiles and what goes on on the watch
 * face. apksim has them on a watch started with `--launcher`, and says so when it was not. A
 * [phone]'s are [AglosePhone].
 */
internal class AgloseWatch(
  private val phone: AglosePhone? = null,
  private val app: () -> AgloseApp,
) {

  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "launcher" -> launcher(request)
      "ongoing" -> ongoing(request)
      "tiles" -> tiles(request)
      else -> error("unreachable: $cmd")
    }

  /** Which of the device's own screens is in front, by the simulator's names; null without them. */
  fun surface(): String? =
    try {
      act("launcher status").let { if (phone != null) AglosePhone.surface(it) else SURFACES[it] }
    } catch (_: AgloseCommandFailed) {
      null
    }

  /**
   * What `home` answers once the app is behind: the screen in front, and on a phone what is on it.
   */
  fun home(): JsonObject = buildJsonObject {
    val surface = surface() ?: return@buildJsonObject
    put("surface", surface)
    phone?.shown()?.forEach { (key, value) -> put(key, value) }
  }

  /** One of the watch's own screens in front of the app, by apksim's name for it. */
  fun show(screen: String): JsonObject {
    act("launcher $screen")
    return buildJsonObject { put("surface", surface()) }
  }

  private fun launcher(request: JsonObject): JsonObject {
    val index = request.int("index")
    val named = request.string("component") ?: request.string("label")
    if (index == null && named == null) {
      val shown = show("apps")
      return buildJsonObject {
        shown.forEach { (key, value) -> put(key, value) }
        put(
          "apps",
          JsonArray(
            apps().map {
              buildJsonObject {
                put("label", it.label)
                put("component", it.component)
              }
            },
          ),
        )
        put("ongoing", ongoing())
      }
    }
    val apps = apps()
    val at =
      index
        ?: apps.indexOfFirst {
          it.component.endsWith(named!!) || it.label.equals(named, ignoreCase = true)
        }
    require(at in apps.indices) {
      if (index != null) "the launcher has ${apps.size} apps, no $index"
      else "no launcher entry $named"
    }
    // apksim counts from 1.
    act("launcher open ${at + 1}")
    return buildJsonObject { put("component", apps[at].component) }
  }

  private fun ongoing(request: JsonObject): JsonObject {
    when (val op = request.string("op") ?: "list") {
      "list" -> {}
      "tap" -> act("notifications ongoing ${(request.int("index") ?: 0) + 1}")
      else -> throw IllegalArgumentException("ongoing: `op` is list or tap, not $op")
    }
    return buildJsonObject { put("ongoing", ongoing()) }
  }

  /** "1: Morning run — Lap 1 05:12 ; 2: Kettle — 01:30", or "none". */
  private fun ongoing() =
    JsonArray(
      ONGOING.findAll(act("notifications ongoing"))
        .map {
          val (title, status) = it.destructured
          buildJsonObject {
            put("title", title)
            put("status", status)
          }
        }
        .toList(),
    )

  private fun tiles(request: JsonObject): JsonObject {
    val op = request.string("op") ?: "list"
    when (op) {
      "list" -> {}
      // Every tile of the app is beside its watch face already.
      "add",
      "show" -> act("tile show ${tile(request) ?: tile(0)}")
      "refresh",
      "remove" -> {
        val asked = tile(request)
        // apksim does these to the tile it shows.
        if (asked != null && asked != shown()?.first) act("tile show $asked")
        act("tile $op")
      }
      else ->
        throw IllegalArgumentException(
          "tiles: the aglose backend's `op` is list, add, show, refresh or remove, not $op",
        )
    }
    val shown = shown()
    return buildJsonObject {
      put(
        "available",
        JsonArray(
          available().map {
            buildJsonObject {
              put("component", it.component)
              put("label", it.label)
            }
          },
        ),
      )
      put("page", shown?.first)
      // "loading", then "shown requests=1 renders=1", or "error: ..."
      shown?.let { (_, status) -> put("status", status) }
      surface()?.let { put("surface", it) }
    }
  }

  private fun tile(request: JsonObject): String? =
    request.string("component")?.let { named ->
      val cls = if ('/' in named) className(named) else named
      available().firstOrNull { it.component.endsWith(cls) }?.component
        ?: throw IllegalArgumentException("tiles: the app has no tile $named")
    } ?: request.int("index")?.let(::tile)

  private fun tile(index: Int): String {
    val all = available()
    return requireNotNull(all.getOrNull(index)) { "tiles: the app has ${all.size}, no $index" }
      .component
  }

  /** The tile in front and what apksim says of it: "app/.Tile shown requests=1 renders=1". */
  private fun shown(): Pair<String, String>? =
    SHOWN.matchEntire(act("tile"))?.destructured?.let { (component, status) ->
      className(component) to status
    }

  private fun available() = named(act("tile list"))

  private fun apps() = named(act("launcher list"))

  private class Entry(val component: String, val label: String)

  /** `app/.One "First"`, any number of them in a line. */
  private fun named(answer: String): List<Entry> =
    NAMED.findAll(answer).map { Entry(className(it.groupValues[1]), it.groupValues[2]) }.toList()

  private fun className(component: String) = AglosePhone.className(component)

  private fun act(line: String): String = app().command(line)

  companion object {
    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "launcher" to setOf("index", "component", "label"),
        "ongoing" to setOf("op", "index"),
        "tiles" to setOf("op", "component", "index"),
      )

    private val SURFACES =
      mapOf(
        "app" to "app",
        "face" to "watchface",
        "apps" to "launcher",
        "notifications" to "notifications",
        "tiles" to "tiles",
        "faces" to "watchfaces",
      )
    private val NAMED = Regex("""([\w.]+/[\w.$]+) "(.*?)"(?=;| ;|$)""")
    private val ONGOING = Regex("""\d+: (.*?) — (.*?)(?: ; (?=\d+: )|$)""")
    private val SHOWN = Regex("""([\w.]+/[\w.$]+) (.+)""")
  }
}

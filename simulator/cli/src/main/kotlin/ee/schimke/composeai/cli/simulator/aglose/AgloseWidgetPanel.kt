package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.simulator.WidgetControlsSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The panel of the app's widgets: what it offers is the app's own, and what is on the home screen.
 */
internal class AgloseWidgetPanel(private val run: (JsonObject) -> JsonObject) {
  /** What a person chose, by the provider's class and the widget's id. */
  private var provider: String? = null
  private var placed: Int? = null

  /** Why the last change was refused, until one is not. */
  private var refused: String? = null

  fun started() {
    placed = null
    refused = null
  }

  /** Null for an app without widgets. */
  fun panel(): AglosePanel? {
    val info = run(command("widgets"))
    val all = info.objects("providers").filter { "hideFromPicker" !in it.strings("features") }
    if (all.isEmpty()) return null
    val widgets = info.objects("widgets").filter { it.string("state") != "configuring" }
    val configuring = info.objects("widgets").size - widgets.size
    val labels = WidgetControlsSpec.distinct(all.map { it.string("label") })
    val names = WidgetControlsSpec.distinct(widgets.map { it.string("label") })
    val chosen = all.firstOrNull { it.string("provider") == provider } ?: all.first()
    val edited = widgets.firstOrNull { it.int("widgetId") == placed } ?: widgets.lastOrNull()
    val spec = WidgetControlsSpec.spec(labels, names, edited?.let { selected(it, info) })
    // The picker is the simulator's own home screen's.
    val offered =
      spec.controls.map { it.key() } - WidgetControlsSpec.PICKER - WidgetControlsSpec.HOME
    val span = chosen.cells("span")
    val values =
      mapOf(
        WidgetControlsSpec.SUMMARY to
          (refused ?: WidgetControlsSpec.summary(widgets.size, configuring)),
        WidgetControlsSpec.PROVIDER to labels[all.indexOf(chosen)],
        WidgetControlsSpec.ABOUT to
          WidgetControlsSpec.about(
            span.first,
            span.second,
            "configure" in chosen && "configurationOptional" !in chosen.strings("features"),
            chosen.string("description"),
          ),
      ) +
        if (edited == null) emptyMap()
        else
          mapOf(
            WidgetControlsSpec.PLACED to names[widgets.indexOf(edited)],
            WidgetControlsSpec.WIDTH to edited.int("spanX"),
            WidgetControlsSpec.HEIGHT to edited.int("spanY"),
          )
    return AglosePanel(
      AglosePanel.only(spec, *offered.toTypedArray()),
      active = widgets.isNotEmpty(),
      values,
    ) { changes ->
      changes.string(WidgetControlsSpec.PROVIDER)?.let {
        provider = all[labels.indexOf(it)].string("provider")
      }
      changes.string(WidgetControlsSpec.PLACED)?.let {
        placed = widgets[names.indexOf(it)].int("widgetId")
      }
      val widget = widgets.firstOrNull { it.int("widgetId") == placed } ?: edited
      refused =
        try {
          change(changes, provider ?: chosen.required("provider"), widget)
          null
        } catch (e: AgloseCommandFailed) {
          // Said in the panel: a home screen that is full is no error of the app's.
          AglosePanel.clip(e.message.orEmpty().removePrefix("error: "))
        }
    }
  }

  private fun change(changes: JsonObject, provider: String, widget: JsonObject?) {
    fun act(action: String, more: Map<String, Int?> = emptyMap()) {
      val id = widget?.int("widgetId") ?: return
      run(command("widget", mapOf("action" to action), more + ("widgetId" to id)))
    }
    val width = changes.int(WidgetControlsSpec.WIDTH)
    val height = changes.int(WidgetControlsSpec.HEIGHT)
    if (width != null || height != null) {
      act(
        "resize",
        mapOf(
          "spanX" to (width ?: widget?.int("spanX")),
          "spanY" to (height ?: widget?.int("spanY")),
        ),
      )
    }
    if (WidgetControlsSpec.ADD in changes) {
      val before = widgetIds(run(command("widgets")))
      val after =
        widgetIds(run(command("widget", mapOf("action" to "add", "provider" to provider))))
      placed = (after - before).firstOrNull() ?: placed
    }
    if (WidgetControlsSpec.CONFIGURE in changes) act("reconfigure")
    if (WidgetControlsSpec.UPDATE in changes) act("update")
    if (WidgetControlsSpec.REMOVE in changes) act("remove")
  }

  private fun widgetIds(info: JsonObject) =
    info.objects("widgets").mapNotNull { it.int("widgetId") }.toSet()

  private fun selected(widget: JsonObject, info: JsonObject): WidgetControlsSpec.Selected {
    val provider =
      info.objects("providers").first { it.string("provider") == widget.string("provider") }
    val (minX, minY) = provider.cells("minSpan")
    val (maxX, maxY) = provider.cells("maxSpan")
    return WidgetControlsSpec.Selected(
      minX,
      maxOf(minX, maxX),
      minY,
      maxOf(minY, maxY),
      "configure" in provider && "reconfigurable" in provider.strings("features"),
    )
  }

  private fun command(
    name: String,
    words: Map<String, String> = emptyMap(),
    numbers: Map<String, Int?> = emptyMap(),
  ) = buildJsonObject {
    put("cmd", name)
    words.forEach { (key, value) -> put(key, value) }
    numbers.forEach { (key, value) -> put(key, JsonPrimitive(value)) }
  }

  private fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.map { it.jsonObject }.orEmpty()

  /** A size, [across, down]. */
  private fun JsonObject.cells(key: String): Pair<Int, Int> =
    getValue(key).jsonArray.map { it.jsonPrimitive.int }.let { (x, y) -> x to y }
}

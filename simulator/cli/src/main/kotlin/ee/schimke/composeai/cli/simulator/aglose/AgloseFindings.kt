package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.simulator.FindingScan
import ee.schimke.composeai.simulator.Findings
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONObject

/**
 * The `findings` command and `finding` events, by the simulator's own rules ([Findings] and
 * [FindingScan]): the screen is judged from apksim's accessibility tree, insets and screenshot, a
 * crash and a hang from what apksim says of them. Nothing is asked of the app while no rule is on.
 *
 * apksim does not say a text's size, so large text is held to the contrast of small text. The rules
 * in [UNCHECKED] need what it does not tell at all.
 */
internal class AgloseFindings(
  enable: String? = null,
  ignore: String? = null,
  event: (JsonObject) -> Unit,
  private val app: () -> AgloseApp,
) {
  private val findings =
    Findings(
      { found -> event(JsonObject(mapOf("event" to JsonPrimitive("finding")) + kotlin(found))) },
      enable,
      ignore,
    )

  /** The activity being judged: what a crash happened in, apksim does not say. */
  @Volatile private var activity: String? = null
  @Volatile private var pkg: String? = null

  init {
    findings.context { activity }
  }

  /** The state of the screen last judged, and the one seen last, by apksim's own count. */
  private var judged: String? = null
  private var seen: String? = null
  private var judgedAt = 0L

  fun started(started: AgloseApp) {
    judged = null
    seen = null
    pkg = started.info().packageName
  }

  fun logged(line: AgloseApp.LogLine) {
    val crash = AgloseCrash.of(line) ?: return
    val where = crash.frame(pkg) ?: "thread ${crash.thread}"
    findings.add(
      "crash.uncaught",
      "${crash.exception.substringBefore(':')}@$where",
      "${crash.exception} (in $where)",
      "high",
      JSONObject()
        .put("thread", crash.thread)
        .put("exception", crash.exception)
        .put("stack", JSONArray(crash.stack.take(STACK))),
    )
  }

  /** apksim ended the app for holding its main thread: [why] says how long. */
  fun stalled(why: String) {
    findings.add("anr.main-stall", "main", why, "high", JSONObject().put("reason", why))
  }

  fun handle(request: JsonObject): JsonObject {
    // `scan` is not the rules' own: they judge what they are given.
    val asked = JSONObject(JsonObject(request - setOf("cmd", "id", "device", "scan")).toString())
    val rules = findings.enabledIds()
    val answer = findings.command(asked)
    // A rule turned on since has not judged the screen that is there.
    if (request.boolean("clear") == true || findings.enabledIds() != rules) judged = null
    if (request.boolean("scan") != true || !findings.anySnapshot()) return answered(answer)
    judge()
    val again = JSONObject()
    if (asked.has("since")) again.put("since", asked.get("since"))
    if (asked.optBoolean("rules")) again.put("rules", true)
    return answered(findings.command(again))
  }

  private fun answered(answer: JSONObject): JsonObject {
    val result = kotlin(answer)
    val unchecked = findings.enabledIds().filter { it in UNCHECKED }
    if (unchecked.isEmpty()) return result
    return JsonObject(result + ("unchecked" to JsonArray(unchecked.map(::JsonPrimitive))))
  }

  /** Whether [look] has anything to look for. */
  fun watching(): Boolean = findings.anySnapshot()

  /**
   * Judges the screen if it is another than the last one judged, and has stopped changing or has
   * kept on for a while. Called again and again while [watching].
   */
  fun look() {
    // Which app is in front as well: each counts for itself.
    val now = app().run { command("ui rev") + command("info") }
    val still = now == seen
    seen = now
    if (now == judged) return
    if (!still && System.nanoTime() - judgedAt < MOVING_NANOS) return
    judge()
    judged = now
  }

  private fun judge() {
    judgedAt = System.nanoTime()
    val app = app()
    val info = app.info()
    // Something of apksim's own is in front: its home or lock screen, not the app's.
    if (info.activity == null) return
    val windows = windows(app.command("nodes tree all"))
    if (windows.isEmpty()) return
    val screen = FindingScan.Screen(info.width, info.height, info.density.toFloat())
    screen.round = info.round
    insets(app.command("insets"), screen)
    if (screen.ime > 0 && findings.on("e2e.ime-covers-field")) {
      focused(Json.parseToJsonElement(app.command("ui tree")).jsonObject)?.let { at ->
        windows.forEach { it.markFocused(at) }
      }
    }
    val pixels =
      if (findings.on("a11y.contrast") || (screen.round && findings.on("wear.round-clip"))) {
        ImageIO.read(ByteArrayInputStream(app.screenshot()))
          ?.takeIf { it.width == info.width && it.height == info.height }
          ?.let { image -> FindingScan.Pixels { under(image, it) } }
      } else null
    val hits = FindingScan.scan(windows.map { it.node }, screen, findings::on, pixels)
    activity = info.activity
    try {
      hits.forEach { findings.add(it.id, it.subject, it.summary, it.confidence, it.evidence) }
    } finally {
      activity = null
    }
  }

  /** A [node] with what [FindingScan] keeps to itself. */
  internal class Seen(val node: FindingScan.Node, private val editable: Boolean) {
    val children = mutableListOf<Seen>()

    fun markFocused(at: List<Int>) {
      if (editable && at == listOf(node.left, node.top, node.right, node.bottom)) {
        node.flag("focused")
      }
      children.forEach { it.markFocused(at) }
    }
  }

  companion object {
    val FIELDS =
      mapOf("findings" to setOf("since", "scan", "enable", "ignore", "rules", "clear", "reset"))
    const val ENABLE = "--findings"
    const val IGNORE = "--findings-ignore"

    /** How often a caller is to [look]. */
    const val EVERY_MS = 500L
    private const val MOVING_NANOS = 2_000_000_000L
    private const val STACK = 30

    /** What apksim says when it ends an app for a hang. */
    fun stall(exit: String): String? =
      exit.lineSequence().first().takeIf { "the main thread did not answer" in it }

    val UNCHECKED =
      setOf(
        "app.error",
        "app.fgs-not-started",
        "state.unparcelable",
        "perm.ignored",
        "anr.main-thread-blocking",
        "compose.recomposition-loop",
        "back.predictive-disabled",
        "a11y.unreachable",
        "a11y.focus-trap",
        "a11y.invisible-focus",
      )

    private fun kotlin(from: JSONObject): JsonObject =
      Json.parseToJsonElement(from.toString()).jsonObject

    /** `nodes tree`'s records, as each window's root, the topmost last. */
    internal fun windows(tree: String): List<Seen> {
      val windows = mutableListOf<Seen>()
      val path = mutableListOf<Seen>()
      for (record in tree.split('\u001e')) {
        val fields = record.trimStart('\n').split('\t')
        if (fields.size < TREE_FIELDS) continue
        val depth = fields[0].trim().toInt()
        val flags = fields[3]
        // One that is not seen keeps its label, for the control that it names, and takes no room.
        val (left, top, right, bottom) =
          if ('v' in flags) fields[4].split(',').map(String::toInt) else listOf(0, 0, 0, 0)
        val node =
          FindingScan.Node(fields[1], left, top, right, bottom)
            .id(fields[2].ifEmpty { null })
            .text(fields[5].ifEmpty { null })
            .desc(fields[6].ifEmpty { null })
        FLAGS.forEach { (letter, flag) -> if (letter in flags) node.flag(flag) }
        val seen = Seen(node, editable = 'e' in flags)
        while (path.size > depth) path.removeLast()
        val parent = path.lastOrNull()
        if (parent == null) windows += seen
        else {
          parent.node.add(node)
          parent.children += seen
        }
        path += seen
      }
      return windows
    }

    private const val TREE_FIELDS = 8
    private val FLAGS =
      mapOf(
        'c' to "clickable",
        'e' to "editable",
        'd' to "disabled",
        'K' to "checked",
        't' to "textOverflow",
      )

    /**
     * The first window's, the activity's: `DecorView Insets{left=0, top=48, right=0, bottom=32}
     * ime=Insets{...} cutout=[336,0][486,128] safe=Insets{...}; ...`.
     */
    internal fun insets(answer: String, screen: FindingScan.Screen) {
      val window = answer.substringBefore(';')
      val insets = INSETS.findAll(window).toList()
      insets.firstOrNull()?.let {
        screen.statusBar = it.groupValues[1].toInt()
        screen.navigationBar = it.groupValues[2].toInt()
      }
      insets.getOrNull(1)?.let { screen.ime = it.groupValues[2].toInt() }
      val cutout = window.substringAfter(" cutout=", "").substringBefore(' ')
      RECT.findAll(cutout).forEach { rect ->
        val sides = rect.groupValues.drop(1).map(String::toInt).toIntArray()
        if (sides[2] > sides[0] && sides[3] > sides[1]) screen.cutouts.add(sides)
      }
    }

    private val INSETS = Regex("Insets\\{left=\\d+, top=(\\d+), right=\\d+, bottom=(\\d+)\\}")
    private val RECT = Regex("\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]")

    /** The bounds of what has the focus in `ui tree`: the last there, as Compose's is in a view. */
    internal fun focused(tree: JsonObject): List<Int>? {
      var found: JsonObject? = null
      fun walk(node: JsonObject) {
        val semantics = node["semantics"] as? JsonObject
        if (node.boolean("focused") == true || semantics?.boolean("focused") == true) found = node
        (node["children"] as? JsonArray)?.forEach { walk(it.jsonObject) }
      }
      tree["windows"]?.jsonArray?.forEach { walk(it.jsonObject) }
      return found?.get("bounds")?.jsonArray?.map { (it as JsonPrimitive).int() }
    }

    private fun under(image: BufferedImage, node: FindingScan.Node): IntArray? {
      val left = node.left.coerceAtLeast(0)
      val top = node.top.coerceAtLeast(0)
      val width = node.right.coerceAtMost(image.width) - left
      val height = node.bottom.coerceAtMost(image.height) - top
      if (width <= 0 || height <= 0) return null
      return image.getRGB(left, top, width, height, null, 0, width)
    }
  }
}

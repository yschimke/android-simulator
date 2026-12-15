package ee.schimke.composeai.simulator.testing

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put

/**
 * Explores an app with no test code and writes a sitemap of its screens: `android-simulator crawl`.
 *
 * Breadth-first from the screen the app starts on: each screen is named by a fingerprint of its
 * hierarchy, each thing to tap on it is tapped once and the screen is swiped up once, and what
 * comes next is a screen of its own when its fingerprint is new. To get back to a screen the
 * crawler presses Back, and when that does not lead there it starts the app afresh (`restart` with
 * no data kept) and taps its way down the path again.
 *
 * It speaks only the control channel (`info`, `hierarchy`, `tap`, `swipe`, `back`, `screenshot`,
 * `wait` and `restart`), so it explores whatever backend answers those.
 *
 * ```kotlin
 * Simulator.startCli(listOf(apk)).use { sim -> Crawler(sim, File("build/crawl")).run() }
 * ```
 *
 * @param out where `graph.json`, `index.html` and a PNG a screen (`s0.png`, …) are written
 * @param maxActions the taps and swipes to spend, those that replay a path included
 * @param maxDepth screens further than this many actions from the start are recorded, not explored
 * @param log called with a line for each screen found
 */
public class Crawler(
  private val sim: Simulator,
  private val out: File,
  private val maxActions: Int = 150,
  private val maxDepth: Int = 4,
  private val log: (String) -> Unit = {},
) {
  private class Found(
    val id: String,
    val screen: CrawlScreen,
    val path: List<CrawlTarget>,
    val activity: String?,
  )

  private class Edge(
    val from: String,
    val action: CrawlTarget,
    val to: String,
    val errors: List<String>,
  )

  private val screens = LinkedHashMap<String, Found>()
  private val edges = mutableListOf<Edge>()
  private val counts = sortedMapOf<String, Int>()
  private val times = sortedMapOf<String, MutableList<Long>>()
  private val reads = sortedMapOf<Int, Int>()
  private val trees = mutableMapOf<String, MutableSet<String>>()
  private var width = 0
  private var height = 0
  private var canWait = true

  /** The last settled screen: where a target is now, which is not always where it first was. */
  private var seen: CrawlScreen? = null

  /** Crawls, writes the sitemap and returns `graph.json`'s content. */
  public fun run(): JsonObject {
    val began = System.currentTimeMillis()
    out.mkdirs()
    val info = sim.info()
    width = info.int("width") ?: 1080
    height = info.int("height") ?: 1920
    val root = checkNotNull(observe()) { "the app is not on screen, so there is nothing to crawl" }
    record(root, emptyList())
    val queue = ArrayDeque(listOf(root.fingerprint))
    var current: String? = root.fingerprint
    while (queue.isNotEmpty()) {
      val fingerprint = queue.removeFirst()
      val from = screens.getValue(fingerprint)
      if (from.path.size >= maxDepth) continue
      for (first in from.screen.targets) {
        if (count("actions") >= maxActions) {
          queue.clear()
          break
        }
        if (current != fingerprint) current = comeBack(current, from)
        if (current != fingerprint) {
          // Its path no longer leads to it: taps that changed no screen changed the app's state.
          bump("lost")
          break
        }
        // The same screen can come back laid out differently: aim at where the target is now.
        val target = seen?.find(first) ?: first
        val mark = sim.mark()
        val after = if (act(target)) observe() else null
        val errors = sim.appErrors(mark).map(::describe)
        if (after == null) {
          edges += Edge(from.id, target, EXIT, errors)
          current = null
          continue
        }
        if (record(after, from.path + target)) queue += after.fingerprint
        edges += Edge(from.id, target, screens.getValue(after.fingerprint).id, errors)
        current = after.fingerprint
      }
    }
    val graph = graph(System.currentTimeMillis() - began)
    File(out, "graph.json").writeText(PRETTY.encodeToString(JsonObject.serializer(), graph))
    File(out, "index.html").writeText(crawlHtml(graph))
    return graph
  }

  /**
   * From wherever the crawl is to [to]: Back when it leads there, else the app afresh and [to]'s
   * path again. Returns the fingerprint of the screen it ended on.
   */
  private fun comeBack(current: String?, to: Found): String? {
    var now = current
    // An app where Back never has led back (one activity, no back handler) stops being asked.
    val hopeless = count("backs") >= BACKS_BEFORE_GIVING_UP && count("backsThatReturned") == 0
    if (now != null && !hopeless) {
      bump("backs")
      now = if (send("back")) observe()?.fingerprint else null
      if (now == to.screen.fingerprint) bump("backsThatReturned")
    }
    if (now != to.screen.fingerprint) now = replay(to)
    return now
  }

  /** The app started afresh and [to]'s path tapped again. */
  private fun replay(to: Found): String? {
    bump("restarts")
    val started =
      timed("restart") {
        runCatching { sim.command("restart", "keepData" to false, timeoutMillis = 300_000) }
          // A session with no supervisor (Simulator.start) has no restart: its activity again.
          .recoverCatching { sim.command("launch") }
          .isSuccess
      }
    if (!started) return null
    var screen = observe()
    for (step in to.path) {
      val target = screen?.find(step) ?: return screen?.fingerprint
      if (!act(target)) return null
      screen = observe()
    }
    return screen?.fingerprint
  }

  private fun act(target: CrawlTarget): Boolean {
    bump("actions")
    val toY = target.swipeToY
    return if (toY == null) send("tap", "x" to target.x, "y" to target.y)
    else
      send(
        "swipe",
        "x1" to target.x,
        "y1" to target.y,
        "x2" to target.x,
        "y2" to toY,
        "durationMs" to 300,
      )
  }

  /**
   * The screen once it has stopped changing and two reads of it in a row agree; null when the app
   * is not on screen (it finished, crashed, or handed over to another app).
   */
  private fun observe(): CrawlScreen? {
    var last: CrawlScreen? = null
    for (read in 1..MAX_READS) {
      // The second read only confirms the first, which was taken of a still screen.
      if (read != 2 || !canWait) still()
      val info = ask("info") ?: return null
      if (info.string("activity") == null || info["onScreen"].isFalse()) return null
      val result = ask("hierarchy", "flat" to true) ?: return null
      val screen = CrawlScreen(flatten(result), width, height)
      if (last?.fingerprint == screen.fingerprint) {
        reads.merge(read, 1, Int::plus)
        trees.getOrPut(screen.fingerprint) { mutableSetOf() } += screen.tree
        seen = screen
        return screen
      }
      last = screen
    }
    bump("neverSettled")
    seen = last
    return last
  }

  /**
   * Waits for the screen to stop changing: two reads that agree are not enough while one screen
   * fades into the next with both in the tree. A backend with no `wait` gets a pause instead.
   */
  private fun still() {
    if (canWait) canWait = send("wait", "until" to "still", "ms" to STILL_MILLIS)
    if (!canWait) Thread.sleep(PAUSE_MILLIS)
  }

  private fun record(screen: CrawlScreen, path: List<CrawlTarget>): Boolean {
    if (screen.fingerprint in screens) return false
    val id = "s${screens.size}"
    send("screenshot", "path" to File(out, "$id.png").absolutePath)
    val activity = ask("info")?.string("activity")
    screens[screen.fingerprint] = Found(id, screen, path, activity)
    val via = path.lastOrNull()?.let { " after \"${it.label}\"" }.orEmpty()
    log("$id ${activity?.substringAfterLast('.') ?: "?"}: ${screen.title()}$via")
    return true
  }

  private fun send(name: String, vararg args: Pair<String, Any?>): Boolean =
    ask(name, *args) != null

  /** A command's result, timed; null when it failed, as every command does once the app is gone. */
  private fun ask(name: String, vararg args: Pair<String, Any?>): JsonObject? =
    timed(name) { runCatching { sim.command(name, *args) }.getOrNull() }

  private fun <T> timed(name: String, block: () -> T): T {
    val began = System.nanoTime()
    try {
      return block()
    } finally {
      times.getOrPut(name) { mutableListOf() } += (System.nanoTime() - began) / 1_000_000
    }
  }

  private fun count(name: String): Int = counts[name] ?: 0

  private fun bump(name: String) {
    counts.merge(name, 1, Int::plus)
  }

  private fun describe(error: JsonObject): String =
    error.string("message") ?: error.string("kind") ?: error.toString().take(200)

  private fun graph(elapsedMillis: Long): JsonObject = buildJsonObject {
    put(
      "summary",
      buildJsonObject {
        put("seconds", elapsedMillis / 1000.0)
        put("screens", screens.size)
        put("layouts", screens.values.map { it.screen.shape }.distinct().size)
        put(
          "activities",
          JsonArray(screens.values.mapNotNull { it.activity }.distinct().map(::JsonPrimitive)),
        )
        put("edges", edges.size)
        put("edgesToAnotherScreen", edges.count { it.from != it.to })
        put("errors", edges.sumOf { it.errors.size })
        for (name in COUNTS) put(name, count(name))
        put("secondsPerAction", elapsedMillis / 1000.0 / count("actions").coerceAtLeast(1))
        put(
          "medianMs",
          buildJsonObject { times.forEach { (cmd, ms) -> put(cmd, ms.sorted()[ms.size / 2]) } },
        )
        put("readsToSettle", buildJsonObject { reads.forEach { (n, times) -> put("$n", times) } })
        // Screens seen with more than one tree: what a fingerprint of every node would split.
        put("screensWithLayoutOnlyChanges", trees.values.count { it.size > 1 })
      },
    )
    put(
      "screens",
      buildJsonArray {
        for (found in screens.values) {
          add(
            buildJsonObject {
              put("id", found.id)
              put("fingerprint", found.screen.fingerprint)
              put("layout", found.screen.shape)
              found.activity?.let { put("activity", it) }
              put("screenshot", "${found.id}.png")
              put("title", found.screen.title())
              put("depth", found.path.size)
              put("path", JsonArray(found.path.map(CrawlTarget::toJson)))
              put("targets", JsonArray(found.screen.targets.map(CrawlTarget::toJson)))
            },
          )
        }
      },
    )
    put(
      "edges",
      buildJsonArray {
        for (edge in edges) {
          add(
            buildJsonObject {
              put("from", edge.from)
              put("action", edge.action.toJson())
              put("to", edge.to)
              if (edge.errors.isNotEmpty())
                put("errors", JsonArray(edge.errors.map(::JsonPrimitive)))
            },
          )
        }
      },
    )
  }

  private companion object {
    const val EXIT = "exit"
    const val MAX_READS = 8
    const val STILL_MILLIS = 2000
    const val PAUSE_MILLIS = 500L
    const val BACKS_BEFORE_GIVING_UP = 3
    val COUNTS = listOf("actions", "backs", "backsThatReturned", "restarts", "lost", "neverSettled")
    val PRETTY = Json { prettyPrint = true }
  }
}

/** Something to do on a screen: a tap at a point, or with [swipeToY] a swipe up from it. */
internal data class CrawlTarget(
  val label: String,
  /** Which of the screen's targets with this label, from the top. */
  val ordinal: Int,
  val x: Int,
  val y: Int,
  val swipeToY: Int? = null,
) {
  fun toJson(): JsonObject = buildJsonObject {
    put("label", label)
    if (ordinal > 0) put("ordinal", ordinal)
    put("kind", if (swipeToY == null) "tap" else "swipe")
  }
}

/** One read of the hierarchy: what the screen is, and what there is to do on it. */
internal class CrawlScreen(nodes: List<JsonObject>, width: Int, height: Int) {
  private class Row(val node: JsonObject) {
    val cls = node.string("cls")
    val id = node.string("resourceId")
    val text = node.string("text")
    val desc = node.string("desc")
    val flags =
      (node["flags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
    val clickable = "clickable" in flags
    val bounds = bounds(node)

    /** Text, a description, an id, or something to tap: what a person could name. */
    val named = text != null || desc != null || id != null || clickable

    // A counter ("3 items", "12:04") is one screen, not one a value.
    fun key(): String =
      listOf(cls, id, text?.digitless(), desc?.digitless(), clickable).joinToString("\u0001")
  }

  private val rows = nodes.map(::Row)

  /**
   * The screen's identity: its named nodes in order, with no bounds and no digits. Layout boxes,
   * ripples and a tab's indicator come and go on what a person calls the same screen.
   */
  val fingerprint: String = digest(rows.filter { it.named }.map { it.key() })

  /** Every node: what [fingerprint] would be with the layout-only nodes left in. */
  val tree: String = digest(rows.map { it.key() })

  /** The screen's layout with its text left out: screens of one template share it. */
  val shape: String =
    digest(rows.filter { it.named }.map { "${it.cls}\u0001${it.id}\u0001${it.clickable}" })

  val texts: List<String> = rows.mapNotNull { it.text ?: it.desc }

  val targets: List<CrawlTarget> = buildList {
    val ordinals = mutableMapOf<String, Int>()
    val points = mutableSetOf<Pair<Int, Int>>()
    for (row in rows) {
      val b = row.bounds ?: continue
      // A text field takes focus and the keyboard, not the user somewhere else.
      if (!row.clickable || "editable" in row.flags) continue
      if (b[2] - b[0] < MIN_SIZE || b[3] - b[1] < MIN_SIZE) continue
      val x = (b[0] + b[2]) / 2
      val y = (b[1] + b[3]) / 2
      if (x !in 0 until width || y !in 0 until height || !points.add(x to y)) continue
      val label = row.text ?: row.desc ?: labelInside(b) ?: row.cls?.substringAfterLast('.') ?: "?"
      val ordinal = ordinals.merge(label, 1, Int::plus)!! - 1
      // A target is found again by label and ordinal, so a replay survives a moved layout.
      add(CrawlTarget(label, ordinal, x, y))
    }
    // What is below the fold is another screen, a swipe away: inside what scrolls, when the
    // backend says what does.
    val area =
      rows
        .filter { "scrollable" in it.flags }
        .mapNotNull { it.bounds }
        .maxByOrNull { (it[2] - it[0]) * (it[3] - it[1]) } ?: listOf(0, 0, width, height)
    val top = area[1].coerceAtLeast(0)
    val bottom = area[3].coerceAtMost(height)
    add(
      CrawlTarget(
        SCROLL,
        0,
        ((area[0] + area[2]) / 2).coerceIn(0, (width - 1).coerceAtLeast(0)),
        top + (bottom - top) * 3 / 4,
        swipeToY = top + (bottom - top) / 4,
      ),
    )
  }

  fun find(target: CrawlTarget): CrawlTarget? = targets.firstOrNull {
    it.label == target.label && it.ordinal == target.ordinal
  }

  fun title(): String = texts.take(3).joinToString(" · ").take(80)

  /** The labels inside a clickable's bounds: Compose's unmerged tree puts them on child nodes. */
  private fun labelInside(box: List<Int>): String? =
    rows
      .filter { row ->
        val b = row.bounds
        b != null && b[0] >= box[0] && b[1] >= box[1] && b[2] <= box[2] && b[3] <= box[3]
      }
      .mapNotNull { it.text ?: it.desc }
      .distinct()
      .joinToString(" / ")
      .take(MAX_LABEL)
      .ifEmpty { null }

  private companion object {
    const val SCROLL = "(scroll down)"
    const val MIN_SIZE = 8
    const val MAX_LABEL = 60
    val DIGITS = Regex("\\d+")

    fun String.digitless(): String = replace(DIGITS, "#")

    fun bounds(node: JsonObject): List<Int>? = runCatching {
      node["bounds"]!!.jsonArray.map { (it as JsonPrimitive).content.toDouble().toInt() }
    }
      .getOrNull()
      ?.takeIf { it.size == 4 }

    fun digest(lines: List<String>): String =
      MessageDigest.getInstance("SHA-1")
        .digest(lines.joinToString("\n").toByteArray())
        .take(5)
        .joinToString("") { "%02x".format(it) }
  }
}

private fun kotlinx.serialization.json.JsonElement?.isFalse(): Boolean =
  (this as? JsonPrimitive)?.booleanOrNull == false

/** The hierarchy's nodes in order: an object with `bounds`, wherever the backend nests it. */
private fun flatten(result: kotlinx.serialization.json.JsonElement): List<JsonObject> = buildList {
  fun walk(element: kotlinx.serialization.json.JsonElement) {
    when (element) {
      is JsonObject -> {
        if ("bounds" in element) add(element)
        element.values.forEach(::walk)
      }
      is JsonArray -> element.forEach(::walk)
      else -> Unit
    }
  }
  walk(result)
}

/**
 * `index.html`: a card a screen, with its screenshot, how the crawl got there and where it leads.
 */
internal fun crawlHtml(graph: JsonObject): String {
  fun esc(text: String) =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
  val summary = graph["summary"] as JsonObject
  val screens = (graph["screens"] as JsonArray).map { it as JsonObject }
  val edges = (graph["edges"] as JsonArray).map { it as JsonObject }
  fun label(action: JsonObject?) = action?.string("label").orEmpty()
  val cards =
    screens.joinToString("\n") { screen ->
      val id = screen.string("id").orEmpty()
      val via =
        (screen["path"] as JsonArray)
          .joinToString(" › ") { label(it as JsonObject) }
          .ifEmpty { "start" }
      val links =
        edges
          // A tap that stays on the screen is not a link, unless the app raised an error on it.
          .filter { it.string("from") == id && (it.string("to") != id || "errors" in it) }
          .joinToString("") { edge ->
            val to = edge.string("to").orEmpty()
            val errors = (edge["errors"] as? JsonArray)?.size ?: 0
            val target =
              when (to) {
                "exit" -> "leaves the app"
                id -> "stays here"
                else -> "<a href=\"#$to\">$to</a>"
              }
            val flag =
              if (errors > 0) " <b>$errors error${if (errors == 1) "" else "s"}</b>" else ""
            "<li>${esc(label(edge["action"] as? JsonObject))} → $target$flag</li>"
          }
      """
      <section id="$id">
        <a href="${esc(screen.string("screenshot").orEmpty())}"><img src="${esc(screen.string("screenshot").orEmpty())}" alt="" loading="lazy"></a>
        <div>
          <h2><span>$id</span> ${esc(screen.string("title").orEmpty())}</h2>
          <p>${esc(screen.string("activity")?.substringAfterLast('.').orEmpty())}</p>
          <p>${esc(via)}</p>
          <ul>$links</ul>
        </div>
      </section>
      """
        .trimIndent()
    }
  fun number(key: String) = (summary[key] as? JsonPrimitive)?.content ?: "0"
  val seconds = number("seconds").toDoubleOrNull()?.let { "%.0f".format(it) } ?: "?"
  val facts =
    listOf(
        "${number("screens")} screens",
        "${number("layouts")} layouts",
        "${number("edgesToAnotherScreen")} links",
        "${number("actions")} actions",
        "${number("restarts")} restarts",
        "${number("errors")} errors",
        "$seconds s",
      )
      .joinToString(" · ")
  return """
    <!doctype html>
    <html lang="en">
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>App sitemap</title>
    <style>
      :root { color-scheme: light dark; --bg: #fafafa; --card: #fff; --line: #ddd; --text: #222; --dim: #666; }
      @media (prefers-color-scheme: dark) {
        :root { --bg: #121212; --card: #1e1e1e; --line: #333; --text: #eee; --dim: #aaa; }
      }
      body { font: 14px system-ui, sans-serif; margin: 16px; background: var(--bg); color: var(--text); }
      h1 { font-size: 20px; margin: 0 0 4px; }
      main { display: grid; grid-template-columns: repeat(auto-fill, minmax(300px, 1fr)); gap: 12px; margin-top: 16px; }
      section { display: flex; gap: 10px; background: var(--card); border: 1px solid var(--line); border-radius: 8px; padding: 10px; }
      section:target { outline: 2px solid #06c; }
      img { width: 110px; border: 1px solid var(--line); display: block; }
      h2 { font-size: 14px; margin: 0; overflow-wrap: anywhere; }
      h2 span, p { color: var(--dim); }
      p { margin: 4px 0; overflow-wrap: anywhere; }
      ul { margin: 6px 0 0; padding-left: 16px; }
      b { color: #c62828; }
    </style>
    <h1>App sitemap</h1>
    <p>$facts</p>
    <main>
    $cards
    </main>
    </html>
    """
    .trimIndent()
}

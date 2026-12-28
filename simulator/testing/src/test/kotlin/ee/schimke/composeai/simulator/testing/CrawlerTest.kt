package ee.schimke.composeai.simulator.testing

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.AppSimulatorApp
import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import ee.schimke.composeai.simulator.launch.AppSimulatorSession
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

val CrawlerTest by testSuite {
  test("a screen is its named nodes without bounds digits or layout boxes") {
    val inbox =
      listOf(
        node(text = "Inbox", bounds = listOf(0, 0, 540, 40)),
        node(clickable = true, bounds = listOf(0, 100, 540, 200)),
        node(text = "3 unread", bounds = listOf(20, 120, 300, 160)),
      )
    val screen = CrawlScreen(inbox, 540, 960)
    // Moved, recounted, and with a ripple and a tab's indicator in the tree: the same screen.
    val later =
      listOf(
        node(bounds = listOf(0, 0, 540, 960)),
        node(text = "Inbox", bounds = listOf(0, 20, 540, 60)),
        node(clickable = true, bounds = listOf(0, 300, 540, 400)),
        node(bounds = listOf(0, 300, 540, 400)),
        node(text = "12 unread", bounds = listOf(20, 320, 300, 360)),
      )
    assertEquals(screen.fingerprint, CrawlScreen(later, 540, 960).fingerprint)
    assertNotEquals(screen.tree, CrawlScreen(later, 540, 960).tree)
    // Other words are another screen, of the same layout.
    val photos = inbox.map {
      if (it.string("text") == "Inbox") node(text = "Photos", bounds = listOf(0, 0, 540, 40))
      else it
    }
    assertNotEquals(screen.fingerprint, CrawlScreen(photos, 540, 960).fingerprint)
    assertEquals(screen.shape, CrawlScreen(photos, 540, 960).shape)
  }

  test("targets are named by what is inside them and found again by label and ordinal") {
    val nodes =
      listOf(
        node(text = "Search", clickable = true, editable = true, bounds = listOf(0, 0, 540, 40)),
        node(clickable = true, bounds = listOf(0, 100, 540, 200)),
        node(text = "Podcasts", bounds = listOf(20, 120, 300, 160)),
        node(text = "12 episodes", bounds = listOf(20, 160, 300, 190)),
        node(desc = "More", clickable = true, bounds = listOf(480, 300, 540, 340)),
        node(desc = "More", clickable = true, bounds = listOf(480, 400, 540, 440)),
        node(clickable = true, cls = "android.widget.Switch", bounds = listOf(400, 500, 540, 540)),
        node(text = "Off screen", clickable = true, bounds = listOf(0, 2000, 540, 2100)),
        node(scrollable = true, bounds = listOf(0, 100, 540, 900)),
      )
    val targets = CrawlScreen(nodes, 540, 960).targets
    assertEquals(
      listOf("Podcasts / 12 episodes", "More", "More", "Switch", "(scroll down)"),
      targets.map { it.label },
    )
    assertEquals(listOf(0, 0, 1, 0, 0), targets.map { it.ordinal })
    // The swipe is inside what scrolls, from three quarters down it to a quarter.
    assertEquals(CrawlTarget("(scroll down)", 0, 270, 700, swipeToY = 300), targets.last())
    assertNull(targets[0].swipeToY)

    val moved = nodes.map { n ->
      if (n.string("desc") == "More")
        node(
          desc = "More",
          clickable = true,
          bounds = bounds(n).let { listOf(it[0], it[1] + 50, it[2], it[3] + 50) },
        )
      else n
    }
    val again = CrawlScreen(moved, 540, 960).find(targets[2])
    assertEquals(470, again?.y)
  }

  test("a crawl finds every screen comes back by back or a restart and writes the sitemap") {
    val out = Files.createTempDirectory("crawl").toFile()
    val app = FakeApp()
    val lines = mutableListOf<String>()
    val graph = Crawler(Simulator(app, app.events), out, log = lines::add).run()

    val screens = graph["screens"]!!.jsonArray.map { it.jsonObject }
    assertEquals(
      listOf("Home", "Photos", "Player", "Settings", "Home"),
      screens.map { it.string("title")!!.substringBefore(" ·") },
      "home, the three screens its buttons open, and home scrolled",
    )
    assertEquals(listOf(0, 1, 1, 1, 1), screens.map { it["depth"]!!.jsonPrimitive.int })
    assertEquals(
      listOf("fake.app.Main", "fake.app.Settings"),
      graph.summary("activities").jsonArray.map { it.jsonPrimitive.content },
    )
    val edges = graph["edges"]!!.jsonArray.map { it.jsonObject }
    fun to(from: String, label: String) =
      edges
        .single { it.string("from") == from && it["action"]!!.jsonObject.string("label") == label }
        .string("to")
    assertEquals("s1", to("s0", "Photos"))
    assertEquals("s3", to("s0", "Settings"))
    assertEquals("s4", to("s0", "(scroll down)"))
    assertEquals("s0", to("s1", "Home"), "a tab leads back to a screen already known")
    assertEquals("exit", to("s3", "Sign out"), "a tap that finishes the app is an edge out")
    assertEquals(
      listOf("boom"),
      edges
        .single { it.string("to") == "s2" && it.string("from") == "s0" }["errors"]!!
        .jsonArray
        .map { it.jsonPrimitive.content },
    )

    // Back returns from Settings (another activity) and from nowhere else, so the rest restarts.
    assertTrue(graph.summary("backsThatReturned").jsonPrimitive.int >= 1, "$graph")
    assertTrue(app.restarts >= 1, "the fake app was restarted")
    assertTrue(app.restartsKeepingData == 0, "every restart is a fresh one")
    assertEquals(app.restarts, graph.summary("restarts").jsonPrimitive.int)
    assertEquals(0, graph.summary("lost").jsonPrimitive.int)
    // The ripple the fake leaves behind after a tap never made a screen of its own.
    assertTrue(graph.summary("screensWithLayoutOnlyChanges").jsonPrimitive.int >= 1, "$graph")

    assertEquals(
      graph,
      kotlinx.serialization.json.Json.parseToJsonElement(File(out, "graph.json").readText()),
    )
    for (screen in screens) assertTrue(File(out, screen.string("screenshot")!!).isFile)
    val html = File(out, "index.html").readText()
    assertTrue("<section id=\"s3\">" in html && "Sign out → leaves the app" in html, html)
    assertTrue("Player → <a href=\"#s2\">s2</a> <b>1 error</b>" in html, html)
    assertEquals(5, lines.size)
    assertTrue(
      lines[3].startsWith("s3 Settings: Settings") && lines[3].endsWith("after \"Settings\""),
      lines[3],
    )
  }

  test("a crawl stops at its budget and its depth") {
    val out = Files.createTempDirectory("crawl").toFile()
    val shallow = Crawler(simulator(FakeApp()), out, maxActions = 3).run()
    assertEquals(3, shallow.summary("actions").jsonPrimitive.int)
    // Depth 0 records the first screen and explores nothing.
    val none = Crawler(simulator(FakeApp()), out, maxDepth = 0).run()
    assertEquals(1, none.summary("screens").jsonPrimitive.int)
    assertEquals(0, none.summary("actions").jsonPrimitive.int)
  }

  test("a backend with no wait gets a pause instead") {
    val out = Files.createTempDirectory("crawl").toFile()
    val app = FakeApp(hasWait = false)
    val graph = Crawler(simulator(app), out, maxActions = 1).run()
    assertEquals(1, app.waits, "wait is asked for once, then not again")
    assertEquals(1, graph.summary("actions").jsonPrimitive.int)
  }

  test("the sitemap shows a tap that stays on its screen only when it raised an error") {
    fun edge(label: String, error: String? = null) = buildJsonObject {
      put("from", "s0")
      put("action", buildJsonObject { put("label", label) })
      put("to", "s0")
      if (error != null) put("errors", JsonArray(listOf(JsonPrimitive(error))))
    }
    val graph = buildJsonObject {
      put("summary", buildJsonObject { put("screens", 1) })
      put(
        "screens",
        JsonArray(
          listOf(
            buildJsonObject {
              put("id", "s0")
              put("screenshot", "s0.png")
              put("title", "Home")
              put("path", JsonArray(emptyList()))
            },
          ),
        ),
      )
      put("edges", JsonArray(listOf(edge("Refresh"), edge("Save", error = "boom"))))
    }
    val html = crawlHtml(graph)
    assertTrue("<li>Save → stays here <b>1 error</b></li>" in html, html)
    assertTrue("Refresh" !in html, html)
  }
}

private fun simulator(app: FakeApp) = Simulator(app, app.events)

private fun JsonObject.summary(key: String): JsonElement = this["summary"]!!.jsonObject[key]!!

private fun node(
  text: String? = null,
  desc: String? = null,
  clickable: Boolean = false,
  editable: Boolean = false,
  scrollable: Boolean = false,
  cls: String = "android.view.View",
  bounds: List<Int>,
) = buildJsonObject {
  put("cls", cls)
  if (text != null) put("text", text)
  if (desc != null) put("desc", desc)
  val flags =
    listOfNotNull(
      "clickable".takeIf { clickable },
      "editable".takeIf { editable },
      "scrollable".takeIf { scrollable },
    )
  if (flags.isNotEmpty()) put("flags", JsonArray(flags.map(::JsonPrimitive)))
  put("bounds", JsonArray(bounds.map(::JsonPrimitive)))
}

private fun bounds(node: JsonObject): List<Int> =
  node["bounds"]!!.jsonArray.map { it.jsonPrimitive.int }

/**
 * An app on the control channel: a home screen with three tabs and a list that scrolls, a Settings
 * activity (Back returns from it; "Sign out" finishes the app), and a ripple left in the tree after
 * every tap.
 */
private class FakeApp(private val hasWait: Boolean = true) : AppSimulatorSession {
  var restarts = 0
  var restartsKeepingData = 0
  var waits = 0
  private var screen = "Home"
  private var scrolled = false
  private var rippled = false
  private var exited = false

  /** Where the app's `error` events go: the log of the [Simulator] driving it. */
  val events = EventLog()

  override val devices = listOf(AppSimulatorDevice.PHONE)
  override val apps = emptyList<AppSimulatorApp>()
  override val alive = true

  override fun isRunning(app: AppSimulatorApp) = true

  override fun onScreen(device: AppSimulatorDevice) = error("not asked")

  override fun awaitReady(timeoutMillis: Long) = true

  override fun command(
    device: AppSimulatorDevice,
    command: JsonObject,
    timeoutMillis: Long,
  ): JsonElement {
    fun arg(key: String) = command[key]!!.jsonPrimitive
    return when (val cmd = arg("cmd").content) {
      "info" ->
        buildJsonObject {
          put("width", 540)
          put("height", 960)
          if (!exited)
            put("activity", if (screen == "Settings") "fake.app.Settings" else "fake.app.Main")
        }
      "hierarchy" -> buildJsonObject { put("nodes", JsonArray(nodes())) }
      "wait" -> {
        waits++
        check(hasWait) { "unknown command: wait" }
        JsonObject(emptyMap())
      }
      "screenshot" -> JsonObject(emptyMap()).also { File(arg("path").content).writeText("png") }
      "tap" -> JsonObject(emptyMap()).also { tap(arg("x").int, arg("y").int) }
      "swipe" -> JsonObject(emptyMap()).also { if (screen == "Home") scrolled = true }
      "back" ->
        JsonObject(emptyMap()).also {
          if (screen == "Settings") screen = "Home" else exited = true
          rippled = false
        }
      "restart" ->
        JsonObject(emptyMap()).also {
          restarts++
          if (command["keepData"]?.jsonPrimitive?.content != "false") restartsKeepingData++
          screen = "Home"
          scrolled = false
          rippled = false
          exited = false
        }
      else -> error("unknown command: $cmd")
    }
  }

  private fun buttons(): List<Pair<String, Int>> =
    when (screen) {
      "Home" -> listOf("Photos" to 100, "Player" to 200, "Settings" to 300)
      "Settings" -> listOf("Sign out" to 100)
      else -> listOf("Home" to 100)
    }

  private fun nodes(): List<JsonObject> = buildList {
    add(node(text = screen, bounds = listOf(0, 0, 540, 40)))
    if (rippled) add(node(bounds = listOf(0, 0, 100, 100)))
    for ((label, y) in buttons()) {
      add(node(clickable = true, bounds = listOf(0, y, 540, y + 80)))
      add(node(text = label, bounds = listOf(20, y + 20, 300, y + 60)))
    }
    if (screen == "Home") {
      add(node(scrollable = true, bounds = listOf(0, 400, 540, 960)))
      add(
        node(
          text = if (scrolled) "Row 20 of the list, below the fold" else "Row 1",
          bounds = listOf(0, 420, 540, 460),
        ),
      )
      if (scrolled) add(node(text = "The end", bounds = listOf(0, 500, 540, 540)))
    }
  }

  private fun tap(x: Int, y: Int) {
    val label =
      buttons().firstOrNull { (_, top) -> y in top until top + 80 && x in 0 until 540 }?.first
        ?: return
    rippled = true
    when (label) {
      "Sign out" -> exited = true
      "Player" -> {
        screen = label
        events.add(
          AppSimulatorDevice.PHONE,
          buildJsonObject {
            put("event", "error")
            put("message", "boom")
          },
        )
      }
      else -> screen = label
    }
    scrolled = false
  }

  override fun command(app: AppSimulatorApp, command: JsonObject, timeoutMillis: Long) =
    error("not asked")

  override fun pids() = emptyList<Long>()

  override fun pids(app: AppSimulatorApp) = emptyList<Long>()

  override fun pause() = Unit

  override fun resume() = Unit

  override fun stderrTail(device: AppSimulatorDevice) = emptyList<String>()

  override fun stderrTail(app: AppSimulatorApp) = emptyList<String>()

  override fun close() = Unit
}

package ee.schimke.composeai.simulator.service

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.ScreenshotAnimations
import com.microsoft.playwright.options.ScreenshotCaret
import com.microsoft.playwright.options.WaitForSelectorState
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir

/**
 * The simulator's pages as a browser draws them: a walk through the index and the viewer (start
 * screen, display picked, booting, live, a watch added) on [FakeSimulatorRuntime], a PNG of each
 * state in `web.previews.out` with an `index.json` naming them. `.github/workflows/web-preview.yml`
 * posts the ones a pull request changes, before and after.
 *
 * Run with `./gradlew :simulator-service:webPreviews`; it needs Chromium (Playwright's, at the
 * version `gradle/libs.versions.toml` pins). Each state is reached by waiting for what the page
 * shows, not for time, so the same code draws the same pixels.
 */
@Tag("web-previews")
class WebPreviewShots {
  @TempDir lateinit var dir: Path

  @Serializable data class Shot(val id: String, val title: String)

  private val runtime = FakeSimulatorRuntime().apply { screens = ::screen }
  private val shots = mutableListOf<Shot>()
  private val errors = mutableListOf<String>()

  /** When builds are published: 3 hours before the page's fixed time, so their pages say so. */
  private var buildsNow = FIXED_TIME - 3 * 3_600_000L

  @Test
  fun `walk the pages`() {
    val out =
      File(
        System.getProperty("web.previews.out") ?: error("run me as :simulator-service:webPreviews"),
      )
    out.deleteRecursively()
    out.mkdirs()
    val registry = SimulatorAppRegistry(File(dir.toFile(), "apps"), onLog = {})
    val startupShots =
      SimulatorStartupShots(File(dir.toFile(), "shots"), clock = { 0L }, onLog = {})
    val builds =
      SimulatorBuildRegistry(File(dir.toFile(), "sim-builds"), clock = { buildsNow }, onLog = {})
    val sim =
      ServeSimulator(
        registry = registry,
        sessions =
          SimulatorSessions(
            registry,
            runtime,
            capacity = SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 4),
            frameIntervalMillis = 50,
            onLog = {},
            // The page's own fixed time: a booting card's progress and time to go are worked out
            // from the server's clock, so a real one drew them a little further on each run.
            clock = { FIXED_TIME },
            kept =
              SimulatorKeptData(
                File(dir.toFile(), "kept"),
                clock = { FIXED_TIME },
                signersOf = { null },
                onLog = {},
              ),
          ),
        embedTokens = SimulatorEmbedTokens("k".repeat(32).toByteArray()),
        startupShots = startupShots,
        builds = builds,
      )
    registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk())
    registry.installApk("demo", SimulatorDevice.WATCH, SimulatorFixtures.watchApk())
    registry.putConfig("demo", SimulatorAppConfig(label = "Demo"))
    for (device in listOf(SimulatorDevice.PHONE, SimulatorDevice.WATCH)) {
      startupShots.store("demo", null, frame(device, splash(device)))
    }
    // Apps on the other form factors, for the index's corner badges: a TV and glasses with their
    // own startup screens, a car without one yet (its icon), and an XR app alone.
    val others =
      listOf(
        Triple("tvdemo", "Living Room", SimulatorDevice.TV),
        Triple("cardemo", "Road Trip", SimulatorDevice.CAR),
        Triple("glassesdemo", "Glance", SimulatorDevice.GLIMMER),
      )
    // Each on its own framework, so the index's framework chips have something to choose between.
    val marks =
      mapOf(
        "tvdemo" to listOf("META-INF/androidx.compose.runtime_runtime.version"),
        "cardemo" to listOf("lib/x86_64/libflutter.so"),
        "glassesdemo" to listOf("assets/index.android.bundle"),
      )
    for ((id, label, device) in others) {
      val apk = SimulatorFixtures.apk("com.example.$id", watch = false, extra = marks.getValue(id))
      registry.installApk(id, SimulatorDevice.PHONE, apk)
      registry.installApk(id, device, apk)
      registry.putConfig(id, SimulatorAppConfig(label = label))
      startupShots.store(id, null, frame(SimulatorDevice.PHONE, splash(SimulatorDevice.PHONE)))
    }
    startupShots.store("tvdemo", null, frame(SimulatorDevice.TV, landscape(960 to 540)))
    startupShots.store("glassesdemo", null, frame(SimulatorDevice.GLIMMER, glasses()))
    registry.installApk("xrdemo", SimulatorDevice.XR, SimulatorFixtures.phoneApk("com.example.xr"))
    registry.putConfig("xrdemo", SimulatorAppConfig(label = "Spaces"))
    // The foldable's own startup screen, at its own shape: the viewer shows it, not the phone's.
    val foldable = SimulatorDeviceProfile.of("foldable")!!
    startupShots.store(
      "demo",
      null,
      frame(SimulatorDevice.PHONE, splash(SimulatorDevice.PHONE, foldable)),
      foldable,
    )
    val engine =
      embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        install(WebSockets)
        routing {
          installSimulatorRoutes(
            sim,
            isOperator = { it.request.headers[SIMULATOR_ADMIN_HEADER] == TOKEN },
            signedInActor = { it.request.headers[MEMBER_HEADER] },
            signedInAccount = {
              it.request.headers[MEMBER_HEADER]?.let { member ->
                SimSignedIn(member.substringAfter(':'), id = member)
              }
            },
            enabled = true,
            adbSignIn =
              SimulatorAdbSignIn({ SimSignedIn("octocat", guest = false) }, "/auth/github"),
          )
          // A self-hosted service's sign-in, by its shared token.
          val tokenAuth = SimTokenAuth("t".repeat(32), secure = false)
          get(SimTokenAuth.START_PATH) { with(tokenAuth) { handleStart() } }
          post(SimTokenAuth.START_PATH) { with(tokenAuth) { handleSignIn() } }
          // For a branch's lasting link: no builds, so the operator is told there is none, and a
          // visitor with no session is asked to sign in.
          installSimulatorBuildRoutes(
            simulator = sim,
            builds = builds,
            oidcVerifier = null,
            github = null,
            publicUrl = null,
            webhookSecret = null,
            isOperator = { it.request.headers[SIMULATOR_ADMIN_HEADER] == TOKEN },
            signedInLogin = { null },
            signIn = SimulatorSignIn(startPath = "/auth/github", logoutPath = "/auth/logout"),
            clock = { FIXED_TIME },
          )
        }
      }
    engine.start(wait = false)
    val port = runBlocking { engine.engine.resolvedConnectors().first().port }
    try {
      Playwright.create().use { pw ->
        val browser =
          pw
            .chromium()
            .launch(
              // Without a library path the build's JVM was given: Playwright's Chromium brings
              // its own, and another glib or libmount stops it starting.
              BrowserType.LaunchOptions()
                .setEnv(System.getenv() - "LD_LIBRARY_PATH")
                // A camera of Chromium's own (a test pattern), for the camera's states.
                .setArgs(
                  listOf("--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream"),
                ),
            )
        walk(browser, "http://127.0.0.1:$port", out, registry, builds)
        browser.close()
      }
    } finally {
      sim.close()
      engine.stop(100, 500)
    }
    File(out, "index.json")
      .writeText(Json { prettyPrint = true }.encodeToString(shots.toList()) + "\n")
    assertTrue(errors.isEmpty(), "the pages reported errors: $errors")
  }

  private fun walk(
    browser: Browser,
    base: String,
    out: File,
    registry: SimulatorAppRegistry,
    builds: SimulatorBuildRegistry,
  ) {
    fun contextOptions() =
      Browser.NewContextOptions()
        .setViewportSize(1100, 820)
        .setDeviceScaleFactor(2.0)
        .setExtraHTTPHeaders(mapOf(SIMULATOR_ADMIN_HEADER to TOKEN))
        .setReducedMotion(com.microsoft.playwright.options.ReducedMotion.REDUCE)
    fun watch(page: Page) {
      // The cards count seconds since a start: frozen, so each run draws the same "0 s".
      page.clock().setFixedTime(FIXED_TIME)
      page.onPageError { errors += "${page.url()}: $it" }
      page.onConsoleMessage { if (it.type() == "error") errors += "${page.url()}: ${it.text()}" }
    }
    val context = browser.newContext(contextOptions())
    var page = context.newPage()
    watch(page)
    fun shot(id: String, title: String) {
      page.waitForLoadState()
      page.screenshot(
        Page.ScreenshotOptions()
          .setPath(File(out, "$id.png").toPath())
          .setFullPage(true)
          .setAnimations(ScreenshotAnimations.DISABLED)
          .setCaret(ScreenshotCaret.HIDE)
          // Counted down from the server's own clock: left out, so it draws the same each run.
          .setStyle("#sim-remaining { visibility: hidden; }"),
      )
      shots += Shot(id, title)
    }
    fun await(selector: String) {
      try {
        page.waitForSelector(
          selector,
          Page.WaitForSelectorOptions().setState(WaitForSelectorState.VISIBLE).setTimeout(15_000.0),
        )
      } catch (e: com.microsoft.playwright.PlaywrightException) {
        // What the page showed instead, to see why.
        page.screenshot(
          Page.ScreenshotOptions().setPath(File(out, "failed.png").toPath()).setFullPage(true),
        )
        throw AssertionError("never showed $selector: ${page.innerText("body").take(600)}", e)
      }
    }
    fun ready(device: SimulatorDevice) =
      runtime.processes.last().emit(device, buildJsonObject { put("event", "ready") })

    page.navigate("$base/")
    await("text=Demo")
    shot("index", "Index: the apps an operator can start, other devices badged in the corner")
    page.hover(".tile[data-app=\"demo\"] a.run[data-mode=\"phone\"]")
    shot("index-start-phone", "Index: pointing at an app's phone, which starts it on the phone")
    page.hover(".tile[data-app=\"demo\"] a.run[data-mode=\"paired\"]")
    shot("index-start-paired", "Index: pointing at its watch, which starts the phone and watch")
    page.keyboard().down("Shift")
    await(".tile[data-app=\"demo\"] a.run[data-mode=\"watch\"] .solo-tip")
    shot("index-start-watch-alone", "Index: the same with Shift held, which starts the watch alone")
    page.keyboard().up("Shift")
    await(".tile[data-app=\"demo\"] a.run[data-mode=\"paired\"]")
    page.hover(".tile[data-app=\"cardemo\"] a.run[data-mode=\"car\"]")
    shot("index-start-car", "Index: pointing at a device that has only its icon yet")
    page.click("#sim-filters .chip[data-value=\"flutter\"]")
    await("#sim-filters .count:has-text(\"1 app\")")
    shot("index-filtered", "Index: the Flutter chip chosen, only that framework's apps left")
    page.fill("#sim-filters input[name=\"q\"]", "nothing like this")
    await("#sim-filter-none:visible")
    shot("index-filter-none", "Index: filters that match no app, and the message that says so")
    page.navigate("$base/")
    await("text=Demo")
    page.setViewportSize(560, 820)
    shot("index-narrow", "Index: a narrow window, the apps' row wrapping rather than scrolling")
    page.setViewportSize(1100, 820)
    page.click(".repo h2 .toggle")
    await(".repo .apps li.app")
    shot("index-expanded", "Index: a repository opened, each app's devices and start buttons")
    page.hover(".repo .apps li.app[data-app=\"demo\"] .launch a[href*=\"mode=paired\"]")
    shot("index-expanded-start", "Index: pointing at the paired start button, and what it starts")

    page.navigate("$base/simulator/demo")
    await(".device.pending.phone button.go")
    assertEquals(
      0,
      page.locator(".device.pending.phone select[aria-label=\"Phone Android version\"]").count(),
      "API level selector should be hidden by default",
    )
    shot("viewer-start", "Viewer: the phone, not yet started")

    page.navigate("$base/simulator/demo?sdk=35")
    await(".device.pending.phone select[aria-label=\"Phone Android version\"]")
    assertEquals(
      "35",
      page
        .locator(".device.pending.phone select[aria-label=\"Phone Android version\"]")
        .inputValue(),
    )
    shot("viewer-start-sdk", "Viewer: the phone with an explicit ?sdk=35 override")

    page.navigate("$base/simulator/demo")
    await(".device.pending.phone button.go")
    page.selectOption(".device.pending.phone select[aria-label=\"Phone display\"]", "foldable")
    shot("viewer-start-foldable", "Viewer: the phone switched to a foldable before it starts")
    page.selectOption(".device.pending.phone select[aria-label=\"Phone display\"]", "phone-large")

    // A server with another engine beside the simulator offers it; picked, the page says what it
    // is.
    val aglose =
      SimulatorBackendV1(
        "aglose",
        "apksim",
        "aglose's apksim, on Android 37's framework",
        SimulatorDevice.entries.map { it.id } - SimulatorDevice.QUEST.id,
        sdk = 37,
      )
    runtime.others = listOf(aglose)
    page.navigate("$base/simulator/demo")
    await("#sim-backend-wrap:not([hidden])")
    page.selectOption("#sim-backend", "aglose")
    await(".device.pending.phone button.go")
    shot("viewer-start-backend", "Viewer: apksim chosen to run the phone, not yet started")
    // An app whose own setting picks the engine: the menu leaves it to the server, and has every
    // engine by name.
    registry.putConfig("demo", SimulatorAppConfig(label = "Demo", backend = "aglose"))
    page.navigate("$base/simulator/demo")
    await("#sim-backend-wrap:not([hidden])")
    await(".device.pending.phone button.go")
    assertEquals("", page.locator("#sim-backend").inputValue())
    assertEquals(
      listOf("Automatic", "apksim", "android-simulator"),
      page.locator("#sim-backend option").allTextContents(),
    )
    shot("viewer-start-backend-automatic", "Viewer: the engine menu, left to the server")
    page.navigate("$base/simulator/demo?backend=simulator")
    await("#sim-backend-wrap:not([hidden])")
    await(".device.pending.phone button.go")
    assertEquals("simulator", page.locator("#sim-backend").inputValue())
    shot("viewer-start-backend-override", "Viewer: ?backend= chooses the simulator by name")
    registry.putConfig("demo", SimulatorAppConfig(label = "Demo"))
    runtime.others = emptyList()
    page.navigate("$base/simulator/demo")
    await(".device.pending.phone button.go")

    runtime.bootEvents = false
    page.click(".device.pending.phone button.go")
    await(".device.pending.phone .status:has-text(\"Starting the simulator\")")
    shot("viewer-booting", "Viewer: the phone starting")
    // The simulator's own startup marks: the card follows its phase, with the time it has to go.
    for (mark in listOf("launched", "main")) {
      runtime.processes
        .last()
        .emit(
          SimulatorDevice.PHONE,
          buildJsonObject {
            put("event", "startup")
            put("phase", mark)
          },
        )
    }
    await(".device.pending.phone .status:has-text(\"Loading Android\")")
    shot("viewer-booting-phase", "Viewer: the phone loading Android, its progress and time to go")

    ready(SimulatorDevice.PHONE)
    await(".device.live.phone")
    page.waitForTimeout(500.0)
    shot("viewer-live", "Viewer: the phone running, the tools panel closed until it is opened")

    runtime.runtimeInfo =
      SimulatorRuntimeStatusV1(
        javaVersion = 24,
        dexTranslator = "apksim",
        aotCache = "simulator-jdk24.aot",
        aotCacheBytes = 48L * 1024 * 1024,
        pool =
          SimulatorPoolStatusV1(
            configured = mapOf("phone" to 2, "watch" to 1),
            idle = mapOf("phone" to 1, "watch" to 1),
            hits = 3,
            misses = 0,
          ),
      )
    val statusPage =
      browser.newContext(contextOptions()).use { statusCtx ->
        val sp = statusCtx.newPage()
        watch(sp)
        sp.navigate("$base/status")
        sp.waitForSelector(".status .recent-launches table")
        sp.screenshot(
          Page.ScreenshotOptions()
            .setPath(File(out, "status.png").toPath())
            .setAnimations(ScreenshotAnimations.DISABLED)
            .setCaret(ScreenshotCaret.HIDE),
        )
        shots +=
          Shot("status", "Status: runtime fast-path, JVM pool, and recent launch diagnostics")
      }

    page.selectOption("#sim-add select.add", "watch-small")
    await(".device.pending.watch .status:has-text(\"Booting the watch\")")
    shot("viewer-watch-starting", "Viewer: a small watch added to the running phone, booting")

    ready(SimulatorDevice.WATCH)
    await(".device.live.watch")
    page.waitForTimeout(500.0)
    shot("viewer-paired-live", "Viewer: phone and watch running, paired")

    runtime.bootEvents = true
    page.navigate("$base/simulator/demo?mode=paired")
    await(".device.pending.watch button.dismiss")
    shot("viewer-paired-start", "Viewer: a paired app's phone and watch, not yet started")

    page.click(".device.pending.watch button.dismiss")
    await("#sim-add")
    shot("viewer-paired-dismissed", "Viewer: the watch dismissed, to add later")
    context.close()

    // Control panels: a featured one (Location, collapsed until opened) and one the app uses,
    // shown; the rest in the menu, one of them then added. A fresh context, so no earlier session
    // is
    // resumed and no panel was added before.
    runtime.answers["controls"] = Json.parseToJsonElement(CONTROL_PANELS)
    val controls = browser.newContext(contextOptions())
    page = controls.newPage()
    watch(page)
    page.navigate("$base/simulator/demo?mode=phone")
    await(".device.pending.phone button.go")
    page.click(".device.pending.phone button.go")
    await(".device.live.phone")
    // The tools panel starts closed; the status bar's Tools opens it.
    assertTrue(page.isHidden("#sim-side"), "the tools panel is open before it was asked for")
    page.click("#sim-status-tools")
    await("#sim-controls details.active canvas.rc")
    page.waitForTimeout(800.0)
    assertTrue(
      page.isVisible("#sim-controls details:not(.off):not(.active) summary:has-text('Location')"),
      "the featured Location panel is not on the page",
    )
    shot(
      "viewer-controls",
      "Viewer: the featured control panel and the one the app uses, the others in a menu",
    )

    page.selectOption("#sim-controls .controls-bar select", "phone/battery")
    page.waitForTimeout(800.0)
    shot("viewer-controls-added", "Viewer: a control panel added from the menu")

    // A watch joining is a new lane: the phone's panels stay as they are, not loaded again, and
    // each panel now names its device.
    page.evaluate(
      "document.querySelector('#sim-controls details.active canvas.rc').dataset.kept = '1'",
    )
    page.selectOption("#sim-add select.add", "watch-small")
    ready(SimulatorDevice.WATCH)
    await(".device.live.watch")
    await("#sim-controls details .badge.dev")
    page.waitForTimeout(800.0)
    assertTrue(
      page.evaluate("!!document.querySelector('#sim-controls canvas.rc[data-kept]')") == true,
      "the phone's panel was loaded again when the watch joined",
    )
    // With two devices, the add-a-panel menu groups each device's panels under its name.
    assertEquals(
      "Phone,Watch",
      page.evaluate(
        "Array.from(document.querySelectorAll('#sim-controls .controls-bar optgroup'))" +
          ".map((g) => g.label).join(',')",
      ),
    )

    // Logcat, for the operator's session: each device's log, filtered by level and text. Every
    // answer starts over (`reset`), so the repeated poll shows the same lines.
    runtime.answers["logcat"] = Json.parseToJsonElement(LOGCAT)
    page.click("#sim-tab-logcat")
    await("#sim-logcat-rows .l-E")
    page.waitForTimeout(300.0)
    shot("viewer-logcat", "Viewer: the operator's Logcat, phone and watch")
    runtime.answers.remove("logcat")

    // Inspect: the phone's view hierarchy, a node chosen and drawn on its screen.
    runtime.answers["hierarchy"] = Json.parseToJsonElement(HIERARCHY)
    page.click("#sim-tab-inspect")
    page.selectOption("#sim-inspect-device", "phone")
    page.click("#sim-inspect-refresh")
    await("#sim-inspect-tree .row:has-text(\"Call the bank\")")
    page.click("#sim-inspect-tree .row:has-text(\"Call the bank\")")
    await(".device.live.phone .screen .hl.sel")
    shot("viewer-inspect", "Viewer: Inspect, a node of the phone's hierarchy chosen")
    runtime.answers.remove("hierarchy")

    // Inspect's Compose tree: the app's composables, counting recompositions, one chosen.
    runtime.answers["composition"] = Json.parseToJsonElement(COMPOSITION)
    page.click("#sim-inspect-compose")
    await("#sim-inspect-tree .row:has-text(\"TaskCard\") .cnt.re")
    page.click("#sim-inspect-tree .row:has-text(\"TaskRow\")")
    await(".device.live.phone .screen .hl.sel")
    shot("viewer-inspect-compose", "Viewer: Inspect's Compose tree, counting recompositions")
    // Not counting, with the libraries' composables shown under the app's.
    runtime.answers["composition"] =
      Json.parseToJsonElement(COMPOSITION.replace("\"counting\":true", "\"counting\":false"))
    page.click("#sim-inspect-refresh")
    await("#sim-inspect-tree:not(:has(.cnt))")
    page.click("#sim-inspect-lib")
    await("#sim-inspect-tree .row:has-text(\"LazyColumn\")")
    page.click("#sim-inspect-tree .row:has-text(\"TaskList\")")
    shot(
      "viewer-inspect-compose-library",
      "Viewer: Inspect's Compose tree with library composables",
    )
    page.click("#sim-inspect-lib")
    runtime.answers.remove("composition")

    // Inspect's Layout: the daemon's layout inspector, each layout's size, modifiers and tokens.
    runtime.answers["data"] = Json.parseToJsonElement(LAYOUT)
    page.click("#sim-inspect-layout-mode")
    await("#sim-inspect-tree .row:has-text(\"Card\") .chip")
    page.click("#sim-inspect-tree .row:has-text(\"Card\")")
    await(".device.live.phone .screen .hl.sel")
    shot("viewer-inspect-layout", "Viewer: Inspect's Layout, a card's size, modifiers and tokens")
    // A distribution without the extractors says so, rather than that the screen is empty.
    runtime.answers["data"] =
      Json.parseToJsonElement(
        """{"kinds":[],"reason":"no extractor jars (lib-extractors/, or -Dcomposeai.cli.libExtractorsDir)"}""",
      )
    page.click("#sim-inspect-refresh")
    await("#sim-inspect-tree .empty:has-text(\"extractors\")")
    shot("viewer-inspect-layout-unavailable", "Viewer: Inspect's Layout without the extractor jars")

    // Inspect's Recompose: what recomposed while recording, the screen coloured by it.
    runtime.answers["data"] =
      Json.parseToJsonElement(
        """{"kind":"compose/recomposition","schemaVersion":2,"roots":[{"name":"AndroidComposeView","bounds":[0,0,540,960]}]}""",
      )
    page.click("#sim-inspect-heat-mode")
    await("#sim-inspect-tree .empty:has-text(\"Record\")")
    shot("viewer-inspect-recompose-idle", "Viewer: Inspect's Recompose before recording")
    runtime.answers["data"] = Json.parseToJsonElement(RECOMPOSITION)
    page.click("#sim-inspect-refresh")
    await(".device.live.phone .screen .heat")
    page.click("#sim-inspect-tree .row:has-text(\"TaskCard\")")
    await(".device.live.phone .screen .hl.sel")
    shot("viewer-inspect-recompose", "Viewer: Inspect's Recompose, a heat map of what recomposed")
    page.click("#sim-inspect-views")
    runtime.answers.remove("data")

    // Inspect's Theme: the Material theme on screen (colours, type, shapes) and the fonts in use.
    runtime.answers["theme"] = Json.parseToJsonElement(THEME)
    page.click("#sim-inspect-theme-mode")
    await("#sim-inspect-theme .swatch")
    shot("viewer-inspect-theme", "Viewer: Inspect's Theme, the Material 3 colours, type and shapes")
    page.evaluate("document.querySelector('#sim-inspect-theme .fonts').scrollIntoView()")
    page.waitForTimeout(200.0)
    shot("viewer-inspect-theme-fonts", "Viewer: Inspect's Theme, the shapes and the fonts in use")
    page.click("#sim-inspect-views")
    runtime.answers.remove("theme")

    // App: the operator's tools for the app's lifecycle and the device's state.
    page.click("#sim-tab-app")
    await("#sim-app section")
    shot("viewer-app", "Viewer: App tools: links, lifecycle, permissions, network, locale")
    // A watch's network: its three radios, and what it picked with no phone and Wi-Fi off.
    runtime.answers["network"] =
      Json.parseToJsonElement(
        """{"mode":"wear","airplane":false,"wifi":false,"bluetooth":true,"mobile":"auto","wifiWhenCharging":false,"metered":false,"default":"cellular"}""",
      )
    page.selectOption("#sim-app-device", "watch")
    await("#sim-app .note:has-text(\"Connected by: LTE\")")
    page.evaluate(
      "[...document.querySelectorAll('#sim-app h3')].find((h) => h.textContent === 'Network').scrollIntoView()",
    )
    page.waitForTimeout(200.0)
    shot("viewer-app-watch-network", "Viewer: App tools, a watch's Bluetooth, Wi-Fi and LTE")
    runtime.answers.remove("network")

    // Storage: the app's preferences, edited in place, and a database's rows. One answer serves
    // each command's list and its read.
    runtime.answers["prefs"] = Json.parseToJsonElement(PREFS)
    runtime.answers["db"] = Json.parseToJsonElement(DATABASES)
    page.click("#sim-tab-storage")
    page.click("#sim-storage-refresh")
    await("#sim-storage input[aria-label=\"onboarding_done\"]")
    shot(
      "viewer-storage-prefs",
      "Viewer: Storage, the app's SharedPreferences, each value editable",
    )
    page.selectOption("#sim-storage-store", "db:todo.db")
    await("#sim-storage td:has-text(\"Call the bank\")")
    shot("viewer-storage-db", "Viewer: Storage, a Room database's table and its rows")
    // A React Native app: its MMKV stores too, read-only, as only such an app is offered them.
    runtime.answers["prefs"] = Json.parseToJsonElement(PREFS_REACT_NATIVE)
    page.click("#sim-storage-refresh")
    // An option is never visible, only there.
    page.waitForSelector(
      "#sim-storage-store option[value=\"mmkv:mmkv.default\"]",
      Page.WaitForSelectorOptions().setState(WaitForSelectorState.ATTACHED).setTimeout(15_000.0),
    )
    page.selectOption("#sim-storage-store", "mmkv:mmkv.default")
    await("#sim-storage td:has-text(\"Ada Lovelace\")")
    shot("viewer-storage-mmkv", "Viewer: Storage, a React Native app's MMKV store, read-only")
    runtime.answers.remove("prefs")
    runtime.answers.remove("db")

    // The menus: the screen's right-click menu, a device's own, and the capture menu.
    page.click(
      ".device.live.phone .screen",
      Page.ClickOptions()
        .setButton(com.microsoft.playwright.options.MouseButton.RIGHT)
        .setPosition(120.0, 200.0),
    )
    await("#sim-menu button")
    shot("viewer-context-menu", "Viewer: the phone screen's right-click menu")
    page.keyboard().press("Escape")
    page.click(".device.live.phone .dev-more")
    await("#sim-menu button")
    shot("viewer-device-menu", "Viewer: the phone's own menu: screenshot, shade, theme, font size")
    page.keyboard().press("Escape")
    page.click("#sim-capture-more")
    await("#sim-capture-menu button")
    shot("viewer-capture-menu", "Viewer: the capture menu")
    page.click("#sim-capture-more")

    // Alt held over the screen: the two fingers a drag would put down, then the pair down.
    page.hover(".device.live.phone .screen", Page.HoverOptions().setPosition(90.0, 180.0))
    page.keyboard().down("Alt")
    await(".screen .finger")
    shot("viewer-two-fingers", "Viewer: Alt held, where a drag will put its two fingers")
    page.mouse().down()
    await(".screen .finger.down")
    shot("viewer-two-fingers-down", "Viewer: the two fingers down, pinching")
    page.mouse().up()
    page.keyboard().up("Alt")

    // The command palette and the shortcuts sheet.
    page.click(".device.live.phone .screen", Page.ClickOptions().setPosition(5.0, 5.0))
    page.keyboard().press("Control+KeyK")
    await("#sim-palette-list li")
    page.keyboard().type("rot")
    shot("viewer-palette", "Viewer: the command palette, filtered")
    page.keyboard().press("Escape")
    page.keyboard().press("Control+/")
    await("#sim-keys table")
    shot("viewer-shortcuts", "Viewer: the keyboard and mouse sheet")
    page.keyboard().press("Escape")
    // Continue on the desktop: stream the server's session, or resume it there.
    page.click("#sim-desktop")
    await("#sim-handoff .choice")
    shot("viewer-handoff", "Viewer: continue on the desktop, streamed or resumed there")
    page.keyboard().press("Escape")
    // Shared with an agent: the link, the agent here, and where it tapped.
    page.click("#sim-agent")
    await("#sim-share-link")
    page.evaluate(
      """() => new Promise((resolve) => {
        const [id, token] = document.getElementById('sim-share-link').textContent.split('#')[1].split('.');
        const ws = window.agent = new WebSocket('ws://' + location.host + '/api/simulator/v1/sessions/' + id + '/ws?secret=' + token);
        ws.onopen = () => { ws.send(JSON.stringify({ type: 'hello', name: 'Claude' })); resolve(); };
      })""",
    )
    await("#sim-share-who:has-text(\"Here now: Claude\")")
    // The link's own characters differ each time.
    page.evaluate(
      "() => { document.getElementById('sim-share-link').textContent = " +
        "'https://sim.coo.ee/agent#4fZ0m1xQ.pN7wRr2vKc9TqYbL8sJd3hUe'; }",
    )
    shot("viewer-share", "Viewer: a session shared with an agent, which is here")
    page.keyboard().press("Escape")
    page.waitForSelector(
      "#sim-toast",
      Page.WaitForSelectorOptions().setState(WaitForSelectorState.HIDDEN),
    )
    // Its mark stays for the picture, as it is before it fades.
    page.addStyleTag(
      Page.AddStyleTagOptions().setContent(".agent-mark{animation:none!important}"),
    )
    page.evaluate(
      "() => window.agent.send(JSON.stringify({ type: 'command', id: 1, cmd: 'tap', x: 270, y: 480 }))",
    )
    await(".agent-mark.tap")
    shot("viewer-agent-tap", "Viewer: where an agent sharing the session tapped")
    page.evaluate("() => window.agent.close()")
    controls.close()
    runtime.answers.remove("controls")

    // A phone app with AI glasses connected: the glasses' display beside the phone, its touchpad
    // under it.
    runtime.answers["info"] =
      Json.parseToJsonElement(
        """{"round":false,"width":540,"height":960,"package":"com.example.phone","displays":[
             {"id":0,"name":"Built-in screen","width":540,"height":960},
             {"id":1,"name":"ProjectionDisplay","width":450,"height":394}]}""",
      )
    runtime.displayScreens = { _, display -> if (display == 1) glasses() else null }
    val withGlasses = browser.newContext(contextOptions())
    page = withGlasses.newPage()
    watch(page)
    page.navigate("$base/simulator/demo?mode=phone")
    await(".device.pending.phone button.go")
    page.click(".device.pending.phone button.go")
    await(".device.live.beside.glasses canvas")
    page.waitForFunction(
      "() => [...document.querySelectorAll('.device.live .wait')].every((w) => w.hidden)",
      null,
      Page.WaitForFunctionOptions().setTimeout(15_000.0),
    )
    shot("viewer-glasses", "Viewer: a phone app's AI glasses beside the phone, with their touchpad")
    runtime.commands.clear()
    page.click(".device.live.beside.glasses .strokes button[title^=\"Swipe forward\"]")
    val strokeBy = System.currentTimeMillis() + 5_000
    fun strokes() =
      runtime.commands.filter { (it.command["cmd"] as? JsonPrimitive)?.content == "touchpad" }
    while (strokes().isEmpty() && System.currentTimeMillis() < strokeBy) Thread.sleep(50)
    assertEquals(
      JsonPrimitive(1),
      strokes().firstOrNull()?.command?.get("display"),
      "the glasses' stroke did not name their display",
    )
    withGlasses.close()
    runtime.answers.remove("info")
    runtime.displayScreens = null

    // The person's own camera: asked when the app opens one, then (the browser's permission
    // granted) its frames sent while the app streams, and stopped when it closes.
    val camera = browser.newContext(contextOptions().setPermissions(listOf("camera")))
    page = camera.newPage()
    watch(page)
    page.navigate("$base/simulator/demo?mode=phone")
    await(".device.pending.phone button.go")
    page.click(".device.pending.phone button.go")
    await(".device.live.phone")
    fun cameraEvent(state: String) =
      runtime.processes
        .last()
        .emit(
          SimulatorDevice.PHONE,
          buildJsonObject {
            put("event", "camera")
            put("state", state)
            if (state == "open") {
              put("camera", "0")
              put("facing", "back")
            }
          },
        )
    cameraEvent("open")
    await("#sim-camera-mine")
    shot("viewer-camera-ask", "Viewer: the app opened a camera; the person is asked")
    page.click("#sim-camera-mine")
    await("#sim-camera.live")
    shot("viewer-camera-live", "Viewer: the person's own camera, sent to the app")
    fun cameraCommands() =
      runtime.commands.filter { (it.command["cmd"] as? JsonPrimitive)?.content == "camera" }
    val deadline = System.currentTimeMillis() + 10_000
    while (
      cameraCommands().none { "frame" in it.command } && System.currentTimeMillis() < deadline
    ) {
      Thread.sleep(100)
    }
    assertTrue(cameraCommands().any { "frame" in it.command }, "no camera frame reached the device")
    cameraEvent("closed")
    page.waitForSelector(
      "#sim-camera",
      Page.WaitForSelectorOptions().setState(WaitForSelectorState.HIDDEN).setTimeout(5_000.0),
    )
    while (
      cameraCommands().none { "live" in it.command } && System.currentTimeMillis() < deadline
    ) {
      Thread.sleep(100)
    }
    assertEquals(
      JsonPrimitive(false),
      cameraCommands().last().command["live"],
      "the device was not told the camera stopped",
    )
    camera.close()

    // The person's own microphone, the same way: asked, then its sound sent while the app records.
    val microphone = browser.newContext(contextOptions().setPermissions(listOf("microphone")))
    page = microphone.newPage()
    watch(page)
    page.navigate("$base/simulator/demo?mode=phone")
    await(".device.pending.phone button.go")
    page.click(".device.pending.phone button.go")
    await(".device.live.phone")
    fun micEvent(state: String) =
      runtime.processes
        .last()
        .emit(
          SimulatorDevice.PHONE,
          buildJsonObject {
            put("event", "microphone")
            put("state", state)
          },
        )
    micEvent("open")
    await("#sim-mic-mine")
    shot("viewer-microphone-ask", "Viewer: the app started recording; the person is asked")
    page.click("#sim-mic-mine")
    await("#sim-mic.live")
    shot("viewer-microphone-live", "Viewer: the person's own microphone, sent to the app")
    fun micCommands() =
      runtime.commands.filter { (it.command["cmd"] as? JsonPrimitive)?.content == "microphone" }
    val heardBy = System.currentTimeMillis() + 10_000
    while (micCommands().none { "samples" in it.command } && System.currentTimeMillis() < heardBy) {
      Thread.sleep(100)
    }
    assertTrue(
      micCommands().any { "samples" in it.command },
      "no microphone sound reached the device",
    )
    micEvent("closed")
    page.waitForSelector(
      "#sim-mic",
      Page.WaitForSelectorOptions().setState(WaitForSelectorState.HIDDEN).setTimeout(5_000.0),
    )
    while (micCommands().none { "live" in it.command } && System.currentTimeMillis() < heardBy) {
      Thread.sleep(100)
    }
    assertEquals(
      JsonPrimitive(false),
      micCommands().last().command["live"],
      "the device was not told the microphone stopped",
    )
    microphone.close()

    // An app that asks about hosts: its first connection to one off its list asks the operator,
    // whose answer goes to the session as `hosts`.
    val hostAsk = browser.newContext(contextOptions())
    page = hostAsk.newPage()
    watch(page)
    page.navigate("$base/simulator/demo?mode=phone")
    await(".device.pending.phone button.go")
    page.click(".device.pending.phone button.go")
    await(".device.live.phone")
    for (host in listOf("api.example.com", "ads.example.net")) {
      runtime.processes
        .last()
        .emit(
          SimulatorDevice.PHONE,
          buildJsonObject {
            put("event", SimulatorHostApprovals.EVENT)
            put("host", host)
            put("port", 443)
          },
        )
    }
    await("#sim-hosts-allow")
    shot("viewer-host-ask", "Viewer: the app reached a host off its list; the operator is asked")
    page.click("#sim-hosts-allow")
    fun hostCommands() =
      runtime.commands.filter {
        (it.command["cmd"] as? JsonPrimitive)?.content == SimulatorHostApprovals.COMMAND
      }
    val answeredBy = System.currentTimeMillis() + 5_000
    while (
      hostCommands().none { "allow" in it.command } && System.currentTimeMillis() < answeredBy
    ) {
      Thread.sleep(50)
    }
    assertEquals(
      JsonPrimitive("api.example.com"),
      hostCommands().firstOrNull { "allow" in it.command }?.command?.get("allow"),
      "the operator's answer did not reach the session",
    )
    page.click("#sim-hosts-block")
    page.waitForSelector(
      "#sim-hosts",
      Page.WaitForSelectorOptions().setState(WaitForSelectorState.HIDDEN).setTimeout(5_000.0),
    )
    // Reloaded while a host still waits: the page asks the session, and asks the operator again.
    runtime.answers[SimulatorHostApprovals.COMMAND] =
      Json.parseToJsonElement(
        """{"waitMs":30000,"hosts":{"cdn.example.org":{"state":"pending","port":443},
             "api.example.com":{"state":"granted","by":"operator"}}}""",
      )
    page.reload()
    page.waitForFunction(
      "() => (document.getElementById('sim-hosts-text') || {}).textContent.includes('cdn.example.org')",
      null,
      Page.WaitForFunctionOptions().setTimeout(15_000.0),
    )
    runtime.answers.remove(SimulatorHostApprovals.COMMAND)
    hostAsk.close()

    // The version menu of an app with published builds: a pull request's, and a branch's lasting
    // builds, each in two variants. Late, as the app's repository puts its builds on the index.
    builds.putProject(
      "example",
      "demo",
      SimulatorProjectConfig(
        repositoryId = 1,
        ownerId = 1,
        branches = listOf("main"),
        viewers = "link",
        allowPublicLinks = true,
      ),
    )
    val project = builds.getProject("example", "demo")!!
    for ((n, line) in
      listOf(
          Triple(12, null, null),
          Triple(12, null, "sduiDebug"),
          Triple(null, "main", null),
          Triple(null, "main", "sduiDebug"),
        )
        .withIndex()) {
      val (pr, branch, variant) = line
      val created =
        builds.createBuild(
          project,
          pr = pr,
          headSha = "${n + 1}".repeat(7) + "0".repeat(33),
          publisher = "octocat",
          runUrl = null,
          requestedVisibility = "link",
          body = SimulatorFixtures.phoneApk().inputStream(),
          branch = branch,
          variant = variant,
          prTitle = pr?.let { "Add a loud banner for trying out simulator PR builds" },
        )
      assertTrue(created is SimulatorBuildRegistry.CreateResult.Ok, "$created")
    }
    // The PR's first build published again at the same commit, half an hour ago: it replaces the
    // first, which the menu no longer lists, and which ends in another half hour.
    buildsNow = FIXED_TIME - 30 * 60_000L
    val republished =
      builds.createBuild(
        project,
        pr = 12,
        headSha = "1".repeat(7) + "0".repeat(33),
        publisher = "octocat",
        runUrl = "https://github.com/example/demo/actions/runs/42",
        requestedVisibility = "link",
        body = SimulatorFixtures.phoneApk().inputStream(),
        prTitle = "Add a loud banner for trying out simulator PR builds",
      )
    assertIs<SimulatorBuildRegistry.CreateResult.Ok>(republished)
    buildsNow = FIXED_TIME
    registry.putConfig("demo", SimulatorAppConfig(label = "Demo", repository = "example/demo"))
    page = browser.newContext(contextOptions()).newPage()
    watch(page)
    page.navigate("$base/simulator/demo")
    await("#sim-version-wrap:not([hidden])")
    // A select's list is the browser's own, not the page's: drawn open as a list box instead.
    page.evaluate(
      "() => { const s = document.getElementById('sim-version'); s.size = s.options.length + s.querySelectorAll('optgroup').length }",
    )
    shot(
      "viewer-version-builds",
      "Viewer: the version menu, a pull request's and a branch's builds",
    )

    // An imported app's releases, and a pull request with a build of an older commit: the menu has
    // the newest of each, by day and commit, until more are asked for.
    val tags =
      listOf("20260101-c6630be", "20251213-3a87b66", "20251212-d768c2b").map {
        "sim-imported-$it-606cf68"
      }
    for (tag in tags) {
      registry.installApk("imported", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk(), tag)
    }
    registry.selectVersion("imported", tags.first())
    registry.putConfig(
      "imported",
      SimulatorAppConfig(label = "Imported", repository = "example/demo", backend = "aglose"),
    )
    buildsNow = FIXED_TIME - 20 * 60_000L
    val newer =
      builds.createBuild(
        project,
        pr = 12,
        headSha = "5".repeat(7) + "0".repeat(33),
        publisher = "octocat",
        runUrl = null,
        requestedVisibility = "link",
        body = SimulatorFixtures.phoneApk().inputStream(),
        prTitle = "Add a loud banner for trying out simulator PR builds",
      )
    assertIs<SimulatorBuildRegistry.CreateResult.Ok>(newer)
    buildsNow = FIXED_TIME
    runtime.others = listOf(aglose)
    page = browser.newContext(contextOptions()).newPage()
    watch(page)
    page.navigate("$base/simulator/imported")
    await("#sim-version-wrap:not([hidden])")
    await("#sim-backend-wrap:not([hidden])")
    fun versionLabels() = page.locator("#sim-version option").allTextContents()
    val openList =
      "() => { const s = document.getElementById('sim-version'); s.size = s.options.length + s.querySelectorAll('optgroup').length }"
    assertEquals("1 Jan · c6630be (latest)", versionLabels().first())
    assertEquals(tags.first(), page.locator("#sim-version").getAttribute("title"))
    assertFalse(versionLabels().any { "3a87b66" in it || "1111111" in it }, "${versionLabels()}")
    assertTrue(versionLabels().any { "5555555" in it }, "${versionLabels()}")
    shot("viewer-menus", "Viewer: the app version and engine menus, before it starts")
    page.evaluate(openList)
    shot("viewer-version-latest", "Viewer: the version menu, the latest of each branch only")
    page.click("#sim-version-more")
    assertEquals("13 Dec 2025 · 3a87b66", versionLabels()[1])
    assertTrue(versionLabels().any { "1111111" in it }, "${versionLabels()}")
    page.evaluate(openList)
    shot("viewer-version-more", "Viewer: the version menu, older builds asked for")
    // An older release that the address asks for is listed, and stays chosen.
    page.navigate("$base/simulator/imported?version=${tags[1]}")
    await("#sim-version-wrap:not([hidden])")
    assertEquals(tags[1], page.locator("#sim-version").inputValue())
    page.click("#sim-version-more")
    page.click("#sim-version-more")
    assertEquals(tags[1], page.locator("#sim-version").inputValue())
    // Running, the page names the engine, whoever chose it.
    for ((asked, name) in listOf("" to "apksim", "simulator" to "android-simulator")) {
      page.navigate("$base/simulator/imported?backend=$asked")
      await(".device.pending.phone button.go")
      page.click(".device.pending.phone button.go")
      await(".device.pending.phone .status")
      ready(SimulatorDevice.PHONE)
      await(".device.live.phone")
      await("#sim-engine:has-text(\"Engine: $name\")")
      page.waitForTimeout(500.0)
      shot("viewer-live-engine-$name", "Viewer: a session running on $name, which it says")
      page.click("#sim-stop")
      await("#sim-backend-wrap:not([hidden])")
      assertTrue(page.locator("#sim-engine").isHidden)
    }
    runtime.others = emptyList()

    // A pull request build's own page: the PR's title and links, the commit, who published it.
    page = browser.newContext(contextOptions()).newPage()
    watch(page)
    page.navigate("$base/b/${republished.build.buildId}")
    await(".build-info")
    shot("viewer-build-pr", "Viewer: a pull request build, its PR, commit and workflow run")

    // The build the republish replaced, in its last hour: still its app's menu, marked replaced.
    val replaced =
      builds.listLiveBuilds().first {
        it.pr == 12 && it.variant == null && it.buildId != republished.build.buildId
      }
    page.navigate("$base/b/${replaced.buildId}")
    await("#sim-version-wrap:not([hidden])")
    page.evaluate(
      "() => { const s = document.getElementById('sim-version'); s.size = s.options.length + s.querySelectorAll('optgroup').length }",
    )
    shot("viewer-build-replaced", "Viewer: a replaced build's page, its app's versions offered")

    // The index on a touch screen, where nothing hovers: the play buttons stay on show.
    page = browser.newContext(contextOptions().setHasTouch(true).setIsMobile(true)).newPage()
    watch(page)
    page.navigate("$base/")
    await("text=Demo")
    shot("index-touch", "Index: a touch screen, each device's play button always on show")
    // And a click there starts what it says: the phone alone, or the phone and its watch.
    for ((mode, devices) in
      listOf("phone" to listOf("phone"), "paired" to listOf("phone", "watch"))) {
      page = browser.newContext(contextOptions()).newPage()
      watch(page)
      page.navigate("$base/")
      val before = runtime.processes.size
      page.click(".tile[data-app=\"demo\"] a.run[data-mode=\"$mode\"]")
      await("#sim-stop:not([hidden])")
      devices.forEach { await(".device.$it:not(.pending)") }
      assertEquals(devices.size, page.locator(".device").count(), "$mode starts only $devices")
      assertEquals(before + 1, runtime.processes.size, "one click, one session")
    }

    // Shift starts one device, in this window and not a new one: the watch without its phone, and
    // the phone as ever.
    for (device in listOf("watch", "phone")) {
      val shifted = browser.newContext(contextOptions())
      page = shifted.newPage()
      watch(page)
      page.navigate("$base/")
      page.click(
        ".tile[data-app=\"demo\"] a.run[data-mode=\"${if (device == "watch") "paired" else "phone"}\"]",
        Page.ClickOptions()
          .setModifiers(listOf(com.microsoft.playwright.options.KeyboardModifier.SHIFT)),
      )
      await("#sim-stop:not([hidden])")
      await(".device.$device:not(.pending)")
      assertEquals(1, page.locator(".device").count(), "Shift starts only the $device")
      assertEquals(1, shifted.pages().size, "in this window")
    }

    // Last, as it changes the app's config: an embed anyone may start, seen by a visitor who is
    // neither signed in nor the operator, its phone switched to a foldable before it starts.
    registry.putConfig(
      "demo",
      SimulatorAppConfig(
        label = "Demo",
        embed =
          SimulatorEmbedPolicy(
            enabled = true,
            anonymous = true,
            origins = listOf("https://docs.example.com"),
          ),
      ),
    )
    page =
      browser
        .newContext(
          Browser.NewContextOptions()
            .setViewportSize(1100, 820)
            .setDeviceScaleFactor(2.0)
            .setReducedMotion(com.microsoft.playwright.options.ReducedMotion.REDUCE),
        )
        .newPage()
    watch(page)
    page.navigate("$base/simulator/embed/demo")
    await(".device.pending.phone button.go")
    page.selectOption(".device.pending.phone select[aria-label=\"Phone display\"]", "foldable")
    shot("embed-start-foldable", "Embed: an anonymous embed's phone switched to a foldable")

    // A branch's lasting link, for the same visitor: asked to sign in first. Its status is the
    // answer, which the browser reports as an error, so it is checked here rather than watched.
    page = page.context().newPage()
    page.navigate("$base${SimTokenAuth.START_PATH}")
    shot("sign-in-token", "Self-hosted sign-in: the shared token asked for")
    page.fill("#sim-token", "wrong")
    page.click("#sim-token-form button")
    await("#sim-token-message")
    shot("sign-in-token-wrong", "Self-hosted sign-in: another token, and the message that says so")
    assertEquals(401, page.navigate("$base/p/example/app/main?variant=sduiDebug")?.status())
    await("a.button.primary")
    shot("branch-link-sign-in", "Branch link: a visitor is asked to sign in")
    // A signed-in member, not the operator: the App tab has the watch's network, not the phone's.
    registry.putConfig(
      "demo",
      SimulatorAppConfig(label = "Demo", access = "signed-in", network = "wifi"),
    )
    runtime.answers["network"] =
      Json.parseToJsonElement(
        """{"mode":"wear","airplane":false,"wifi":true,"bluetooth":true,"mobile":"none","wifiWhenCharging":false,"metered":false,"default":"wifi"}""",
      )
    val visit = page
    val member =
      browser.newContext(
        contextOptions().setExtraHTTPHeaders(mapOf(MEMBER_HEADER to "github:member")),
      )
    page = member.newPage()
    watch(page)
    page.navigate("$base/simulator/demo?mode=paired")
    await(".device.pending.watch button.go")
    page.click(".device.pending.watch button.go")
    await(".device.live.watch")
    ready(SimulatorDevice.WATCH)
    // The tools panel starts closed for a new visitor.
    page.keyboard().press("Alt+KeyB")
    page.click("#sim-tab-app")
    await("#sim-app .note:has-text(\"Connected by: Wi\")")
    page.waitForTimeout(500.0)
    shot("viewer-member-watch-network", "Viewer: a signed-in member's App tab, the watch's network")
    page.click("#sim-app button:has-text(\"Bluetooth\")")
    await("#sim-app .result:has-text(\"Bluetooth off\")")
    val switched =
      runtime.commands.last { (it.command["cmd"] as? JsonPrimitive)?.content == "network" }
    assertEquals(SimulatorDevice.WATCH, switched.device)
    assertEquals(JsonPrimitive(false), switched.command["bluetooth"])
    // The member lets somebody watch: the link, the page it opens, and who the member then sees.
    page.click(".device.pending.phone button.go")
    ready(SimulatorDevice.PHONE)
    await(".device.live.phone")
    page.keyboard().press("Alt+KeyB")
    page.click("#sim-watch")
    await("#sim-watching-link")
    val link = page.innerText("#sim-watching-link").substringAfter("/watch")
    val sharer = page
    val visitor =
      browser.newContext(
        contextOptions().setExtraHTTPHeaders(emptyMap()),
      )
    page = visitor.newPage()
    watch(page)
    page.navigate("$base/watch$link")
    page.addStyleTag(
      Page.AddStyleTagOptions().setContent(".agent-mark{animation:none!important}"),
    )
    page.waitForFunction(
      "() => document.querySelectorAll('.wait[hidden]').length === 2",
    )
    val watched = page
    page = sharer
    await("#sim-watching-who:has-text(\"Watching now: 1 not signed in\")")
    page.evaluate(
      "() => { document.getElementById('sim-watching-link').textContent = " +
        "'https://sim.coo.ee/watch#4fZ0m1xQ.pN7wRr2vKc9TqYbL8sJd3hUe'; }",
    )
    page.waitForSelector(
      "#sim-toast",
      Page.WaitForSelectorOptions().setState(WaitForSelectorState.HIDDEN),
    )
    shot("viewer-watch-link", "Viewer: a view-only link, and who is watching")
    page.keyboard().press("Escape")
    page.click(".device.live.phone .screen", Page.ClickOptions().setPosition(120.0, 260.0))
    page = watched
    await(".agent-mark.tap")
    shot("watch-page", "View-only page: a shared phone and watch, and where its owner tapped")
    page = sharer
    page.click("#sim-watch")
    await("#sim-watching button:has-text(\"Stop sharing\")")
    page.click("#sim-watching button:has-text(\"Stop sharing\")")
    page = watched
    await("#watch-message:has-text(\"stopped sharing\")")
    shot("watch-page-stopped", "View-only page: its owner stopped sharing")
    visitor.close()
    page = sharer
    keptData(page, base, ::shot, ::await, ::ready)
    member.close()
    runtime.answers.remove("network")
    registry.putConfig("demo", SimulatorAppConfig(label = "Demo"))
    page = visit
    // What `remote adb` opens: nobody named, then asked, then the app's adb gone under the page,
    // then allowed, which takes a code to the command line's port.
    page = page.context().newPage()
    val challenge = SimGithubAuth.challengeOf("v".repeat(43))
    val callback = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(0), 0)
    var code: String? = null
    callback.createContext("/callback") {
      code = it.requestURI.rawQuery.substringAfter("code=")
      it.sendResponseHeaders(204, -1)
      it.close()
    }
    callback.start()
    try {
      val approval =
        "$base$SIMULATOR_ADB_APPROVAL_PATH?app=demo&port=${callback.address.port}" +
          "&challenge=$challenge"
      assertEquals(403, page.navigate(approval)?.status())
      shot("adb-refused", "adb: an account the app's config does not name")
      val config = SimulatorAppConfig(label = "Demo", adb = true, adbUsers = listOf("octocat"))
      registry.putConfig("demo", config)
      assertEquals(200, page.navigate(approval)?.status())
      shot("adb-allow", "adb: one session asked for by `remote adb`, to allow or not")
      registry.putConfig("demo", config.copy(adb = false))
      page.click("#sim-adb-allow")
      await("#sim-adb-message")
      shot("adb-allow-refused", "adb: allowed after the app's adb was turned off")
      registry.putConfig("demo", config)
      page.waitForResponse({ "/auth/adb" in it.url() }) { page.click("#sim-adb-allow") }
      val deadline = System.nanoTime() + 10_000_000_000
      while (code == null && System.nanoTime() < deadline) page.waitForTimeout(50.0)
      assertEquals(43, code?.length, "the command line got its code")
    } finally {
      callback.stop(0)
    }
    // And for the operator, a branch nothing has been published from.
    page = browser.newContext(contextOptions()).newPage()
    assertEquals(404, page.navigate("$base/p/example/app/main")?.status())
    await("p.message")
    shot("branch-link-no-build", "Branch link: no build of the branch to run")
  }

  /** A member keeps an app's data from one session to the next, then deletes it. */
  private fun keptData(
    page: Page,
    base: String,
    shot: (String, String) -> Unit,
    await: (String) -> Unit,
    ready: (SimulatorDevice) -> Unit,
  ) {
    runtime.answers["exportData"] = Json.parseToJsonElement("""{"zip":"c2lnbmVkIGlu"}""")
    fun run() {
      page.click(".device.pending.phone button.go")
      await(".device.live.phone")
      ready(SimulatorDevice.PHONE)
      await("#sim-live")
      page.waitForTimeout(500.0)
    }
    page.navigate("$base/simulator/demo")
    await("#sim-keep")
    shot("viewer-keep-offered", "Viewer: a signed-in member may keep the app's data")
    page.check("#sim-keep")
    run()
    page.click("#sim-stop")
    await("#sim-message:has-text(\"is kept for your next one\")")
    shot("viewer-keep-kept", "Viewer: the session ended, its app data kept, with Forget beside it")
    // The choice is this browser's from then on.
    page.navigate("$base/simulator/demo")
    await("#sim-forget")
    run()
    await("#sim-toast:has-text(\"Started from the app data kept\")")
    shot("viewer-keep-restored", "Viewer: the next session started from the app data kept")
    runtime.failing["exportData"] = "the app data is over 10 MB"
    page.click("#sim-stop")
    await("#sim-message:has-text(\"over 10 MB\")")
    shot("viewer-keep-failed", "Viewer: the session ended and its app data could not be kept")
    runtime.failing.remove("exportData")
    page.click("#sim-forget")
    await("#sim-message:has-text(\"Deleted the app data\")")
    shot("viewer-keep-forgotten", "Viewer: the kept app data deleted")
    runtime.answers.remove("exportData")
  }

  private fun frame(device: SimulatorDevice, png: ByteArray): SimulatorSessions.Frame {
    val image = ImageIO.read(png.inputStream())
    return SimulatorSessions.Frame(
      device,
      seq = 1,
      pngBase64 = Base64.getEncoder().encodeToString(png),
      widthPx = image.width,
      heightPx = image.height,
      digest = device.id,
      takenAtMillis = 0,
    )
  }

  /** The app's first screen on [device], as its startup shot; on [profile], at its shape. */
  private fun splash(device: SimulatorDevice, profile: SimulatorDeviceProfile? = null): ByteArray =
    draw(device, profile?.let { it.widthDp * 3 / 2 to it.heightDp * 3 / 2 }) { g, w, h ->
      g.color = ACCENT
      g.fillRect(0, 0, w, h)
      val r = minOf(w, h * 9 / 16) / 5
      g.color = Color.WHITE
      g.fill(Ellipse2D.Double(w / 2.0 - r, h / 2.0 - r * 1.4, 2.0 * r, 2.0 * r))
      g.font = Font(Font.SANS_SERIF, Font.BOLD, w / 12)
      centered(g, "Demo", w, (h / 2 + r * 1.2).toInt())
    }

  /** A landscape display's startup screen (a TV's): the app's colour and name. */
  private fun landscape(size: Pair<Int, Int>): ByteArray =
    draw(SimulatorDevice.TV, size) { g, w, h ->
      g.color = ACCENT
      g.fillRect(0, 0, w, h)
      g.color = Color.WHITE
      g.font = Font(Font.SANS_SERIF, Font.BOLD, h / 8)
      centered(g, "Living Room", w, h / 2 + h / 16)
    }

  /** The app running on [device]. */
  private fun screen(device: SimulatorDevice): ByteArray =
    draw(device) { g, w, h ->
      g.color = Color(0xF7, 0xF2, 0xFA)
      g.fillRect(0, 0, w, h)
      if (device == SimulatorDevice.WATCH) {
        g.color = Color(0x10, 0x10, 0x14)
        g.fillRect(0, 0, w, h)
        g.color = ACCENT
        g.stroke = BasicStroke(w / 30f)
        g.draw(Ellipse2D.Double(w * 0.08, h * 0.08, w * 0.84, h * 0.84))
        g.color = Color.WHITE
        g.font = Font(Font.SANS_SERIF, Font.BOLD, w / 6)
        centered(g, "10:09", w, h / 2)
        g.font = Font(Font.SANS_SERIF, Font.PLAIN, w / 16)
        centered(g, "4 tasks today", w, h / 2 + w / 8)
        return@draw
      }
      g.color = ACCENT
      g.fillRect(0, 0, w, h / 9)
      g.color = Color.WHITE
      g.font = Font(Font.SANS_SERIF, Font.BOLD, w / 16)
      g.drawString("Demo", w / 20, h / 15)
      g.font = Font(Font.SANS_SERIF, Font.PLAIN, w / 24)
      listOf("Buy milk", "Call the bank", "Book a table", "Water the plants").forEachIndexed { i, s
        ->
        val y = h / 9 + w / 20 + i * (w / 5)
        g.color = Color.WHITE
        g.fill(RoundRectangle2D.Double(w / 20.0, y.toDouble(), w * 0.9, w / 6.0, 24.0, 24.0))
        g.color = Color(0x1D, 0x1B, 0x20)
        g.drawString(s, w / 10, y + w / 10)
      }
      g.color = ACCENT
      g.fill(Ellipse2D.Double(w * 0.78, h * 0.86, w * 0.16, w * 0.16))
    }

  private fun draw(
    device: SimulatorDevice,
    size: Pair<Int, Int>? = null,
    paint: (java.awt.Graphics2D, Int, Int) -> Unit,
  ): ByteArray {
    val (w, h) = size ?: if (device == SimulatorDevice.WATCH) 454 to 454 else 540 to 960
    val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    paint(g, w, h)
    g.dispose()
    return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
  }

  /** A Glimmer app on the glasses: light on black, the focused card outlined. */
  private fun glasses(): ByteArray {
    val (w, h) = 450 to 394
    val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g.color = Color.BLACK
    g.fillRect(0, 0, w, h)
    g.color = Color.WHITE
    g.font = Font(Font.SANS_SERIF, Font.BOLD, 30)
    centered(g, "5.7°C  Clear", w, 92)
    listOf("Hourly", "This week").forEachIndexed { i, label ->
      val top = 140.0 + i * 96
      val card = RoundRectangle2D.Double(60.0, top, w - 120.0, 76.0, 38.0, 38.0)
      g.color = Color(0x22, 0x24, 0x2a)
      g.fill(card)
      if (i == 0) {
        g.color = Color.WHITE
        g.stroke = BasicStroke(4f)
        g.draw(card)
      }
      g.color = Color.WHITE
      g.font = Font(Font.SANS_SERIF, Font.PLAIN, 24)
      centered(g, label, w, (top + 46).toInt())
    }
    g.dispose()
    return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
  }

  private fun centered(g: java.awt.Graphics2D, text: String, w: Int, y: Int) {
    g.drawString(text, (w - g.fontMetrics.stringWidth(text)) / 2, y)
  }

  private companion object {
    const val TOKEN = "web-previews"

    /** Who is signed in, by the account it names; not the operator. */
    const val MEMBER_HEADER = "X-Preview-Member"
    const val FIXED_TIME = 1_767_225_600_000L // 2026-01-01T00:00:00Z
    val ACCENT = Color(0x67, 0x50, 0xA4)

    /**
     * The phone's control panels, as `controls` answers every op: the list, and a null document for
     * each, which the service writes from the panel's controls. The app uses Location only.
     */
    /** A `hierarchy` answer: the phone's list, at the fake screen's pixels (540×960). */
    const val HIERARCHY =
      """
      {"windows":[{"cls":"com.android.internal.policy.DecorView","bounds":[0,0,540,960],"children":[
        {"cls":"androidx.compose.ui.platform.ComposeView","bounds":[0,0,540,960],"children":[
          {"cls":"Text","text":"Demo","bounds":[27,40,140,80],"flags":["heading"]},
          {"cls":"LazyColumn","resourceId":"tasks","bounds":[27,133,513,640],"flags":["scrollable"],"children":[
            {"cls":"Card","text":"Buy milk","bounds":[27,133,513,223],"flags":["clickable"]},
            {"cls":"Card","text":"Call the bank","bounds":[27,241,513,331],"flags":["clickable"]},
            {"cls":"Card","text":"Book a table","bounds":[27,349,513,439],"flags":["clickable"]},
            {"cls":"Card","text":"Water the plants","bounds":[27,457,513,547],"flags":["clickable"]}]},
          {"cls":"FloatingActionButton","desc":"Add a task","bounds":[421,826,507,912],"flags":["clickable"]}]}]}]}
      """

    /** A `composition` answer, counting: the same screen's composables, library ones marked. */
    const val COMPOSITION =
      """
      {"counting":true,"countingSince":0,"named":true,"roots":[
        {"name":"ComposeView","view":true,"bounds":[0,0,540,960],"children":[
          {"name":"MaterialTheme","package":"androidx.compose.material3","lib":true,"file":"MaterialTheme.kt","bounds":[0,0,540,960],"count":1,"children":[
          {"name":"TasksScreen","package":"com.example.demo","file":"TasksScreen.kt","line":31,"bounds":[0,0,540,960],"count":1,"children":[
            {"name":"Scaffold","package":"androidx.compose.material3","lib":true,"file":"Scaffold.kt","bounds":[0,0,540,960],"count":2,"children":[
              {"name":"TopBar","package":"com.example.demo","file":"TasksScreen.kt","line":58,"bounds":[0,0,540,107],"count":1,"children":[
                {"name":"Text","package":"androidx.compose.material3","lib":true,"file":"Text.kt","bounds":[27,40,140,80],"count":1}]},
              {"name":"TaskList","package":"com.example.demo","file":"TaskList.kt","line":22,"bounds":[27,133,513,640],"count":3,"children":[
                {"name":"LazyColumn","package":"androidx.compose.foundation.lazy","lib":true,"file":"LazyDsl.kt","bounds":[27,133,513,640],"count":3,"children":[
                  {"name":"TaskRow","package":"com.example.demo","file":"TaskList.kt","line":41,"bounds":[27,133,513,223],"count":4,"children":[
                    {"name":"TaskCard","package":"com.example.demo","file":"TaskCard.kt","line":17,"bounds":[27,133,513,223],"count":9}]},
                  {"name":"TaskRow","package":"com.example.demo","file":"TaskList.kt","line":41,"bounds":[27,241,513,331],"count":4,"children":[
                    {"name":"TaskCard","package":"com.example.demo","file":"TaskCard.kt","line":17,"bounds":[27,241,513,331],"count":9}]},
                  {"name":"TaskRow","package":"com.example.demo","file":"TaskList.kt","line":41,"bounds":[27,349,513,439],"count":4,"children":[
                    {"name":"TaskCard","package":"com.example.demo","file":"TaskCard.kt","line":17,"bounds":[27,349,513,439],"count":9}]},
                  {"name":"TaskRow","package":"com.example.demo","file":"TaskList.kt","line":41,"bounds":[27,457,513,547],"count":4,"children":[
                    {"name":"TaskCard","package":"com.example.demo","file":"TaskCard.kt","line":17,"bounds":[27,457,513,547],"count":9}]}]}]},
              {"name":"AddTaskButton","package":"com.example.demo","file":"TasksScreen.kt","line":77,"bounds":[421,826,507,912],"count":1}]}]}]}]}]}
      """

    /**
     * A `data` answer for `layout/inspector`: the layouts of [COMPOSITION]'s screen, as
     * compose-preview-daemon's extractor reads them, with the tokens their modifiers resolve to.
     */
    const val LAYOUT =
      """
      {"kind":"layout/inspector","schemaVersion":19,"roots":[{"name":"AndroidComposeView","bounds":[0,0,540,960],"payload":{"root":
        {"nodeId":"1","component":"RootMeasurePolicy","bounds":{"left":0,"top":0,"right":540,"bottom":960},"size":{"width":540,"height":960},"children":[
        {"nodeId":"2","component":"BoxMeasurePolicy","displayName":"Scaffold","bounds":{"left":0,"top":0,"right":540,"bottom":960},"size":{"width":540,"height":960},
          "modifiers":[{"name":"BackgroundElement"}],"tokens":{"backgroundColor":"#FFFEF7FF","paintBox":{"left":0,"top":0,"right":540,"bottom":960}},"children":[
          {"nodeId":"3","component":"RowMeasurePolicy","displayName":"TopBar","bounds":{"left":0,"top":0,"right":540,"bottom":107},"size":{"width":540,"height":107},
            "modifiers":[{"name":"FillElement"},{"name":"PaddingElement"}],"tokens":{"padding":{"start":"18.0dp","top":"24.0dp","end":"18.0dp","bottom":"0.0dp"}},"children":[
            {"nodeId":"4","component":"EmptyMeasurePolicy","displayName":"Text","bounds":{"left":27,"top":40,"right":140,"bottom":80},"size":{"width":113,"height":40}}]},
          {"nodeId":"5","component":"LazyLayoutMeasurePolicy","displayName":"LazyColumn","bounds":{"left":27,"top":133,"right":513,"bottom":640},"size":{"width":486,"height":507},
            "modifiers":[{"name":"PaddingElement"}],"tokens":{"gap":"12.0dp","clipsContent":true},"children":[
            {"nodeId":"6","component":"ColumnMeasurePolicy","displayName":"Card","bounds":{"left":27,"top":133,"right":513,"bottom":223},"size":{"width":486,"height":90},
              "modifiers":[{"name":"ShadowGraphicsLayerElement"},{"name":"BackgroundElement"},{"name":"PaddingElement"}],
              "tokens":{"backgroundColor":"#FFF3EDF7","cornerRadius":"12.0dp","shape":"rounded","padding":{"start":"16.0dp","top":"12.0dp","end":"16.0dp","bottom":"12.0dp"},"clipsContent":true},"children":[
              {"nodeId":"7","component":"EmptyMeasurePolicy","displayName":"Text","bounds":{"left":51,"top":151,"right":250,"bottom":181},"size":{"width":199,"height":30}}]},
            {"nodeId":"8","component":"ColumnMeasurePolicy","displayName":"Card","bounds":{"left":27,"top":241,"right":513,"bottom":331},"size":{"width":486,"height":90},
              "tokens":{"backgroundColor":"#FFF3EDF7","cornerRadius":"12.0dp","shape":"rounded"},"children":[
              {"nodeId":"9","component":"EmptyMeasurePolicy","displayName":"Text","bounds":{"left":51,"top":259,"right":230,"bottom":289},"size":{"width":179,"height":30}}]},
            {"nodeId":"10","component":"ColumnMeasurePolicy","displayName":"Card","bounds":{"left":27,"top":349,"right":513,"bottom":439},"size":{"width":486,"height":90},
              "tokens":{"backgroundColor":"#FFF3EDF7","cornerRadius":"12.0dp","shape":"rounded"}}]},
          {"nodeId":"11","component":"BoxMeasurePolicy","displayName":"FloatingActionButton","bounds":{"left":421,"top":826,"right":507,"bottom":912},"size":{"width":86,"height":86},
            "tokens":{"backgroundColor":"#FFEADDFF","cornerRadius":"16.0dp","shape":"rounded"}}]}]}}}]}
      """

    /**
     * A `data` answer for `compose/recomposition` while recording: [COMPOSITION]'s screen after
     * ticking a task a few times, each scope with its count, why it recomposed and its bounds.
     */
    const val RECOMPOSITION =
      """
      {"kind":"compose/recomposition","schemaVersion":2,"recordingOn":true,"roots":[{"name":"AndroidComposeView","bounds":[0,0,540,960],"payload":{"mode":"recording","nodes":[
        {"nodeId":"a1","count":18,"reason":"STATE_READ","bounds":{"x":27,"y":133,"width":486,"height":90},"sourceFile":"TaskCard.kt","functionName":"TaskCard"},
        {"nodeId":"a2","count":18,"reason":"PARAMETER_CHANGE","bounds":{"x":51,"y":151,"width":199,"height":30},"sourceFile":"Text.kt","functionName":"Text"},
        {"nodeId":"a3","count":9,"reason":"BOTH","bounds":{"x":27,"y":241,"width":486,"height":90},"sourceFile":"TaskCard.kt","functionName":"TaskCard"},
        {"nodeId":"a4","count":6,"reason":"PARAMETER_CHANGE","bounds":{"x":27,"y":133,"width":486,"height":90},"sourceFile":"TaskList.kt"},
        {"nodeId":"a5","count":4,"reason":"STATE_READ","bounds":{"x":27,"y":133,"width":486,"height":507},"sourceFile":"TaskList.kt","functionName":"TaskList"},
        {"nodeId":"a6","count":2,"reason":"PARAMETER_CHANGE","bounds":{"x":27,"y":349,"width":486,"height":90},"sourceFile":"TaskCard.kt","functionName":"TaskCard"},
        {"nodeId":"a7","count":1,"reason":"STATE_READ","bounds":{"x":421,"y":826,"width":86,"height":86},"sourceFile":"TasksScreen.kt","functionName":"AddButton"}]}}]}
      """

    /**
     * A `theme` answer: Material 3's baseline scheme, as the adaptive sample reads, and its fonts.
     */
    const val THEME =
      """
      {"themes":[{"system":"material3","nodes":64,"bounds":[0,0,540,960],"consumers":[],"resolvedTokens":{
        "colorScheme":{
          "primary":"#FF6750A4","onPrimary":"#FFFFFFFF","primaryContainer":"#FFEADDFF","onPrimaryContainer":"#FF21005D",
          "inversePrimary":"#FFD0BCFF","primaryFixed":"#FFEADDFF","primaryFixedDim":"#FFD0BCFF","onPrimaryFixed":"#FF21005D",
          "onPrimaryFixedVariant":"#FF4F378B","secondary":"#FF625B71","onSecondary":"#FFFFFFFF","secondaryContainer":"#FFE8DEF8",
          "onSecondaryContainer":"#FF1D192B","secondaryFixed":"#FFE8DEF8","secondaryFixedDim":"#FFCCC2DC","onSecondaryFixed":"#FF1D192B",
          "onSecondaryFixedVariant":"#FF4A4458","tertiary":"#FF7D5260","onTertiary":"#FFFFFFFF","tertiaryContainer":"#FFFFD8E4",
          "onTertiaryContainer":"#FF31111D","tertiaryFixed":"#FFFFD8E4","tertiaryFixedDim":"#FFEFB8C8","onTertiaryFixed":"#FF31111D",
          "onTertiaryFixedVariant":"#FF633B48","background":"#FFFEF7FF","onBackground":"#FF1D1B20","surface":"#FFFEF7FF",
          "onSurface":"#FF1D1B20","surfaceVariant":"#FFE7E0EC","onSurfaceVariant":"#FF49454F","surfaceTint":"#FF6750A4",
          "inverseSurface":"#FF322F35","inverseOnSurface":"#FFF5EFF7","error":"#FFB3261E","onError":"#FFFFFFFF",
          "errorContainer":"#FFF9DEDC","onErrorContainer":"#FF410E0B","outline":"#FF79747E","outlineVariant":"#FFCAC4D0",
          "scrim":"#FF000000","surfaceBright":"#FFFEF7FF","surfaceDim":"#FFDED8E1","surfaceContainer":"#FFF3EDF7",
          "surfaceContainerHigh":"#FFECE6F0","surfaceContainerHighest":"#FFE6E0E9","surfaceContainerLow":"#FFF7F2FA","surfaceContainerLowest":"#FFFFFFFF"},
        "typography":{
          "displayLarge":{"fontFamily":"FontFamily.SansSerif","fontSize":57,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":64,"lineHeightUnit":"Sp","letterSpacing":-0.20000000298023224,"letterSpacingUnit":"Sp"},
          "displayMedium":{"fontFamily":"FontFamily.SansSerif","fontSize":45,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":52,"lineHeightUnit":"Sp","letterSpacing":0,"letterSpacingUnit":"Sp"},
          "displaySmall":{"fontFamily":"FontFamily.SansSerif","fontSize":36,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":44,"lineHeightUnit":"Sp","letterSpacing":0,"letterSpacingUnit":"Sp"},
          "headlineLarge":{"fontFamily":"FontFamily.SansSerif","fontSize":32,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":40,"lineHeightUnit":"Sp","letterSpacing":0,"letterSpacingUnit":"Sp"},
          "headlineMedium":{"fontFamily":"FontFamily.SansSerif","fontSize":28,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":36,"lineHeightUnit":"Sp","letterSpacing":0,"letterSpacingUnit":"Sp"},
          "headlineSmall":{"fontFamily":"FontFamily.SansSerif","fontSize":24,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":32,"lineHeightUnit":"Sp","letterSpacing":0,"letterSpacingUnit":"Sp"},
          "titleLarge":{"fontFamily":"FontFamily.SansSerif","fontSize":22,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":28,"lineHeightUnit":"Sp","letterSpacing":0,"letterSpacingUnit":"Sp"},
          "titleMedium":{"fontFamily":"FontFamily.SansSerif","fontSize":16,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=500)","lineHeight":24,"lineHeightUnit":"Sp","letterSpacing":0.20000000298023224,"letterSpacingUnit":"Sp"},
          "titleSmall":{"fontFamily":"FontFamily.SansSerif","fontSize":14,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=500)","lineHeight":20,"lineHeightUnit":"Sp","letterSpacing":0.10000000149011612,"letterSpacingUnit":"Sp"},
          "bodyLarge":{"fontFamily":"FontFamily.SansSerif","fontSize":16,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":24,"lineHeightUnit":"Sp","letterSpacing":0.5,"letterSpacingUnit":"Sp"},
          "bodyMedium":{"fontFamily":"FontFamily.SansSerif","fontSize":14,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":20,"lineHeightUnit":"Sp","letterSpacing":0.20000000298023224,"letterSpacingUnit":"Sp"},
          "bodySmall":{"fontFamily":"FontFamily.SansSerif","fontSize":12,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=400)","lineHeight":16,"lineHeightUnit":"Sp","letterSpacing":0.4000000059604645,"letterSpacingUnit":"Sp"},
          "labelLarge":{"fontFamily":"FontFamily.SansSerif","fontSize":14,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=500)","lineHeight":20,"lineHeightUnit":"Sp","letterSpacing":0.10000000149011612,"letterSpacingUnit":"Sp"},
          "labelMedium":{"fontFamily":"FontFamily.SansSerif","fontSize":12,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=500)","lineHeight":16,"lineHeightUnit":"Sp","letterSpacing":0.5,"letterSpacingUnit":"Sp"},
          "labelSmall":{"fontFamily":"FontFamily.SansSerif","fontSize":11,"fontSizeUnit":"Sp","fontWeight":"FontWeight(weight=500)","lineHeight":16,"lineHeightUnit":"Sp","letterSpacing":0.5,"letterSpacingUnit":"Sp"}},
        "shapes":{"extraSmall":"RoundedCornerShape(topStart = CornerSize(size = 4.0.dp), topEnd = CornerSize(size = 4.0.dp), bottomEnd = CornerSize(size = 4.0.dp), bottomStart = CornerSize(size = 4.0.dp))","small":"RoundedCornerShape(topStart = CornerSize(size = 8.0.dp), topEnd = CornerSize(size = 8.0.dp), bottomEnd = CornerSize(size = 8.0.dp), bottomStart = CornerSize(size = 8.0.dp))","medium":"RoundedCornerShape(topStart = CornerSize(size = 12.0.dp), topEnd = CornerSize(size = 12.0.dp), bottomEnd = CornerSize(size = 12.0.dp), bottomStart = CornerSize(size = 12.0.dp))","large":"RoundedCornerShape(topStart = CornerSize(size = 16.0.dp), topEnd = CornerSize(size = 16.0.dp), bottomEnd = CornerSize(size = 16.0.dp), bottomStart = CornerSize(size = 16.0.dp))","extraLarge":"RoundedCornerShape(topStart = CornerSize(size = 28.0.dp), topEnd = CornerSize(size = 28.0.dp), bottomEnd = CornerSize(size = 28.0.dp), bottomStart = CornerSize(size = 28.0.dp))"}}}],
      "fonts":{"fonts":[
        {"requestedFamily":"R.font.lexend_semibold","resolvedFamily":"R.font.lexend_semibold","weight":600,"style":"normal","sourceFile":"res/font/lexend_semibold.ttf","consumerNodeIds":[],"uses":2,"samples":["Tasks","Today"]},
        {"requestedFamily":"sans-serif","resolvedFamily":"sans-serif","weight":400,"style":"normal","consumerNodeIds":[],"uses":9,"samples":["Call the bank","Book a table","Water the plants"]},
        {"requestedFamily":"sans-serif","resolvedFamily":"sans-serif","weight":500,"style":"normal","consumerNodeIds":[],"uses":1,"samples":["Add a task"]}]}}
      """

    /** `prefs`, as both its `list` and its `get`: the stores, and one store's entries. */
    const val PREFS =
      """
      {"sharedPreferences":["com.example.todo_preferences","FlutterSharedPreferences"],
       "dataStores":["settings"],"protoDataStores":[],
       "name":"com.example.todo_preferences",
       "entries":{
         "onboarding_done":{"type":"boolean","value":true},
         "theme":{"type":"string","value":"system"},
         "last_sync_millis":{"type":"long","value":1765526400000},
         "reminder_hour":{"type":"int","value":9},
         "lists":{"type":"stringSet","value":["Home","Work"]}}}
      """

    /** `prefs` for a React Native app: its MMKV stores listed, and one read. */
    const val PREFS_REACT_NATIVE =
      """
      {"framework":"react-native","sharedPreferences":["com.example.todo_preferences"],
       "dataStores":[],"protoDataStores":[],"mmkv":["mmkv.default"],
       "name":"mmkv.default","store":"mmkv","readOnly":true,
       "entries":{
         "user.name":{"type":"string","value":"Ada Lovelace"},
         "onboarded":{"type":"boolean","value":true},
         "volume":{"type":"double","value":0.75},
         "launches":{"type":"int","value":300}}}
      """

    /** `db`, as both its list and a query's answer: one Room database and a table's rows. */
    const val DATABASES =
      """
      {"databases":[{"name":"todo.db","open":true,"size":24576,"version":3,"room":true,
        "tables":[
          {"name":"android_metadata","type":"table","internal":true},
          {"name":"room_master_table","type":"table","internal":true},
          {"name":"tasks","type":"table","internal":false},
          {"name":"lists","type":"table","internal":false}]}],
       "name":"todo.db","live":true,
       "columns":["id","title","done","list_id","due"],
       "rows":[[1,"Buy milk",0,1,null],[2,"Call the bank",0,2,1765612800000],
               [3,"Book a table",1,1,null],[4,"Water the plants",0,1,1765699200000]],
       "count":4}
      """

    /** A `logcat` `dump` answer: a few lines of each level, starting over each time. */
    const val LOGCAT =
      """
      {"reset":true,"next":5,"generation":1,"entries":[
        {"time":"09:30:00.120","level":"I","tag":"ActivityManager","message":"Start proc 4242:com.example.demo/u0a1 for activity","pid":4242},
        {"time":"09:30:00.410","level":"D","tag":"Demo","message":"Loaded 4 tasks","pid":4242},
        {"time":"09:30:01.002","level":"W","tag":"Demo","message":"Location permission not granted; using last known","pid":4242},
        {"time":"09:30:01.350","level":"E","tag":"Demo","message":"Sync failed: java.net.UnknownHostException: api.example.com","pid":4242},
        {"time":"09:30:01.351","level":"V","tag":"Choreographer","message":"Skipped 2 frames","pid":4242}
      ]}
      """

    const val CONTROL_PANELS =
      """
      {"document":null,"panels":[
        {"id":"location","title":"Location","active":false,"featured":true,"order":1,"controls":[
          {"key":"lat","label":"Latitude","type":"number","min":-90,"max":90,"step":0.0001},
          {"key":"lng","label":"Longitude","type":"number","min":-180,"max":180,"step":0.0001},
          {"key":"mock","label":"Mock location","type":"toggle"}],
          "values":{"lat":51.5072,"lng":-0.1276,"mock":true}},
        {"id":"battery","title":"Battery","active":false,"order":2,"controls":[
          {"key":"level","label":"Level","type":"integer","min":0,"max":100,"step":1,"unit":"%"},
          {"key":"charging","label":"Charging","type":"toggle"}],
          "values":{"level":76,"charging":false}},
        {"id":"network","title":"Network","active":true,"order":3,"controls":[
          {"key":"online","label":"Online","type":"toggle"},
          {"key":"metered","label":"Metered","type":"toggle"}],
          "values":{"online":true,"metered":false}},
        {"id":"whs","title":"Health Services","active":false,"order":4,"controls":[
          {"key":"heartRate","label":"Heart rate","type":"integer","min":30,"max":220,"step":1,"unit":"bpm"},
          {"key":"steps","label":"Steps today","type":"integer","min":0,"max":100000,"step":1}],
          "values":{"heartRate":72,"steps":4200}}]}
      """
  }
}

package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.displaylist.rc.DisplayListImages
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * The server's simulator path against a REAL `android-simulator` distribution, through
 * `AppSimulatorLauncher`: phone, watch and a paired phone and watch, each booted, driven and
 * measured; the idle tiers (pause, hibernate, wake) on real JVMs.
 *
 * Off unless `SIMULATOR_E2E_DIR` names a directory holding `android-simulator/` (a distribution, or
 * a directory of `lib-simulator/`, `lib-dex2jar/` and `lib-robolectric/` or `lib-daemon-android/`
 * links) and the APKs `phone.apk`, `watch.apk`, `pairphone.apk`, `pairwatch.apk`: all four can be
 * `samples/datalayer`'s pair (the phone's button messages every connected node, and the watch shows
 * "Watch got hi 1"; each counts its own taps, "Phone: 1 taps" and "Watch: 1 taps"), as CI runs it
 * (`ci.yml`, "Simulator service end to end"). Needs Java 21 and an Android SDK.
 * `SIMULATOR_E2E_HOLD=1` keeps the server up afterwards, writing its URL and an operator token to
 * `<dir>/server.json`, until `<dir>/done` exists — so a browser can drive the real viewer. Results
 * are written to `<dir>/e2e-results.json`.
 */
val SimulatorE2ETest by testSuite {
  testFixture { SimulatorE2EFixture() } asContextForEach
    {
      test("phone, watch and paired sessions run on the real simulator") {
        assumeTrue(
          dir != null && File(dir, "android-simulator/lib-simulator").isDirectory,
          "SIMULATOR_E2E_DIR not set",
        )
        val root = File(dir, "e2e-state").apply { mkdirs() }
        val appsDir = File(root, "apps-${System.nanoTime()}")
        val registry = SimulatorAppRegistry(appsDir)
        fun install(app: String, device: SimulatorDevice, apk: String) =
          assertTrue(
            registry.installApk(app, device, File(dir, apk).readBytes())
              is SimulatorAppRegistry.Result.Ok,
            apk,
          )
        install("demo", SimulatorDevice.PHONE, "phone.apk")
        install("demo", SimulatorDevice.WATCH, "watch.apk")
        install("pair", SimulatorDevice.PHONE, "pairphone.apk")
        install("pair", SimulatorDevice.WATCH, "pairwatch.apk")
        registry.putConfig(
          "demo",
          SimulatorAppConfig(
            label = "Simulator demo",
            embed =
              SimulatorEmbedPolicy(
                enabled = true,
                anonymous = true,
                origins = listOf("http://localhost:8765"),
              ),
          ),
        )
        registry.putConfig("pair", SimulatorAppConfig(label = "Paired demo"))
        val runtime =
          LauncherSimulatorRuntime(
            home = { File(dir, "android-simulator") },
            javaHome = File(System.getenv("SIMULATOR_E2E_JAVA") ?: System.getProperty("java.home")),
            stateDir = File(root, "state"),
            appsDir = appsDir,
          )
        assertEquals(SimulatorRuntime.Availability.Ready, runtime.availability())
        val pool =
          SimulatorSessions(
            registry,
            runtime,
            capacity =
              SimulatorSessions.Capacity(
                memoryBudgetMb = 8_000,
                maxConcurrentBoots = 2,
                maxPerOwner = 8,
              ),
            pauseHiddenMillis = 2_000,
            kept = SimulatorKeptData(File(root, "kept-${System.nanoTime()}")),
          )
        val results = mutableMapOf<String, Any?>()
        try {
          for ((app, mode) in
            listOf(
              "demo" to SimulatorMode.PHONE,
              "demo" to SimulatorMode.WATCH,
              "pair" to SimulatorMode.PAIRED,
            )) {
            val t0 = System.currentTimeMillis()
            val s =
              (pool.start(
                  app,
                  mode,
                  SimulatorSessions.Kind.PAGE,
                  SimulatorControlPolicy.Tier.OPERATOR,
                  "e2e",
                ) as SimulatorSessions.Started.Ok)
                .session
            // Paused is up too: nobody has a socket on it here, and any command wakes it.
            await(
              180_000,
              { "${mode.id} is ${s.stage} ${s.failureReason} ${s.diagnostics.takeLast(5)}" },
            ) {
              s.stage == SimulatorStage.LIVE || s.stage == SimulatorStage.PAUSED
            }
            val readyMs = System.currentTimeMillis() - t0
            System.err.println("e2e: ${mode.id} live after ${readyMs}ms")
            val r = mutableMapOf<String, Any?>("readyMs" to readyMs)
            if (mode == SimulatorMode.PAIRED) {
              // Until the watch's node has joined, the phone app's getConnectedNodes() task is
              // pending,
              // and a tap waits on the app settling: wait for the pair to connect, as a person
              // would
              // see
              // the UI before touching it.
              val c0 = System.currentTimeMillis()
              await(30_000, { "the pair never connected" }) {
                val dl = run(pool, s, """{"cmd":"dataLayer","device":"phone"}""") as JsonObject
                (dl["peers"] as? JsonArray)?.isNotEmpty() == true
              }
              r["pairConnectedAfterLiveMs"] = System.currentTimeMillis() - c0
            }
            val beforeFrames = mutableMapOf<SimulatorDevice, ByteArray>()
            for (device in s.devices) {
              val display = s.displayOf(device)!!
              if (device == SimulatorDevice.WATCH) assertTrue(display.round, "a watch is round")
              if (mode == SimulatorMode.PHONE) {
                // The button on screen before the frame: it is what a tapped button goes back to.
                await(
                  30_000,
                  { "the phone app never showed its button: ${texts(pool, s, "phone")}" },
                ) {
                  "TAP ME" in texts(pool, s, "phone")
                }
              }
              pool.wake(s)
              val frame = pool.frame(s, device, force = true)!!
              val png = Base64.getDecoder().decode(frame.pngBase64)
              beforeFrames[device] = png
              File(dir, "frame-${mode.id}-${device.id}-before.png").writeBytes(png)
              // Paired: only the phone taps here; the watch's own tap would overwrite the message.
              if (mode != SimulatorMode.PAIRED || device == SimulatorDevice.PHONE) {
                run(pool, s, """{"cmd":"tap","device":"${device.id}","text":"TAP ME"}""")
              }
              r["${device.id}Display"] =
                "${display.widthPx}x${display.heightPx}${if (display.round) " round" else ""}"
            }
            if (mode == SimulatorMode.PAIRED) {
              // The phone's tap messages every connected node; the watch shows what it got. (`find`
              // matches whole texts, so the screen is read whole and searched.)
              await(20_000, { "the phone never reached the watch: ${texts(pool, s, "phone")}" }) {
                if (texts(pool, s, "phone").any { it.endsWith("sent to 1") }) true
                else {
                  run(pool, s, """{"cmd":"tap","device":"phone","text":"TAP ME"}""")
                  false
                }
              }
              r["phoneText"] = texts(pool, s, "phone").first { "sent to" in it }
              await(
                10_000,
                { "the watch never got the phone's message: ${texts(pool, s, "watch")}" },
              ) {
                texts(pool, s, "watch").any { it.startsWith("Watch got hi") }
              }
              r["watchText"] = texts(pool, s, "watch").first { it.startsWith("Watch got") }
              r["dataLayerMessage"] = "arrived"
              await(15_000, { "the paired watch took no tap: ${texts(pool, s, "watch")}" }) {
                if (texts(pool, s, "watch").any { it.endsWith(" taps") }) true
                else {
                  run(pool, s, """{"cmd":"tap","device":"watch","text":"TAP ME"}""")
                  false
                }
              }
            } else {
              // The first tap can land before the app's first layout pass; the app counting it is
              // the
              // proof that input reaches it ("Phone: 1 taps", "Watch: 1 taps").
              val device = s.devices.single().id
              await(15_000, { "no tap reached the $device app: ${texts(pool, s, device)}" }) {
                if (texts(pool, s, device).any { it.endsWith(" taps") }) true
                else {
                  run(pool, s, """{"cmd":"tap","text":"TAP ME"}""")
                  false
                }
              }
              if (mode == SimulatorMode.PHONE) {
                // The tapped button's ripple fades, as on a device, rather than staying part faded:
                // its render-thread animation needs frames drawn after the main thread stops
                // asking.
                val button = bounds(pool, s, "phone", "TAP ME")
                val before = pixel(beforeFrames.getValue(SimulatorDevice.PHONE), button)
                var last = before
                await(
                  5_000,
                  { "the tapped button kept its ripple: %08x, not %08x".format(last, before) },
                ) {
                  pool.wake(s)
                  val frame = pool.frame(s, SimulatorDevice.PHONE, force = true)!!
                  last = pixel(Base64.getDecoder().decode(frame.pngBase64), button)
                  last == before
                }
              }
            }
            if (mode == SimulatorMode.WATCH) {
              // Health Services' panel draws itself: its document, captured when the plugin was
              // built, is read from the plugin's resources inside the sandbox.
              val reply =
                run(pool, s, """{"cmd":"controls","op":"document","panel":"whs"}""") as JsonObject
              val document = (reply["document"] as? JsonPrimitive)?.takeIf { it.isString }
              assertTrue(document != null, "whs ships its own document: $reply")
              r["whsDocumentBytes"] = Base64.getDecoder().decode(document.content).size
            }
            pool.wake(s)
            for (device in s.devices) {
              val frame = pool.frame(s, device, force = true)!!
              File(dir, "frame-${mode.id}-${device.id}-after.png")
                .writeBytes(Base64.getDecoder().decode(frame.pngBase64))
            }
            // Experimental: each screen as a Remote Compose document, its images by URL. The second
            // document names what the first one's frame sent.
            for (device in s.devices) {
              val display = SimulatorRemoteDisplay(SimulatorRemoteDisplay.imagePrefix(s, device))
              fun document() = display.document { reset ->
                val command =
                  JsonObject(
                    mapOf("cmd" to JsonPrimitive("displayList"), "reset" to JsonPrimitive(reset)),
                  )
                pool.command(
                  s,
                  SimulatorControlPolicy.Decision.Allowed("displayList", device, command),
                ) as? JsonObject
              }
              val first = document()
              val steady = document()
              assertTrue(first != null && steady != null, "${device.id} gave no document")
              File(dir, "frame-${mode.id}-${device.id}.rc").writeBytes(steady)
              r["${device.id}RcBytes"] = listOf(first.size, steady.size)
              // A capture to keep: every image in it, the live display's stream left as it was.
              val whole =
                pool.command(
                  s,
                  SimulatorControlPolicy.Decision.Allowed(
                    "displayList",
                    device,
                    JsonObject(
                      mapOf("cmd" to JsonPrimitive("displayList"), "whole" to JsonPrimitive(true)),
                    ),
                  ),
                ) as JsonObject
              val capture = DisplayListImages.embedded(whole)
              File(dir, "screen-${mode.id}-${device.id}.rc").writeBytes(capture)
              r["${device.id}RcWholeBytes"] = capture.size
              assertTrue(
                document() != null,
                "${device.id}: the live display goes on after a capture",
              )
            }
            // Live cost, as the pool measures it, with a viewer attached so it stays live.
            pool.attach(s)
            Thread.sleep(2_000)
            pool.sweep()
            Thread.sleep(5_000)
            pool.sweep()
            r["liveRssMb"] = s.rssMb
            r["liveIdleCpuPercent"] = s.cpuPercent
            // Hidden: paused by the sweep, and then costs no CPU.
            pool.visibility(s, false)
            Thread.sleep(2_500)
            pool.sweep()
            assertEquals(SimulatorStage.PAUSED, s.stage)
            Thread.sleep(5_000)
            pool.sweep()
            r["pausedCpuPercent"] = s.cpuPercent
            val w0 = System.nanoTime()
            pool.visibility(s, true)
            pool.frame(s, s.devices.first(), force = true)!!
            r["wakeToFrameMs"] = (System.nanoTime() - w0) / 1_000_000
            // Hibernate: the process goes, and waking boots it again with the activity restored.
            // Only
            // a session nobody can see is hibernated, so the viewer looks away first.
            pool.visibility(s, false)
            pool.pause(s)
            pool.hibernate(s)
            assertEquals(SimulatorStage.HIBERNATED, s.stage)
            assertTrue(s.process == null)
            val h0 = System.currentTimeMillis()
            pool.wake(s)
            await(180_000, { "wake: ${s.stage} ${s.failureReason}" }) {
              s.stage == SimulatorStage.LIVE || s.stage == SimulatorStage.PAUSED
            }
            r["hibernatedWakeMs"] = System.currentTimeMillis() - h0
            val acts = run(pool, s, """{"cmd":"activities"}""") as JsonObject
            assertTrue(acts.toString().contains("\"resumed\""), "restored and resumed: $acts")
            results[mode.id] = r
            pool.detach(s, wasVisible = true)
            if (System.getenv("SIMULATOR_E2E_HOLD") == null) pool.close(s.id)
          }
          results["kept"] = keptData(pool)
          File(dir, "e2e-results.json")
            .writeText(
              Json { prettyPrint = true }
                .encodeToString(
                  kotlinx.serialization.json.JsonElement.serializer(),
                  toJson(results),
                ),
            )
          if (System.getenv("SIMULATOR_E2E_HOLD") != null) hold(registry, pool)
        } finally {
          pool.close()
        }
      }
    }
}

private class SimulatorE2EFixture {
  val dir = System.getenv("SIMULATOR_E2E_DIR")?.let(::File)

  /** What an app stored is there in the same account's next session, and in nobody else's. */
  fun keptData(pool: SimulatorSessions): Map<String, Any?> {
    fun start(account: String): SimulatorSessions.Session {
      val s =
        (pool.start(
            "demo",
            SimulatorMode.PHONE,
            SimulatorSessions.Kind.PAGE,
            SimulatorControlPolicy.Tier.OPERATOR,
            account,
            keepAs = account,
          ) as SimulatorSessions.Started.Ok)
          .session
      await(180_000, { "kept: ${s.stage} ${s.failureReason} ${s.diagnostics.takeLast(5)}" }) {
        s.stage == SimulatorStage.LIVE || s.stage == SimulatorStage.PAUSED
      }
      return s
    }
    fun stored(s: SimulatorSessions.Session) =
      run(pool, s, """{"cmd":"prefs","op":"get","name":"account"}""").toString()
    val first = start("e2e-kept")
    run(
      pool,
      first,
      """{"cmd":"prefs","op":"set","name":"account","key":"user","value":"signed-in-user","type":"string"}""",
    )
    assertTrue("signed-in-user" in stored(first), stored(first))
    val t0 = System.currentTimeMillis()
    assertEquals(null, pool.close(first.id)!!.get(60, java.util.concurrent.TimeUnit.SECONDS))
    val savedMs = System.currentTimeMillis() - t0
    val second = start("e2e-kept")
    assertEquals("restored", second.kept?.state)
    assertTrue("signed-in-user" in stored(second), stored(second))
    // Asleep and awake again, it still is.
    pool.pause(second)
    pool.hibernate(second)
    assertEquals(SimulatorStage.HIBERNATED, second.stage)
    pool.wake(second)
    assertTrue("signed-in-user" in stored(second), stored(second))
    pool.close(second.id)
    val other = start("e2e-other")
    assertEquals("new", other.kept?.state)
    assertFalse("signed-in-user" in runCatching { stored(other) }.getOrDefault(""))
    pool.close(other.id)
    return mapOf("saveMs" to savedMs, "bytes" to pool.keptData("e2e-kept").single().bytes)
  }

  fun hold(registry: SimulatorAppRegistry, pool: SimulatorSessions) {
    val sim = ServeSimulator(registry, pool, SimulatorEmbedTokens(ByteArray(32) { 7 }))
    val token = "e2e-operator"
    val engine =
      embeddedServer(CIO, host = "127.0.0.1", port = 8766) {
        install(WebSockets)
        routing {
          installSimulatorRoutes(
            sim,
            isOperator = { it.request.headers[SIMULATOR_ADMIN_HEADER] == token },
            signedInActor = { null },
          )
        }
      }
    engine.start(wait = false)
    val port = runBlocking { engine.engine.resolvedConnectors().first().port }
    File(dir, "server.json").writeText("""{"url":"http://127.0.0.1:$port","token":"$token"}""")
    val done = File(dir, "done")
    val until = System.currentTimeMillis() + 15 * 60_000
    while (!done.exists() && System.currentTimeMillis() < until) Thread.sleep(500)
    engine.stop(100, 500)
  }

  fun run(pool: SimulatorSessions, s: SimulatorSessions.Session, text: String): Any? {
    val decision =
      SimulatorControlPolicy.check(Json.parseToJsonElement(text).jsonObject, s.devices, s.tier)
    check(decision is SimulatorControlPolicy.Decision.Allowed) { "$text: $decision" }
    var last: Throwable? = null
    repeat(10) {
      try {
        return pool.command(s, decision)
      } catch (e: SimulatorCommandException) {
        last = e
        Thread.sleep(500)
      }
    }
    throw AssertionError("$text failed: ${last?.message}")
  }

  fun texts(
    pool: SimulatorSessions,
    s: SimulatorSessions.Session,
    device: String,
  ): List<String> {
    val tree = run(pool, s, """{"cmd":"hierarchy","device":"$device","flat":true}""") as JsonObject
    return (tree["nodes"] as JsonArray).mapNotNull {
      (it as JsonObject)["text"]?.let { t -> (t as JsonPrimitive).content }
    }
  }

  /** The bounds (left, top, right, bottom) of the node showing [text]. */
  fun bounds(
    pool: SimulatorSessions,
    s: SimulatorSessions.Session,
    device: String,
    text: String,
  ): List<Int> {
    val tree = run(pool, s, """{"cmd":"hierarchy","device":"$device","flat":true}""") as JsonObject
    val node =
      (tree["nodes"] as JsonArray).first {
        ((it as JsonObject)["text"] as? JsonPrimitive)?.content == text
      } as JsonObject
    return (node.getValue("bounds") as JsonArray).map { (it as JsonPrimitive).content.toInt() }
  }

  /** A frame's pixel inside [bounds], a tenth of the way in from the left, half way down. */
  fun pixel(png: ByteArray, bounds: List<Int>): Int {
    val image = javax.imageio.ImageIO.read(png.inputStream())
    val (left, top, right, bottom) = bounds
    return image.getRGB(left + (right - left) / 10, (top + bottom) / 2)
  }

  fun await(ms: Long, why: () -> String, condition: () -> Boolean) {
    val until = System.currentTimeMillis() + ms
    while (System.currentTimeMillis() < until) {
      if (condition()) return
      Thread.sleep(200)
    }
    throw AssertionError(why())
  }

  fun toJson(value: Any?): kotlinx.serialization.json.JsonElement =
    when (value) {
      null -> kotlinx.serialization.json.JsonNull
      is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to toJson(it.value) })
      is Number -> JsonPrimitive(value)
      is Boolean -> JsonPrimitive(value)
      else -> JsonPrimitive(value.toString())
    }
}

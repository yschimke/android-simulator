package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.AppDataArchive
import ee.schimke.composeai.simulator.launch.AppSimulatorAglose
import ee.schimke.composeai.simulator.service.SimulatorControlPolicy.Tier
import ee.schimke.composeai.simulator.service.SimulatorSessions.Kind
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The pool's cost controls: boot queueing, memory admission, the idle tiers and fairness. */
val SimulatorSessionsTest by testSuite {
  testFixture { SimulatorSessionsFixture() } closeWith
    {
      tearDown()
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("an account's next session starts from what its last one left") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        exports("one")
        val first = keeping()
        assertEquals(emptyMap(), restored(first))
        boot(first)
        assertEquals("new", first.kept?.state)
        val process = processOf(first)
        assertNull(ended(first))
        assertTrue(process.closed)

        val other = keeping("github:2")
        assertEquals(emptyMap(), restored(other), "another account's is not given it")
        val plain = start("github:1")
        assertEquals(emptyMap(), restored(plain), "nor a session that did not ask")

        val second = keeping()
        assertEquals(mapOf(SimulatorDevice.PHONE to "one"), restored(second))
        boot(second)
        assertEquals("restored", second.kept?.state)
        // Paused is up too: its process is thawed to be read.
        pool.pause(second)
        exports("two")
        assertNull(ended(second))
        assertEquals(mapOf(SimulatorDevice.PHONE to "two"), restored(keeping()))
      }

      test("a new session waits for the one it replaces to leave its data") {
        pool(
          SimulatorSessions.Capacity(
            memoryBudgetMb = 100_000,
            maxConcurrentBoots = 8,
            maxPerOwner = 8,
          ),
        )
        exports("one")
        val first = keeping()
        boot(first)
        val second = keeping()
        assertEquals(SimulatorStage.CLOSED, first.stage)
        assertEquals(mapOf(SimulatorDevice.PHONE to "one"), restored(second))
      }

      test("whoever ended a session may stop waiting, and the next one still waits") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        exports("one")
        val first = keeping()
        boot(first)
        val saved =
          synchronized(first) {
            // The save needs this lock, so it is still to come.
            pool.close(first.id)!!.cancel(true)
            val next = keeping()
            Thread.sleep(200)
            assertTrue(runtime.launches.none { it.sessionId == next.id }, "it did not wait")
            next
          }
        assertEquals(mapOf(SimulatorDevice.PHONE to "one"), restored(saved))
      }

      test("a hibernated session wakes with its app data") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        exports("asleep")
        val s = keeping()
        boot(s)
        pool.pause(s)
        assertTrue(pool.hibernate(s))
        assertEquals(SimulatorStage.HIBERNATED, s.stage)
        exports("woken")
        val waker = Thread { pool.wake(s) }.apply { start() }
        assertEquals(mapOf(SimulatorDevice.PHONE to "asleep"), restored(s))
        boot(s)
        waker.join(5_000)
        assertNull(ended(s))
        assertEquals(mapOf(SimulatorDevice.PHONE to "woken"), restored(keeping()))
      }

      test("what is kept survives a session that ends badly") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        exports("good")
        keeping().also(::boot).let(::ended)

        // Ended as it boots: its data is not all there yet.
        exports("half")
        val booting = keeping().also(::processOf)
        assertTrue("unchanged" in ended(booting)!!)
        // The simulator would not give it.
        val failing = keeping().also(::boot)
        runtime.failing["exportData"] = "broken at /srv/simulator/state"
        val why = ended(failing)!!
        assertTrue("not kept" in why && "/srv" !in why, why)
        runtime.failing.clear()
        // It could not be put back, so the app ran without it.
        val without = keeping()
        val error =
          kotlinx.serialization.json.Json.parseToJsonElement(
            """{"event":"ready","startup":{"restoreError":"broken zip"}}""",
          )
        processOf(without)
          .emit(SimulatorDevice.PHONE, error as kotlinx.serialization.json.JsonObject)
        awaitStage(without, SimulatorStage.LIVE)
        assertEquals("failed", without.kept?.state)
        assertNull(pool.close(without.id), "nothing to wait for")

        assertEquals(mapOf(SimulatorDevice.PHONE to "good"), restored(keeping()))
      }

      test("another signer's build is refused what is kept, and does not replace it") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        exports("theirs")
        keeping().also(::boot).let(::ended)
        val original = SimulatorFixtures.phoneApk()
        registry.installApk(
          "demo",
          SimulatorDevice.PHONE,
          SimulatorFixtures.phoneApk("com.example.two"),
        )
        val s = keeping()
        assertEquals(emptyMap(), restored(s))
        boot(s)
        assertEquals("refused", s.kept?.state)
        pool.close(s.id)
        registry.installApk("demo", SimulatorDevice.PHONE, original)
        assertEquals(mapOf(SimulatorDevice.PHONE to "theirs"), restored(keeping()))
      }

      test("forgetting deletes it, and the session still running keeps none") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        exports("one")
        keeping().also(::boot).let(::ended)
        val s = keeping().also(::boot)
        assertFalse(pool.forgetData("github:2", "demo"))
        assertTrue(s.keeping)
        assertTrue(pool.forgetData("github:1", "demo"))
        assertEquals("forgotten", s.kept?.state)
        pool.close(s.id)
        assertEquals(emptyList(), pool.keptData("github:1"))
        assertEquals(emptyMap(), restored(keeping()))
      }

      test("a stopping server keeps what its sessions hold") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        exports("one")
        keeping().also(::boot)
        pool.close()
        assertEquals(listOf("demo"), kept.list("github:1").map { it.appId })
      }

      test("only a member's own session on the simulator keeps data") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        runtime.others = listOf(runtime.apksim)
        fun refused(kind: Kind = Kind.PAGE, guest: Boolean = false, backend: String? = null) =
          assertIs<SimulatorSessions.Started.Invalid>(
              pool.start(
                "demo",
                SimulatorMode.PHONE,
                kind,
                Tier.VIEWER,
                "github:1",
                guest = guest,
                backend = backend,
                keepAs = "github:1",
              ),
            )
            .code
        assertEquals("simulator_keep_refused", refused(kind = Kind.EMBED))
        assertEquals("simulator_keep_refused", refused(guest = true))
        assertEquals("simulator_keep_refused", refused(backend = "apksim"))
      }

      test(
        "a backend that restores keeps data, sleeps and takes a handoff, as far as it can read",
      ) {
        defaultBackend = "apksim"
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        runtime.others = listOf(runtime.apksim.copy(restores = true))
        exports(archive(AppDataArchive.APKSIM_ABOUT to "{}", "data/a" to "apksim's"))
        val first = keeping()
        assertEquals("apksim", first.backend)
        assertEquals(emptyMap(), restored(first))
        boot(first)
        pool.pause(first)
        assertTrue(pool.hibernate(first))
        assertEquals(SimulatorStage.HIBERNATED, first.stage)
        val waker = Thread { pool.wake(first) }.apply { start() }
        assertEquals(setOf(SimulatorDevice.PHONE), restored(first).keys)
        assertEquals("apksim", processOf(first).launch.backend)
        boot(first)
        waker.join(5_000)
        assertNull(ended(first))

        // The simulator cannot read it, so it refuses it and leaves it for apksim.
        fun on(backend: String?) =
          assertIs<SimulatorSessions.Started.Ok>(
              pool.start(
                "demo",
                SimulatorMode.PHONE,
                Kind.PAGE,
                Tier.VIEWER,
                "github:1",
                backend = backend,
                keepAs = "github:1",
              ),
            )
            .session
        val wrong = on(SimulatorBackends.SIMULATOR)
        assertEquals(emptyMap(), restored(wrong))
        boot(wrong)
        assertEquals("refused", wrong.kept?.state)
        pool.close(wrong.id)
        assertEquals(setOf(SimulatorDevice.PHONE), restored(on(null)).keys)
      }

      test("the simulator's kept data moves to apksim, unless keys of the app's are in it") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        exports(archive("data/a" to "plain"))
        keeping().also(::boot).let(::ended)
        runtime.others = listOf(runtime.apksim.copy(restores = true))
        val config = registry.get("demo")!!.config
        registry.putConfig("demo", config.copy(backend = "apksim"))
        val moved = keeping()
        assertEquals("apksim", moved.backend)
        assertEquals(setOf(SimulatorDevice.PHONE), restored(moved).keys)
        exports(archive("keystore.json" to """{"master":{}}""", "data/a" to "locked"))
        boot(moved)
        assertNull(ended(moved))
        val locked = keeping()
        assertEquals(null, locked.backend, "it stays where its keys are")
        assertEquals(setOf(SimulatorDevice.PHONE), restored(locked).keys)
      }

      test("a handoff goes to the engine that can read it, and is refused by one that cannot") {
        defaultBackend = "apksim"
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxPerOwner = 20))
        runtime.others = listOf(runtime.apksim.copy(restores = true))
        fun resumed(backend: String?, zip: ByteArray) =
          pool.start(
            "demo",
            SimulatorMode.PHONE,
            Kind.PAGE,
            Tier.VIEWER,
            "github:1",
            backend = backend,
            resume = mapOf(SimulatorDevice.PHONE to HandedOver(data = zip)),
          )
        fun engine(zip: ByteArray) =
          assertIs<SimulatorSessions.Started.Ok>(resumed(null, zip)).session.backend
        val apksims = archive(AppDataArchive.APKSIM_ABOUT to "{}")
        val locked = archive("keystore.json" to """{"master":{}}""")
        assertEquals("apksim", engine(apksims))
        assertEquals("apksim", engine(archive("data/a" to "plain")))
        assertEquals(null, engine(locked))
        for ((backend, zip) in listOf(SimulatorBackends.SIMULATOR to apksims, "apksim" to locked)) {
          val refused = assertIs<SimulatorSessions.Started.Invalid>(resumed(backend, zip))
          assertEquals("simulator_handoff_refused", refused.code)
        }
      }

      test("a session on another backend offers what that says it can do") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        runtime.others = listOf(runtime.apksim)
        val fixture =
          kotlinx.serialization.json.buildJsonObject {
            put(
              "location",
              kotlinx.serialization.json.Json.parseToJsonElement(
                """{"latitude":51.5,"longitude":-0.1}""",
              ),
            )
            put(
              "fontScale",
              kotlinx.serialization.json.Json.parseToJsonElement("""{"value":1.3}"""),
            )
          }
        registry.putConfig("demo", SimulatorAppConfig(fixture = fixture))
        val shots = mutableListOf<String>()
        pool.onStartupFrame = { session, _ -> shots += session.id }

        val s = assertIs<SimulatorSessions.Started.Ok>(startOn("apksim")).session
        boot(s)
        assertEquals("apksim", runtime.launches.single().backend)
        assertTrue(s.answers("tap"))
        assertFalse(s.answers("fontScale"))
        // The app still runs, set up as far as its backend can be.
        val sent = runtime.commands.map { (it.command["cmd"] as JsonPrimitive).content }
        assertTrue("location" in sent, "$sent")
        assertFalse("fontScale" in sent, "$sent")
        assertTrue(s.readsLogs, "a member reads their app's log on any backend")
        // Picked by name here, so its picture is not the app's; nor are its times the simulator's.
        now.addAndGet(3_000)
        pool.frame(s, SimulatorDevice.PHONE, force = true)
        assertEquals(emptyList(), shots)
        assertEquals(emptyList(), pool.timings.snapshot("demo").launches)
        // It has no state to come back to, so a paused one ends.
        assertFalse(s.resumable)
        pool.pause(s)
        assertTrue(pool.hibernate(s))
        assertEquals(SimulatorStage.CLOSED, s.stage)
        // The simulator, by contrast, has everything.
        assertTrue(start().answers("fontScale"))
      }

      test("a default backend runs what it can, and the simulator the rest") {
        defaultBackend = "apksim"
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxPerOwner = 20))
        fun engine(
          mode: SimulatorMode = SimulatorMode.PHONE,
          kind: Kind = Kind.PAGE,
          sdk: Int? = null,
          backend: String? = null,
          keepAs: String? = null,
          deferred: Set<SimulatorDevice> = emptySet(),
        ): String? {
          val setups =
            sdk?.let { mapOf(SimulatorDevice.PHONE to SimulatorDeviceSetup(sdk = it)) }.orEmpty()
          val started =
            pool.start(
              "demo",
              mode,
              kind,
              Tier.VIEWER,
              "github:1",
              setups = setups,
              deferred = deferred,
              backend = backend,
              keepAs = keepAs,
            )
          return assertIs<SimulatorSessions.Started.Ok>(started, "$started")
            .session
            .also {
              pool.close(it.id)
            }
            .backend
        }
        assertEquals(null, engine(), "none is offered here")
        runtime.levels = listOf(37, 36)
        runtime.others = listOf(runtime.apksim.copy(devices = listOf("phone")))
        assertTrue(pool.choosesBackend())
        assertEquals("apksim", engine())
        assertEquals("apksim", engine(sdk = 37))
        assertEquals(null, engine(backend = SimulatorBackends.SIMULATOR), "asked for by name")
        assertEquals(null, engine(SimulatorMode.PAIRED))
        assertEquals(null, engine(SimulatorMode.WATCH))
        runtime.others = listOf(runtime.apksim.copy(devices = listOf("phone", "watch")))
        assertEquals(null, engine(SimulatorMode.PAIRED), "each, but not the two together")
        runtime.others = listOf(runtime.others.single().copy(pairs = true))
        assertEquals("apksim", engine(SimulatorMode.PAIRED))
        assertEquals(
          "apksim",
          engine(SimulatorMode.PAIRED, deferred = setOf(SimulatorDevice.WATCH)),
        )
        assertEquals(null, engine(sdk = 36))
        assertEquals(null, engine(keepAs = "github:1"))
        val config = registry.get("demo")!!.config
        val embed = SimulatorEmbedPolicy(enabled = true, origins = listOf("https://example.com"))
        registry.putConfig("demo", config.copy(embed = embed))
        assertEquals("apksim", engine(kind = Kind.EMBED))
        registry.putConfig("demo", config.copy(network = "wifi", httpProxy = "mock:1080"))
        assertEquals(null, engine())
        val fixture = JsonObject(mapOf("battery" to JsonObject(mapOf("level" to JsonPrimitive(5)))))
        registry.putConfig("demo", config.copy(fixture = fixture))
        assertEquals(null, engine())
        registry.putConfig("demo", config.copy(backend = SimulatorBackends.SIMULATOR))
        assertEquals(null, engine(), "the app's own choice comes first")
        registry.putConfig("demo", config)
        runtime.others = listOf(runtime.apksim.copy(unavailable = "no Android CLI"))
        assertEquals(null, engine())
      }

      test("an app's fixture is apksim's to set up, unless it lacks something of it") {
        defaultBackend = AppSimulatorAglose.ID
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxPerOwner = 20))
        runtime.levels = listOf(37)
        runtime.others = listOf(runtime.apksim.copy(id = AppSimulatorAglose.ID))
        val config = registry.get("demo")!!.config
        fun engine(fixture: String): String? {
          val json = Json.parseToJsonElement(fixture) as JsonObject
          registry.putConfig("demo", config.copy(fixture = json))
          val started = pool.start("demo", SimulatorMode.PHONE, Kind.PAGE, Tier.VIEWER, "github:1")
          val session = assertIs<SimulatorSessions.Started.Ok>(started, "$started").session
          pool.close(session.id)
          return session.backend
        }
        assertEquals(AppSimulatorAglose.ID, engine("""{"battery":{"level":5}}"""))
        assertEquals(
          AppSimulatorAglose.ID,
          engine("""{"genai":{"status":"available","rules":[{"match":"hi","reply":"hello"}]}}"""),
        )
        assertEquals(
          AppSimulatorAglose.ID,
          engine("""{"bluetooth":{"op":"connect","address":"00:11:22:33:44:55"}}"""),
        )
        assertEquals(
          null,
          engine("""{"bluetooth":{"op":"advertise","address":"00:11:22:33:44:55"}}"""),
          "a BLE peripheral",
        )
        assertEquals(null, engine("""{"location":{"lat":1,"lng":2,"accuracy":3}}"""))
      }

      test("a watch face without code and a square watch go where they can be shown") {
        defaultBackend = AppSimulatorAglose.ID
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxPerOwner = 20))
        val apksim = runtime.apksim.copy(id = AppSimulatorAglose.ID, devices = listOf("watch"))
        runtime.others = listOf(apksim)
        fun engine(app: String, display: String? = null): String? {
          val started =
            pool.start(
              app,
              SimulatorMode.WATCH,
              Kind.PAGE,
              Tier.VIEWER,
              "github:1",
              setups = mapOf(SimulatorDevice.WATCH to SimulatorDeviceSetup(display)),
            )
          val session = assertIs<SimulatorSessions.Started.Ok>(started, "$started").session
          pool.close(session.id)
          return session.backend
        }
        assertEquals(AppSimulatorAglose.ID, engine("demo"))
        assertEquals(AppSimulatorAglose.ID, engine("demo", "watch-small"))
        assertEquals(null, engine("demo", "watch-square"), "apksim's watches are round")

        registry.putConfig("face", SimulatorAppConfig())
        val face =
          SimulatorFixtures.apk("com.example.face", true, false, listOf("res/raw/watchface.xml"))
        registry.installApk("face", SimulatorDevice.WATCH, face)
        assertEquals(null, engine("face"))
        runtime.others = listOf(apksim.copy(formatFaces = true))
        assertEquals(AppSimulatorAglose.ID, engine("face"))
      }

      test("an app names its own backend where the server names none") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        runtime.others = listOf(runtime.apksim)
        assertEquals(null, start().backend)
        assertEquals(false, pool.choosesBackend())
        assertTrue(pool.choosesBackend("apksim"), "a build's project names one")
        assertEquals(false, pool.choosesBackend(SimulatorBackends.SIMULATOR))
        registry.putConfig("demo", registry.get("demo")!!.config.copy(backend = "apksim"))
        assertTrue(pool.choosesBackend())
        assertEquals("apksim", start().backend)
        assertTrue("backend must be" in SimulatorAppConfig(backend = "none").problem()!!)
      }

      test("the app's picture is of what a start gives by default") {
        defaultBackend = "apksim"
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxPerOwner = 20))
        runtime.others = listOf(runtime.apksim)
        val shots = mutableListOf<String?>()
        pool.onStartupFrame = { session, _ -> shots += session.backend }
        fun shotOf(backend: String?) {
          val s = assertIs<SimulatorSessions.Started.Ok>(startOn(backend)).session
          boot(s)
          now.addAndGet(3_000)
          pool.frame(s, SimulatorDevice.PHONE, force = true)
          pool.close(s.id)
        }
        shotOf(null)
        assertEquals(listOf<String?>("apksim"), shots)
        shotOf(SimulatorBackends.SIMULATOR)
        assertEquals(1, shots.size, "the simulator, picked by name, is not what others get")
        // What the default cannot run is the simulator's, picture and all.
        runtime.others = listOf(runtime.apksim.copy(unavailable = "no Android CLI"))
        shotOf(null)
        assertEquals(listOf("apksim", null), shots)
      }

      test("a backend is refused what it cannot run") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        fun code(started: SimulatorSessions.Started) =
          assertIs<SimulatorSessions.Started.Invalid>(started).code
        assertEquals("simulator_backend_invalid", code(startOn("apksim")), "none is offered")
        runtime.others = listOf(runtime.apksim.copy(devices = listOf("phone")))
        assertEquals("simulator_backend_invalid", code(startOn("other")))
        assertEquals("simulator_backend_invalid", code(startOn("apksim", SimulatorMode.PAIRED)))
        assertEquals("simulator_backend_invalid", code(startOn("apksim", SimulatorMode.WATCH)))
        val sdk36 = mapOf(SimulatorDevice.PHONE to SimulatorDeviceSetup(sdk = 36))
        assertEquals("simulator_backend_invalid", code(startOn("apksim", setups = sdk36)))
        runtime.others = listOf(runtime.apksim.copy(unavailable = "no Android CLI"))
        val refused = assertIs<SimulatorSessions.Started.Unavailable>(startOn("apksim"))
        assertTrue("no Android CLI" in refused.reason, refused.reason)
        assertTrue(runtime.launches.isEmpty())
      }

      test("a launch reports its phases as the slowest device reaches them, then logs them") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start(mode = SimulatorMode.PAIRED)
        awaitStage(s, SimulatorStage.STARTING)
        val process = processOf(s)
        fun mark(device: SimulatorDevice, phase: String) =
          process.emit(
            device,
            kotlinx.serialization.json.buildJsonObject {
              put("event", JsonPrimitive("startup"))
              put("phase", JsonPrimitive(phase))
            },
          )
        fun status() = s.status(now.get())

        assertEquals("starting", status().phase)
        val atStart = status().progress!!
        for (d in listOf(SimulatorDevice.PHONE, SimulatorDevice.WATCH)) mark(d, "launched")
        now.addAndGet(1_000)
        mark(SimulatorDevice.PHONE, "main")
        assertEquals("jvm", status().phase, "the watch is still starting its JVM")
        now.addAndGet(500)
        mark(SimulatorDevice.WATCH, "main")
        assertEquals("sandbox", status().phase)
        assertEquals("Loading Android", status().label)
        now.addAndGet(4_000)
        val mid = status()
        assertTrue(mid.progress!! > atStart, "${mid.progress} after $atStart")
        assertTrue(mid.etaMillis!! > 0)
        for (d in listOf(SimulatorDevice.PHONE, SimulatorDevice.WATCH)) {
          mark(d, "sandbox")
          mark(d, "application")
        }
        assertEquals("firstActivity", status().phase)
        now.addAndGet(2_000)
        boot(s)
        assertEquals("live", status().phase)
        assertNull(status().progress)

        val record = pool.timings.snapshot("demo").launches.single()
        assertEquals("live", record.outcome)
        assertEquals(
          listOf(
            "queued",
            "starting",
            "jvm",
            "sandbox",
            "application",
            "firstActivity",
            "setup",
            "live",
          ),
          record.phases.map { it.phase },
        )
        assertEquals(0, record.phases.first { it.phase == "application" }.durationMillis)
        assertEquals(1_500, record.phases.first { it.phase == "jvm" }.durationMillis)
        assertEquals(4_000, record.phases.first { it.phase == "sandbox" }.durationMillis)
        assertEquals(
          4_000,
          pool.timings
            .expected("demo", SimulatorMode.PAIRED, wake = false)[SimulatorBootPhase.SANDBOX],
          "the next launch of this app expects what this one took",
        )
      }

      test("a fresh session offers each device's startup screen once, after it settles") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val offered = mutableListOf<Pair<String, SimulatorDevice>>()
        pool.onStartupFrame = { s, f -> offered += s.appId to f.device }
        val s = start(mode = SimulatorMode.PAIRED)
        boot(s)
        pool.frame(s, SimulatorDevice.PHONE, force = true)
        assertTrue(offered.isEmpty(), "not before the app has settled past a splash")
        now.addAndGet(SimulatorSessions.STARTUP_SETTLE_MILLIS)
        pool.frame(s, SimulatorDevice.PHONE, force = true)
        pool.frame(s, SimulatorDevice.PHONE, force = true)
        pool.frame(s, SimulatorDevice.WATCH, force = true)
        assertEquals(
          listOf("demo" to SimulatorDevice.PHONE, "demo" to SimulatorDevice.WATCH),
          offered,
        )
        now.addAndGet(SimulatorSessions.STARTUP_WINDOW_MILLIS)
        pool.frame(s, SimulatorDevice.WATCH, force = true)
        assertEquals(2, offered.size)
      }

      test("a phone's view switches to its glasses' display, and its frames and input follow") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        runtime.answers["info"] =
          kotlinx.serialization.json.Json.parseToJsonElement(
            """{"round":false,"width":540,"height":960,"displays":[
             {"id":0,"name":"Built-in screen","width":540,"height":960},
             {"id":1,"name":"ProjectionDisplay","width":450,"height":394}]}""",
          )
        val s = start()
        boot(s)
        repeat(300) { if (s.displayLists.isEmpty()) Thread.sleep(10) }
        assertEquals(
          listOf(0, 1),
          s.displayLists.getValue(SimulatorDevice.PHONE).map { it.id },
        )
        assertFalse(pool.view(s, SimulatorDevice.PHONE, 7), "a display the phone does not have")
        val lane = s.laneVersion.get()
        assertTrue(pool.view(s, SimulatorDevice.PHONE, 1))
        assertEquals(lane + 1, s.laneVersion.get(), "a viewer is sent the new lane")
        assertEquals(SimulatorSessions.Display(450, 394, false), s.displayOf(SimulatorDevice.PHONE))
        runtime.commands.clear()
        pool.frame(s, SimulatorDevice.PHONE, force = true)
        val shot = runtime.commands.single { it.command["cmd"]?.toString() == "\"screenshot\"" }
        assertEquals("1", shot.command["display"].toString())
        val tap =
          SimulatorControlPolicy.check(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"cmd":"tap","x":1,"y":1}""")
              .jsonObject(),
            s.devices,
            Tier.VIEWER,
          )
        pool.command(s, assertIs(tap))
        assertEquals("1", runtime.commands.last().command["display"].toString())
        assertTrue(pool.view(s, SimulatorDevice.PHONE, 0))
        assertNull(s.viewDisplay[SimulatorDevice.PHONE], "back to the phone's own")
        pool.command(s, assertIs(tap))
        assertNull(runtime.commands.last().command["display"])
      }

      test("a phone's glasses display streams beside its own, each frame naming its display") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        runtime.answers["info"] =
          kotlinx.serialization.json.Json.parseToJsonElement(
            """{"round":false,"width":540,"height":960,"displays":[
             {"id":0,"name":"Built-in screen","width":540,"height":960},
             {"id":1,"name":"ProjectionDisplay","width":450,"height":394}]}""",
          )
        val s = start()
        boot(s)
        repeat(300) { if (s.displayLists.isEmpty()) Thread.sleep(10) }
        assertEquals(
          listOf(1),
          pool.sideDisplays(s, SimulatorDevice.PHONE).map { it.id },
          "the glasses, beside the phone's own",
        )
        runtime.commands.clear()
        val own = pool.frame(s, SimulatorDevice.PHONE, force = true)
        val glasses = pool.sideFrame(s, SimulatorDevice.PHONE, 1)
        assertNull(own?.display)
        assertEquals(1, glasses?.display)
        val shots = runtime.commands.filter { it.command["cmd"]?.toString() == "\"screenshot\"" }
        assertEquals(listOf(null, "1"), shots.map { it.command["display"]?.toString() })
        assertEquals(
          glasses,
          s.sideFrames[SimulatorDevice.PHONE to 1],
          "cached apart from the phone's",
        )
        assertEquals(own, s.frames[SimulatorDevice.PHONE])
        val packet = binaryFramePacket(glasses!!)
        val header =
          String(packet, 2, ((packet[0].toInt() and 0xFF) shl 8) or (packet[1].toInt() and 0xFF))
        assertTrue("\"display\":1" in header, header)
        assertTrue(pool.view(s, SimulatorDevice.PHONE, 1))
        assertEquals(
          listOf(0),
          pool.sideDisplays(s, SimulatorDevice.PHONE).map { it.id },
          "a view on the glasses shows the phone's own beside it",
        )
      }

      test("a deferred watch waits off screen, then joins the live session with its fixture") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val fixture =
          kotlinx.serialization.json.Json.parseToJsonElement(
              """{"devices":{"watch":{"bluetooth":
             {"op":"connect","address":"00:11:22:33:44:55","name":"Buds"}}}}""",
            )
            .let { it as kotlinx.serialization.json.JsonObject }
        registry.putConfig("demo", SimulatorAppConfig(fixture = fixture))
        val s =
          assertIs<SimulatorSessions.Started.Ok>(
              pool.start(
                "demo",
                SimulatorMode.PAIRED,
                Kind.PAGE,
                Tier.OPERATOR,
                null,
                setups =
                  mapOf(
                    SimulatorDevice.WATCH to
                      SimulatorDeviceSetup(profile = "watch-small", sdk = 34),
                  ),
                deferred = setOf(SimulatorDevice.WATCH),
              ),
            )
            .session
        boot(s)
        val launch = runtime.launches.single { it.sessionId == s.id }
        assertEquals(setOf(SimulatorDevice.WATCH), launch.deferred)
        assertEquals("watch-small", launch.setups.getValue(SimulatorDevice.WATCH).profile)
        assertEquals(listOf(SimulatorDevice.PHONE), s.devices, "only the phone is on screen")
        assertEquals("waiting", s.status(now.get()).deviceStates["watch"])
        assertTrue(
          runtime.commands.none { it.sessionId == s.id && it.device == SimulatorDevice.WATCH },
          "nothing is sent to a watch that has not started",
        )

        val process = processOf(s)
        assertNull(pool.startDevice(s, SimulatorDevice.WATCH))
        awaitState(s, SimulatorDevice.WATCH, "starting")
        repeat(300) { if (process.started.isEmpty()) Thread.sleep(10) }
        assertEquals(listOf(SimulatorDevice.WATCH), process.started.toList())
        val lane = s.laneVersion.get()
        process.emit(
          SimulatorDevice.WATCH,
          kotlinx.serialization.json.buildJsonObject { put("event", JsonPrimitive("ready")) },
        )
        awaitState(s, SimulatorDevice.WATCH, "running")
        assertEquals(listOf(SimulatorDevice.PHONE, SimulatorDevice.WATCH), s.devices)
        assertTrue(s.laneVersion.get() > lane, "viewers are sent the new lane")
        assertTrue(s.displayOf(SimulatorDevice.WATCH)!!.round)
        assertTrue(
          runtime.commands.any {
            it.sessionId == s.id &&
              it.device == SimulatorDevice.WATCH &&
              it.command["cmd"] == JsonPrimitive("bluetooth")
          },
          "the watch's fixture runs when it starts",
        )
        assertNull(pool.startDevice(s, SimulatorDevice.WATCH), "a second ask changes nothing")
        assertEquals(1, process.started.size)
      }

      test("a deferred device that fails to start waits again, saying why") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s =
          assertIs<SimulatorSessions.Started.Ok>(
              pool.start(
                "demo",
                SimulatorMode.PAIRED,
                Kind.PAGE,
                Tier.OPERATOR,
                null,
                deferred = setOf(SimulatorDevice.WATCH),
              ),
            )
            .session
        boot(s)
        runtime.deviceStartFailure = "no room at /srv/simulator/state"
        assertNull(pool.startDevice(s, SimulatorDevice.WATCH))
        repeat(300) { if (s.deviceFailures.isEmpty()) Thread.sleep(10) }
        awaitState(s, SimulatorDevice.WATCH, "waiting")
        val reason = s.status(now.get()).deviceErrors.getValue("watch")
        assertTrue("/srv/simulator" !in reason, reason)
        assertEquals(SimulatorStage.LIVE, s.stage, "the phone runs on")
      }

      test("a device started later takes a boot slot, and a queued session waits for it") {
        pool(SimulatorSessions.Capacity(maxConcurrentBoots = 1, memoryBudgetMb = 100_000))
        val a = deferredWatch("a")
        boot(a)
        val process = processOf(a)
        assertNull(pool.startDevice(a, SimulatorDevice.WATCH))
        repeat(300) { if (process.started.isEmpty()) Thread.sleep(10) }
        assertEquals(listOf(SimulatorDevice.WATCH), process.started.toList())

        val b = start("b")
        Thread.sleep(100)
        assertEquals(SimulatorStage.QUEUED, b.stage, "the watch's boot holds the only slot")
        process.emit(
          SimulatorDevice.WATCH,
          kotlinx.serialization.json.buildJsonObject { put("event", JsonPrimitive("ready")) },
        )
        awaitState(a, SimulatorDevice.WATCH, "running")
        awaitStage(b, SimulatorStage.STARTING)
      }

      test("a device whose fixture failed after its first frame starts again on retry") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val fixture =
          kotlinx.serialization.json.Json.parseToJsonElement(
              """{"devices":{"watch":{"bluetooth":
             {"op":"connect","address":"00:11:22:33:44:55","name":"Buds"}}}}""",
            )
            .let { it as kotlinx.serialization.json.JsonObject }
        registry.putConfig("demo", SimulatorAppConfig(fixture = fixture))
        val s = deferredWatch()
        boot(s)
        val process = processOf(s)
        runtime.failing["bluetooth"] = "no adapter"
        assertNull(pool.startDevice(s, SimulatorDevice.WATCH))
        repeat(300) { if (process.started.isEmpty()) Thread.sleep(10) }
        process.emit(
          SimulatorDevice.WATCH,
          kotlinx.serialization.json.buildJsonObject { put("event", JsonPrimitive("ready")) },
        )
        repeat(300) { if (s.deviceFailures.isEmpty()) Thread.sleep(10) }
        awaitState(s, SimulatorDevice.WATCH, "waiting")

        runtime.failing.clear()
        assertNull(pool.startDevice(s, SimulatorDevice.WATCH))
        awaitState(s, SimulatorDevice.WATCH, "running")
        assertEquals(1, process.started.size, "the running watch is not started twice")
        assertTrue(s.deviceFailures.isEmpty())
      }

      test("device setups and deferrals are checked against the mode and the runtime") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        fun refused(
          mode: SimulatorMode,
          setups: Map<SimulatorDevice, SimulatorDeviceSetup> = emptyMap(),
          deferred: Set<SimulatorDevice> = emptySet(),
        ) =
          assertIs<SimulatorSessions.Started.Invalid>(
              pool.start(
                "demo",
                mode,
                Kind.PAGE,
                Tier.OPERATOR,
                null,
                setups = setups,
                deferred = deferred,
              ),
            )
            .code
        assertEquals(
          "simulator_devices_invalid",
          refused(SimulatorMode.PHONE, deferred = setOf(SimulatorDevice.PHONE)),
        )
        assertEquals(
          "simulator_devices_invalid",
          refused(SimulatorMode.PHONE, deferred = setOf(SimulatorDevice.WATCH)),
        )
        assertEquals(
          "simulator_devices_invalid",
          refused(
            SimulatorMode.PHONE,
            mapOf(SimulatorDevice.PHONE to SimulatorDeviceSetup("watch-small")),
          ),
        )
        assertEquals(
          "simulator_devices_invalid",
          refused(
            SimulatorMode.PHONE,
            mapOf(SimulatorDevice.PHONE to SimulatorDeviceSetup(sdk = 33)),
          ),
        )
      }

      test("boots wait their turn") {
        pool(SimulatorSessions.Capacity(maxConcurrentBoots = 1, memoryBudgetMb = 100_000))
        val a = start("a")
        val b = start("b")
        awaitStage(a, SimulatorStage.STARTING)
        assertEquals(SimulatorStage.QUEUED, b.stage)
        assertEquals(0, pool.queuePosition(b))
        assertTrue(b.status(now.get(), 0).label.contains("next in line"))
        boot(a)
        boot(b)
        assertNull(pool.queuePosition(b))
      }

      test("a hidden session pauses, and input wakes it") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        pool.attach(s)
        pool.visibility(s, false)
        now.addAndGet(11_000)
        pool.sweep()
        assertEquals(SimulatorStage.PAUSED, s.stage)
        assertTrue(processOf(s).paused, "frozen: no CPU while nobody looks")
        // A paused session serves its last frame rather than waking for a screenshot.
        pool.frame(s, SimulatorDevice.PHONE)
        assertTrue(processOf(s).paused)
        val tap =
          SimulatorControlPolicy.check(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"cmd":"tap","x":1,"y":1}""")
              .jsonObject(),
            s.devices,
            Tier.VIEWER,
          )
        pool.command(s, assertIs(tap))
        assertEquals(SimulatorStage.LIVE, s.stage)
        assertTrue(!processOf(s).paused)
      }

      test("a session is never frozen in the middle of a command") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        val release = java.util.concurrent.CountDownLatch(1)
        runtime.answers["wait"] = JsonPrimitive("waited")
        val slow =
          object : SimulatorProcess by processOf(s) {
            override fun command(
              device: SimulatorDevice,
              command: kotlinx.serialization.json.JsonObject,
              timeoutMillis: Long,
            ): kotlinx.serialization.json.JsonElement? {
              release.await()
              return JsonPrimitive("done")
            }
          }
        s.process = slow
        val wait =
          assertIs<SimulatorControlPolicy.Decision.Allowed>(
            SimulatorControlPolicy.check(
              kotlinx.serialization.json.Json.parseToJsonElement("""{"cmd":"wait","ms":10}""")
                .jsonObject(),
              s.devices,
              Tier.VIEWER,
            ),
          )
        val running = Thread { pool.command(s, wait) }.apply { start() }
        repeat(100) { if (s.inFlight.get() == 0) Thread.sleep(10) }
        now.addAndGet(10 * 60_000 - 1)
        pool.pause(s)
        pool.sweep()
        assertEquals(SimulatorStage.LIVE, s.stage, "a command is running")
        release.countDown()
        running.join(5_000)
        pool.pause(s)
        assertEquals(SimulatorStage.PAUSED, s.stage)
      }

      test("a visible session left alone pauses later, and one left long enough ends") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        pool.attach(s)
        now.addAndGet(60_000)
        pool.sweep()
        assertEquals(SimulatorStage.LIVE, s.stage, "someone may be reading it")
        now.addAndGet(70_000)
        pool.sweep()
        assertEquals(SimulatorStage.PAUSED, s.stage)
        now.addAndGet(10 * 60_000)
        pool.sweep()
        assertEquals(SimulatorStage.CLOSED, s.stage)
        assertTrue(runtime.processes.single().closed)
      }

      test("a session paused long enough has its process ended, even on screen") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        pool.attach(s)
        now.addAndGet(130_000)
        pool.sweep()
        assertEquals(SimulatorStage.PAUSED, s.stage)
        now.addAndGet(60_000)
        pool.sweep()
        assertEquals(SimulatorStage.PAUSED, s.stage, "a short pause keeps its memory: ~50 ms back")
        now.addAndGet(61_000)
        pool.sweep()
        assertEquals(SimulatorStage.HIBERNATED, s.stage)
        assertTrue(runtime.processes.single().closed, "stopped, not frozen")
      }

      test(
        "a signed-in launch left alone sleeps instead of ending, and its time asleep is not counted",
      ) {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start("owner")
        assertTrue(s.resumable)
        boot(s)
        pool.attach(s)
        pool.detach(s, wasVisible = true)
        now.addAndGet(61_000)
        pool.sweep()
        assertEquals(SimulatorStage.HIBERNATED, s.stage, "no viewer: asleep, not ended")
        val deadline = s.deadlineMillis
        // Hours later, well past its 15-minute limit: still there to come back to.
        now.addAndGet(3 * 3_600_000L)
        pool.sweep()
        assertEquals(SimulatorStage.HIBERNATED, s.stage)
        // Its page comes back: the same session wakes, with the time it slept added to its limit.
        pool.attach(s)
        assertEquals(deadline + 3 * 3_600_000L, s.deadlineMillis)
        boot(s)
        assertTrue(
          runtime.commands.any {
            it.sessionId == s.id && it.command["cmd"] == JsonPrimitive("startActivity")
          },
          "its screen is restored from its saved state",
        )
      }

      test("a sleeping launch nobody comes back to is ended after a day") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start("owner")
        boot(s)
        pool.attach(s)
        pool.detach(s, wasVisible = true)
        now.addAndGet(61_000)
        pool.sweep()
        assertEquals(SimulatorStage.HIBERNATED, s.stage)
        now.addAndGet(24 * 3_600_000L + 1)
        pool.sweep()
        assertEquals(SimulatorStage.CLOSED, s.stage)
      }

      test("an anonymous session left alone still ends") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        assertTrue(!s.resumable)
        boot(s)
        pool.attach(s)
        pool.detach(s, wasVisible = true)
        now.addAndGet(61_000)
        pool.sweep()
        assertEquals(SimulatorStage.CLOSED, s.stage)
      }

      test(
        "memory is made by hibernating the least recently used paused session, and restored on wake",
      ) {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 2_000, maxConcurrentBoots = 4))
        val a = start("a")
        boot(a)
        now.addAndGet(1_000)
        val b = start("b")
        boot(b)
        // Measured: 900 MB each, so a third does not fit beside them.
        rssMb = 900
        pool.sweep()
        pool.pause(a)
        pool.pause(b)
        val c = start("c")
        boot(c)
        assertEquals(SimulatorStage.HIBERNATED, a.stage, "a was idle longest")
        assertEquals(SimulatorStage.PAUSED, b.stage)
        assertEquals(1, a.hibernations.get())

        // Waking a: room is made from b, and a's activity comes back with its saved state.
        pool.wake(a)
        boot(a)
        assertEquals(SimulatorStage.HIBERNATED, b.stage)
        val restore =
          runtime.commands.last {
            it.sessionId == a.id && it.command["cmd"] == JsonPrimitive("startActivity")
          }
        assertEquals("c3RhdGU=", (restore.command["savedState"] as JsonPrimitive).content)
        assertEquals(
          "com.example.phone/com.example.phone.MainActivity",
          (restore.command["intent"] as kotlinx.serialization.json.JsonObject)["component"]!!.let {
            (it as JsonPrimitive).content
          },
        )
      }

      test("one pass admits every queued session that fits, counting each once") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 2_000, maxConcurrentBoots = 2))
        // A watch, so its measured size does not become the phone estimate b and c are charged.
        val big = start("big", SimulatorMode.WATCH)
        boot(big)
        rssMb = 1_900
        pool.sweep()
        pool.attach(big)
        val b = start("b")
        val c = start("c")
        assertEquals(SimulatorStage.QUEUED, b.stage)
        assertEquals(SimulatorStage.QUEUED, c.stage)
        // Freeing 1.9 GB makes room for both (900 MB each) and both boot slots: one pass admits
        // both.
        pool.close(big.id)
        assertTrue(b.stage.booting, "b is ${b.stage}")
        assertTrue(c.stage.booting, "c is ${c.stage}")
      }

      test("a session closed while it hibernates stays closed and cannot be woken") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        val saving = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val real = processOf(s)
        s.process =
          object : SimulatorProcess by real {
            override fun command(
              device: SimulatorDevice,
              command: kotlinx.serialization.json.JsonObject,
              timeoutMillis: Long,
            ): kotlinx.serialization.json.JsonElement? {
              saving.countDown()
              release.await()
              return real.command(device, command, timeoutMillis)
            }
          }
        pool.pause(s)
        val hibernating = Thread { pool.hibernate(s) }.apply { start() }
        assertTrue(saving.await(5, java.util.concurrent.TimeUnit.SECONDS))
        pool.close(s.id)
        release.countDown()
        hibernating.join(5_000)
        assertEquals(SimulatorStage.CLOSED, s.stage)
        val launches = runtime.launches.size
        pool.wake(s)
        Thread.sleep(200)
        assertEquals(SimulatorStage.CLOSED, s.stage)
        assertEquals(launches, runtime.launches.size, "a closed session never boots again")
      }

      test("only a paused session nobody is using is hibernated") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        assertEquals(false, pool.hibernate(s), "live")
        pool.attach(s)
        pool.pause(s)
        assertEquals(SimulatorStage.PAUSED, s.stage)
        assertEquals(false, pool.hibernate(s), "a page shows it")
        pool.detach(s, wasVisible = true)
        s.inFlight.incrementAndGet()
        assertEquals(false, pool.hibernate(s), "a command is running")
        s.inFlight.decrementAndGet()
        assertEquals(true, pool.hibernate(s))
        assertEquals(SimulatorStage.HIBERNATED, s.stage)
      }

      test("a candidate a viewer wakes is not hibernated, and nothing is admitted on its memory") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 2_000, maxConcurrentBoots = 4))
        val a = start("a")
        boot(a)
        val b = start("b")
        boot(b)
        rssMb = 900
        pool.sweep()
        pool.pause(a)
        pool.pause(b)
        // A viewer opens b again just as c asks for room: only a is free to reclaim, which is
        // enough.
        pool.attach(b)
        val c = start("c")
        boot(c)
        assertEquals(SimulatorStage.HIBERNATED, a.stage)
        assertEquals(SimulatorStage.LIVE, b.stage)
        // With a and b both in use, d cannot be given b's memory: it waits.
        pool.wake(a)
        val d = start("d")
        assertEquals(SimulatorStage.QUEUED, d.stage)
      }

      test("a session that does not fit and cannot make room waits") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 2_000, maxConcurrentBoots = 4))
        val a = start("a")
        boot(a)
        val b = start("b")
        boot(b)
        rssMb = 900
        pool.sweep()
        pool.attach(a)
        val c = start("c")
        assertEquals(SimulatorStage.QUEUED, c.stage, "a and b are live: nothing to reclaim")
        pool.close(b.id)
        awaitStage(c, SimulatorStage.STARTING)
      }

      test("a slow boot is not abandoned, but a live session nobody holds is") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        processOf(s)
        now.addAndGet(5 * 60_000)
        pool.sweep()
        assertEquals(SimulatorStage.STARTING, s.stage, "a cold conversion takes minutes")
        boot(s)
        now.addAndGet(61_000)
        pool.sweep()
        assertEquals(SimulatorStage.CLOSED, s.stage)
      }

      test("an apk an open session will boot again survives later uploads") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        val original = s.launch.apks.getValue(SimulatorDevice.PHONE)
        pool.pause(s)
        pool.hibernate(s)
        // The pool's own registry: its wiring is what keeps the file.
        registry.installApk(
          "demo",
          SimulatorDevice.PHONE,
          SimulatorFixtures.phoneApk("com.example.v2"),
        )
        registry.installApk(
          "demo",
          SimulatorDevice.PHONE,
          SimulatorFixtures.phoneApk("com.example.v3"),
        )
        assertTrue(original.isFile, "the hibernated session's build is kept")
        pool.close(s.id)
        registry.installApk(
          "demo",
          SimulatorDevice.PHONE,
          SimulatorFixtures.phoneApk("com.example.v4"),
        )
        registry.installApk(
          "demo",
          SimulatorDevice.PHONE,
          SimulatorFixtures.phoneApk("com.example.v4"),
        )
        assertTrue(!original.isFile, "and pruned by the next upload once the session has ended")
      }

      test("an owner's new session replaces their oldest") {
        pool(
          SimulatorSessions.Capacity(
            memoryBudgetMb = 100_000,
            maxPerOwner = 1,
            maxConcurrentBoots = 4,
          ),
        )
        val first = start("someone")
        val second = start("someone")
        assertEquals(SimulatorStage.CLOSED, first.stage)
        assertTrue(second.stage != SimulatorStage.CLOSED)
        val other = start("someone-else")
        assertTrue(other.stage != SimulatorStage.CLOSED)
      }

      test("a page's viewer sets a watch's network, unless the app is kept without one") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxConcurrentBoots = 8))
        fun sets(network: String, mode: SimulatorMode, kind: Kind): Boolean {
          registry.putConfig("demo", SimulatorAppConfig(network = network))
          val owner = "github:$network-$mode-$kind"
          val started = pool.start("demo", mode, kind, Tier.VIEWER, owner)
          return assertIs<SimulatorSessions.Started.Ok>(started).session.setsWatchNetwork
        }
        assertTrue(sets("wifi", SimulatorMode.PAIRED, Kind.PAGE))
        assertTrue(!sets("wifi", SimulatorMode.PHONE, Kind.PAGE), "no watch")
        assertTrue(!sets("wifi", SimulatorMode.PAIRED, Kind.EMBED), "an embed")
        assertTrue(!sets("offline", SimulatorMode.PAIRED, Kind.PAGE), "kept offline")
        assertTrue(!sets("captive", SimulatorMode.PAIRED, Kind.PAGE), "kept behind a portal")
      }

      test("guests are capped by account, one short session each, and never kept asleep") {
        pool(
          SimulatorSessions.Capacity(
            memoryBudgetMb = 100_000,
            maxConcurrentBoots = 8,
            maxGuestUsers = 3,
            guestSessionMinutes = 5,
          ),
        )
        val a = assertIs<SimulatorSessions.Started.Ok>(startGuest("github:a")).session
        assertEquals(now.get() + 5 * 60_000, a.deadlineMillis, "the app allows 15; a guest gets 5")
        assertTrue(!a.resumable, "a guest's idle session ends rather than sleeping for a day")
        assertIs<SimulatorSessions.Started.Ok>(startGuest("github:b"))
        assertIs<SimulatorSessions.Started.Ok>(startGuest("github:c"))
        val refused = assertIs<SimulatorSessions.Started.Busy>(startGuest("github:d"))
        assertTrue("3 guests" in refused.reason, refused.reason)
        // A guest already in reloads: their new session replaces their old one, and is not refused.
        val again = assertIs<SimulatorSessions.Started.Ok>(startGuest("github:a")).session
        assertEquals(SimulatorStage.CLOSED, a.stage)
        assertTrue(again.stage != SimulatorStage.CLOSED)
        // Members are not counted against the guests.
        start("github:member")
        assertEquals(3, pool.activeGuests())
        assertEquals(3, pool.capacityStatus().guestUsers)
        // Once a guest leaves, the next gets in.
        pool.close(again.id)
        assertIs<SimulatorSessions.Started.Ok>(startGuest("github:d"))
        // Switched off: every guest session ends.
        pool.closeGuests("guest access was switched off")
        assertEquals(0, pool.activeGuests())
        assertEquals(1, pool.all().count { !it.stage.ended })
      }

      test("a guest's paused session ends instead of sleeping, freeing its guest place") {
        pool(
          SimulatorSessions.Capacity(
            memoryBudgetMb = 100_000,
            maxConcurrentBoots = 4,
            maxGuestUsers = 1,
          ),
        )
        val g = assertIs<SimulatorSessions.Started.Ok>(startGuest("github:g")).session
        boot(g)
        pool.pause(g)
        assertTrue(pool.hibernate(g))
        assertEquals(SimulatorStage.CLOSED, g.stage)
        assertIs<SimulatorSessions.Started.Ok>(startGuest("github:other"))
      }

      test("a server with no guest places refuses every guest") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        assertIs<SimulatorSessions.Started.Busy>(startGuest("github:a"))
      }

      test("a member's session that would wait ends the oldest guest's instead") {
        pool(
          SimulatorSessions.Capacity(
            maxSessions = 2,
            memoryBudgetMb = 100_000,
            maxConcurrentBoots = 4,
            maxGuestUsers = 3,
          ),
        )
        val g1 = assertIs<SimulatorSessions.Started.Ok>(startGuest("github:g1")).session
        boot(g1)
        now.addAndGet(1_000)
        val g2 = assertIs<SimulatorSessions.Started.Ok>(startGuest("github:g2")).session
        boot(g2)
        // Another guest waits its turn, and ends nobody.
        val g3 = assertIs<SimulatorSessions.Started.Ok>(startGuest("github:g3")).session
        assertEquals(SimulatorStage.QUEUED, g3.stage)
        assertTrue(g1.stage != SimulatorStage.CLOSED && g2.stage != SimulatorStage.CLOSED)
        // A member does not wait behind guests, running or queued.
        val m = start("github:member")
        assertEquals(SimulatorStage.CLOSED, g1.stage, "the oldest guest gives way")
        assertTrue(g2.stage != SimulatorStage.CLOSED)
        awaitStage(m, SimulatorStage.STARTING)
        assertEquals(SimulatorStage.QUEUED, g3.stage, "the waiting guest still waits")
      }

      test("measurement replaces the estimate and is reported") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        assertEquals(900, pool.estimateMb("demo", SimulatorMode.PHONE))
        val s = start()
        boot(s)
        rssMb = 610
        pool.sweep()
        assertEquals(610, s.rssMb)
        assertEquals(610, pool.estimateMb("demo", SimulatorMode.PHONE))
        assertEquals(1_700, pool.estimateMb("demo", SimulatorMode.PAIRED))
        val capacity = pool.capacityStatus()
        assertEquals(1, capacity.live)
        assertEquals(610, capacity.memoryChargedMb)
      }

      test("an app bigger than the whole budget is refused outright") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 1_000))
        assertIs<SimulatorSessions.Started.Unavailable>(
          pool.start("demo", SimulatorMode.PAIRED, Kind.PAGE, Tier.OPERATOR, "x"),
        )
      }

      test("an app's memoryMb sets its heap and reserves its room in the budget") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 5_000, maxConcurrentBoots = 4))
        registry.putConfig("demo", SimulatorAppConfig(memoryMb = 2_048))
        val a = start("a")
        boot(a)
        assertEquals(2_048, a.launch.memoryMb)
        assertEquals("1536m", a.launch.maxHeap)
        // Measured far below what it reserves: it is still charged the reservation.
        rssMb = 500
        pool.sweep()
        assertEquals(2_048, pool.capacityStatus().memoryChargedMb)
        val b = start("b")
        boot(b)
        // Two reservations of 2 GB leave no room for a third in 5 GB, however little each measures.
        val c = start("c")
        Thread.sleep(100)
        assertEquals(SimulatorStage.QUEUED, c.stage)
      }

      test("memoryMb larger than the whole budget is refused outright") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 3_000))
        registry.putConfig("demo", SimulatorAppConfig(memoryMb = 2_048))
        val refused =
          assertIs<SimulatorSessions.Started.Unavailable>(
            pool.start("demo", SimulatorMode.PAIRED, Kind.PAGE, Tier.OPERATOR, "x"),
          )
        assertTrue("4096 MB" in refused.reason, refused.reason)
      }

      test("a simulator the out-of-memory killer ends fails the session saying so") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        rssMb = 784
        pool.sweep()
        val process = processOf(s)
        process.death =
          ee.schimke.composeai.simulator.launch.ProcessDeath.describe(
            137,
            ee.schimke.composeai.simulator.launch.OomCounters(machine = 3, cgroup = null),
            ee.schimke.composeai.simulator.launch.OomCounters(machine = 4, cgroup = null),
          )
        process.closed = true
        pool.sweep()
        assertEquals(SimulatorStage.FAILED, s.stage)
        assertEquals("simulator_out_of_memory", s.failureCode)
        val reason = s.failureReason!!
        assertTrue("ran out of memory" in reason && "784 MB" in reason, reason)
        assertEquals("simulator ended: exit 137 (SIGKILL), out of memory", s.diagnostics[0])
        assertTrue(s.diagnostics[1].startsWith("last measured memory: 784 MB"), s.diagnostics[1])
      }

      test("a simulator that ends with no known cause still just exited") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        processOf(s).closed = true
        pool.sweep()
        assertEquals("simulator_exited", s.failureCode)
        assertEquals("the simulator exited", s.failureReason)
      }

      test("an app's fixture is applied on each device before the session goes live") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val fixture =
          kotlinx.serialization.json.Json.parseToJsonElement(
              """{"battery":{"level":9},"devices":{"watch":{"bluetooth":
             {"op":"connect","address":"00:11:22:33:44:55","name":"Buds"}}}}""",
            )
            .let { it as kotlinx.serialization.json.JsonObject }
        registry.putConfig("demo", SimulatorAppConfig(fixture = fixture))
        val s = start(mode = SimulatorMode.PAIRED)
        boot(s)
        val sent =
          runtime.commands
            .filter { it.sessionId == s.id }
            .map {
              "${it.device.id}/${(it.command["cmd"] as kotlinx.serialization.json.JsonPrimitive).content}"
            }
        val fixtureSteps = listOf("phone/battery", "watch/battery", "watch/bluetooth")
        assertEquals(
          fixtureSteps,
          sent.filter { it.substringAfter('/') in setOf("battery", "bluetooth") },
        )
        // Before anything a viewer could send, and before the display is learnt.
        assertEquals(fixtureSteps, sent.take(3))
      }

      test("a fixture step the simulator refuses fails the session, with its reason redacted") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        registry.putConfig(
          "demo",
          SimulatorAppConfig(
            fixture =
              kotlinx.serialization.json.Json.parseToJsonElement("""{"battery":{"level":9}}""")
                as kotlinx.serialization.json.JsonObject,
          ),
        )
        runtime.failing["battery"] = "no battery at /srv/simulator/state/x"
        val s = start()
        processOf(s).ready()
        awaitStage(s, SimulatorStage.FAILED)
        assertEquals("simulator_fixture_failed", s.failureCode)
        assertTrue("\"battery\" on phone" in s.failureReason!!, s.failureReason)
        assertTrue("/srv/simulator" !in s.failureReason!!, s.failureReason)
      }

      test("an app's responders answer its Bluetooth traffic, in order and off the event thread") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        registry.putConfig(
          "demo",
          SimulatorAppConfig(
            responders =
              kotlinx.serialization.json.Json.parseToJsonElement(
                """[{"on": {"event": "gatt", "op": "write", "characteristic": "2A39"},
                 "send": [{"cmd": "battery", "level": 50}, {"cmd": "battery", "level": 51}]}]""",
              ) as kotlinx.serialization.json.JsonArray,
          ),
        )
        val s = start()
        boot(s)
        val write =
          kotlinx.serialization.json.Json.parseToJsonElement(
            """{"event":"gatt","op":"write","uuid":"2a39","value":"01"}""",
          ) as kotlinx.serialization.json.JsonObject
        processOf(s).emit(SimulatorDevice.PHONE, write)
        processOf(s).emit(SimulatorDevice.PHONE, write)
        fun levels() =
          runtime.commands
            .filter {
              it.sessionId == s.id && (it.command["cmd"] as JsonPrimitive).content == "battery"
            }
            .map { (it.command["level"] as JsonPrimitive).content }
        repeat(200) { if (levels().size < 4) Thread.sleep(10) }
        assertEquals(listOf("50", "51", "50", "51"), levels())
      }

      test("a paused session's responders send nothing, and do not wake it") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        registry.putConfig(
          "demo",
          SimulatorAppConfig(
            responders =
              kotlinx.serialization.json.Json.parseToJsonElement(
                """[{"on": {"event": "gatt"}, "send": [{"cmd": "battery", "level": 50}]}]""",
              ) as kotlinx.serialization.json.JsonArray,
          ),
        )
        val s = start()
        boot(s)
        pool.pause(s)
        assertEquals(SimulatorStage.PAUSED, s.stage)
        processOf(s)
          .emit(
            SimulatorDevice.PHONE,
            kotlinx.serialization.json.Json.parseToJsonElement("""{"event":"gatt"}""")
              as kotlinx.serialization.json.JsonObject,
          )
        Thread.sleep(300)
        assertTrue(
          runtime.commands.none {
            it.sessionId == s.id && (it.command["cmd"] as JsonPrimitive).content == "battery"
          },
        )
        assertEquals(SimulatorStage.PAUSED, s.stage)
        assertEquals(0, s.inFlight.get())
      }

      test("traffic while a session boots is answered, not dropped") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        registry.putConfig(
          "demo",
          SimulatorAppConfig(
            responders =
              kotlinx.serialization.json.Json.parseToJsonElement(
                """[{"once": true, "on": {"event": "gatt"}, "send": [{"cmd": "battery", "level": 50}]}]""",
              ) as kotlinx.serialization.json.JsonArray,
          ),
        )
        val s = start()
        val process = processOf(s)
        assertTrue(s.stage.booting || s.stage == SimulatorStage.QUEUED, "${s.stage}")
        process.emit(
          SimulatorDevice.PHONE,
          kotlinx.serialization.json.Json.parseToJsonElement("""{"event":"gatt"}""")
            as kotlinx.serialization.json.JsonObject,
        )
        fun answered() =
          runtime.commands.any {
            it.sessionId == s.id && (it.command["cmd"] as JsonPrimitive).content == "battery"
          }
        repeat(200) { if (!answered()) Thread.sleep(10) }
        assertTrue(answered(), "answered while booting")
        boot(s)
        assertEquals(0, s.inFlight.get())
      }

      test(
        "streaming frames skip unchanged pixels via ifNoneMatch and upgrade jpeg to png once settled",
      ) {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        val real = processOf(s)
        var screenDigest = "digest-1"
        val screenshotRequests = mutableListOf<kotlinx.serialization.json.JsonObject>()
        s.process =
          object : SimulatorProcess by real {
            override fun command(
              device: SimulatorDevice,
              command: kotlinx.serialization.json.JsonObject,
              timeoutMillis: Long,
            ): kotlinx.serialization.json.JsonElement? {
              if ((command["cmd"] as? JsonPrimitive)?.content == "screenshot") {
                screenshotRequests += command
                val ifNoneMatch = (command["ifNoneMatch"] as? JsonPrimitive)?.content
                if (ifNoneMatch == screenDigest) {
                  return kotlinx.serialization.json.Json.parseToJsonElement(
                    """{"unchanged":true,"digest":"$screenDigest","width":540,"height":960}""",
                  )
                }
                val fmt = (command["format"] as? JsonPrimitive)?.content ?: "png"
                val b64 = java.util.Base64.getEncoder().encodeToString(SimulatorFixtures.PNG)
                return kotlinx.serialization.json.Json.parseToJsonElement(
                  """{"codec":"$fmt","data":"$b64","digest":"$screenDigest","width":540,"height":960}""",
                )
              }
              return real.command(device, command, timeoutMillis)
            }
          }

        // Active motion after the initial boot frame: requests JPEG and records rawDigest.
        now.addAndGet(50)
        val f1 = pool.frame(s, SimulatorDevice.PHONE, format = "jpeg")!!
        assertEquals("jpeg", f1.codec)
        assertTrue(f1.rawDigest)
        assertEquals("jpeg", (screenshotRequests.last()["format"] as JsonPrimitive).content)
        assertTrue(pool.isActive(s, SimulatorDevice.PHONE))

        // Unchanged frame after interval: passes ifNoneMatch and reuses seq without re-sending
        // bytes.
        now.addAndGet(50)
        val f2 = pool.frame(s, SimulatorDevice.PHONE, format = "jpeg")!!
        assertEquals(f1.seq, f2.seq)
        assertEquals(
          screenDigest,
          (screenshotRequests.last()["ifNoneMatch"] as JsonPrimitive).content,
        )

        // Once quiet past SETTLE_UPGRADE_MILLIS, isActive turns false and PNG request omits
        // ifNoneMatch.
        now.addAndGet(SimulatorSessions.SETTLE_UPGRADE_MILLIS + 50)
        assertTrue(!pool.isActive(s, SimulatorDevice.PHONE))
        val f3 = pool.frame(s, SimulatorDevice.PHONE, format = "png")!!
        assertEquals("png", f3.codec)
        assertTrue(f3.seq > f1.seq)
        assertNull(screenshotRequests.last()["ifNoneMatch"])

        // Subsequent idle PNG poll passes ifNoneMatch and returns unchanged without bumping seq.
        now.addAndGet(2_000)
        val f4 = pool.frame(s, SimulatorDevice.PHONE, format = "png")!!
        assertEquals(f3.seq, f4.seq)
        assertEquals(
          screenDigest,
          (screenshotRequests.last()["ifNoneMatch"] as JsonPrimitive).content,
        )

        // When pixels change (e.g., fling animation), lastChangeAt keeps active cadence fast.
        screenDigest = "digest-2"
        now.addAndGet(2_000)
        val f5 = pool.frame(s, SimulatorDevice.PHONE, format = "png")!!
        assertTrue(f5.seq > f4.seq)
        assertEquals("png", f5.codec)
        assertEquals(pool.frameIntervalMillis, pool.frameIntervalFor(s))
        assertTrue(pool.isActive(s, SimulatorDevice.PHONE))

        // A subsequent active poll asking for JPEG on an unchanged PNG passes ifNoneMatch and keeps
        // the sharp PNG instead of downgrading it to a lossy JPEG.
        now.addAndGet(50)
        val f6 = pool.frame(s, SimulatorDevice.PHONE, format = "jpeg")!!
        assertEquals(f5.seq, f6.seq)
        assertEquals("png", f6.codec)
        assertEquals(
          screenDigest,
          (screenshotRequests.last()["ifNoneMatch"] as JsonPrimitive).content,
        )
      }

      test(
        "a moving screen streams as video that every viewer can follow, and rests as a new png",
      ) {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        val real = processOf(s)
        var screen = "a"
        val requests = mutableListOf<kotlinx.serialization.json.JsonObject>()
        s.process =
          object : SimulatorProcess by real {
            override fun command(
              device: SimulatorDevice,
              command: kotlinx.serialization.json.JsonObject,
              timeoutMillis: Long,
            ): kotlinx.serialization.json.JsonElement? {
              if ((command["cmd"] as? JsonPrimitive)?.content != "screenshot") {
                return real.command(device, command, timeoutMillis)
              }
              requests += command
              val format = (command["format"] as? JsonPrimitive)?.content ?: "png"
              val key = command["key"] != null
              return kotlinx.serialization.json.Json.parseToJsonElement(
                if ((command["ifNoneMatch"] as? JsonPrimitive)?.content == screen) {
                  """{"unchanged":true,"digest":"$screen","width":540,"height":960}"""
                } else {
                  """{"codec":"$format","data":"AAAA","digest":"$screen","width":540,"height":960,"key":$key}"""
                },
              )
            }
          }
        fun video(after: Long?) = pool.video(s, SimulatorDevice.PHONE, after)!!

        // The first unit is a key one.
        now.addAndGet(50)
        val first = video(null).single()
        assertTrue(first.key)
        assertEquals("h264", first.codec)

        // Nothing moved: nothing to send.
        now.addAndGet(50)
        assertEquals(emptyList(), video(first.seq))

        // One capture serves both viewers, the second of them a unit behind.
        screen = "b"
        now.addAndGet(50)
        val second = video(first.seq).single()
        assertTrue(!second.key)
        val asked = requests.size
        assertEquals(listOf(first, second), video(null))
        assertEquals(asked, requests.size)
        assertTrue(pool.isActive(s, SimulatorDevice.PHONE))

        // At rest it is an image: a new one, though this screen was an image before.
        now.addAndGet(SimulatorSessions.SETTLE_UPGRADE_MILLIS + 50)
        assertTrue(!pool.isActive(s, SimulatorDevice.PHONE))
        val rest = pool.frame(s, SimulatorDevice.PHONE)!!
        assertEquals("png", rest.codec)
        assertTrue(rest.seq > second.seq)
        assertTrue(!pool.isActive(s, SimulatorDevice.PHONE), "the image is no movement")

        // A touch that changes nothing makes no video of the screen the viewers have as an image.
        now.addAndGet(2_000)
        assertEquals(emptyList(), video(second.seq))
        screen = "c"
        now.addAndGet(2_000)
        assertEquals(1, video(second.seq).size)
        now.addAndGet(2_000)
        assertTrue(pool.frame(s, SimulatorDevice.PHONE)!!.seq > rest.seq)
      }

      test("a simulator that cannot encode video is asked once") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        now.addAndGet(50)
        // The fake answers every screenshot with a PNG, as a simulator older than video does.
        assertNull(pool.video(s, SimulatorDevice.PHONE, null))
        assertTrue(!s.supportsVideo)
        val asked = runtime.commands.size
        now.addAndGet(50)
        assertNull(pool.video(s, SimulatorDevice.PHONE, null))
        assertEquals(asked, runtime.commands.size)
      }

      test("a command that finishes during a screenshot invalidates the frame cache immediately") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        val real = processOf(s)
        var shots = 0
        s.process =
          object : SimulatorProcess by real {
            override fun command(
              device: SimulatorDevice,
              command: kotlinx.serialization.json.JsonObject,
              timeoutMillis: Long,
            ): kotlinx.serialization.json.JsonElement? {
              if ((command["cmd"] as? JsonPrimitive)?.content == "screenshot") {
                shots++
                if (shots == 1) {
                  // Simulate a command finishing on another thread while this screenshot is in
                  // flight,
                  // at the exact same clock tick.
                  s.dirtyVersion
                    .computeIfAbsent(device) { java.util.concurrent.atomic.AtomicLong() }
                    .incrementAndGet()
                }
                val b64 = java.util.Base64.getEncoder().encodeToString(SimulatorFixtures.PNG)
                return kotlinx.serialization.json.Json.parseToJsonElement(
                  """{"codec":"png","data":"$b64","digest":"d-$shots","width":540,"height":960}""",
                )
              }
              return real.command(device, command, timeoutMillis)
            }
          }

        now.addAndGet(50)
        val f1 = pool.frame(s, SimulatorDevice.PHONE)!!
        // Even without advancing the clock, the mid-flight command must bypass the half-interval
        // cache.
        val f2 = pool.frame(s, SimulatorDevice.PHONE)!!
        assertEquals(2, shots)
        assertTrue(f2.seq > f1.seq)

        // With no further commands and no clock advance, the next call hits the cache.
        val f3 = pool.frame(s, SimulatorDevice.PHONE)!!
        assertEquals(2, shots)
        assertEquals(f2.seq, f3.seq)
      }

      test("sessions fall back to png when an older simulator ignores format jpeg") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = start()
        boot(s)
        // Default FakeSimulatorRuntime ignores format and always returns png without codec.
        now.addAndGet(50)
        val f1 = pool.frame(s, SimulatorDevice.PHONE, format = "jpeg")!!
        assertEquals("png", f1.codec)
        assertTrue(!s.supportsJpeg)
        // Subsequent call within half-interval hits the cache instead of re-capturing.
        val countBefore =
          runtime.commands.count { (it.command["cmd"] as JsonPrimitive).content == "screenshot" }
        val f2 = pool.frame(s, SimulatorDevice.PHONE, format = "jpeg")!!
        assertEquals(f1.seq, f2.seq)
        val countAfter =
          runtime.commands.count { (it.command["cmd"] as JsonPrimitive).content == "screenshot" }
        assertEquals(countBefore, countAfter)
      }

      test("a build starts on the built-in Auth emulator unless its project says not") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        assertTrue(startBuild(null).launch.builtInFirebaseAuth)
        val project =
          SimulatorProjectConfig(repositoryId = 1, ownerId = 1, builtInFirebaseAuth = false)
        assertTrue(!startBuild(null, project).launch.builtInFirebaseAuth)
      }

      test("a build's start link opens on first boot as a view limited to the app's package") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = startBuild("demo://screen/settings")
        boot(s)
        val sent = startActivities().single()
        assertEquals(SimulatorDevice.PHONE, sent.device)
        assertEquals(
          """{"action":"android.intent.action.VIEW","data":"demo://screen/settings","package":"ee.demo"}""",
          sent.command["intent"].toString(),
        )
      }

      test(
        "a build without a start link opens at its launcher, and a link the app refuses still goes live",
      ) {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        boot(startBuild(null))
        assertTrue(startActivities().isEmpty())

        runtime.failing["startActivity"] = "no activity handles it"
        val s = startBuild("demo://nowhere")
        boot(s)
        assertEquals(SimulatorStage.LIVE, s.stage)
      }

      test("stderrHint skips ErrorReport shutdown summaries to surface the fatal crash") {
        val sessions = pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val hint =
          sessions.stderrHint(
            listOf(
              "[watch] Uncaught exception in thread \"main\":",
              "[watch] java.lang.IllegalStateException: watch boom",
              "[watch] \tat com.example.WatchApp.onCreate(WatchApp.kt:42)",
              "[watch] android-simulator: errors this run: 1 app",
              "[watch]   [app] FirebaseCrashlytics: Crashlytics was not started due to an exception: java.lang.NullPointerException",
              "[watch] android-simulator: dex-translator: {\"translator\":\"apksim\"}",
            ),
          )
        assertEquals(
          "[watch] Uncaught exception in thread \"main\": [watch] java.lang.IllegalStateException: watch boom",
          hint,
        )
      }

      test("boot learns display from ready event without sending a redundant info command") {
        val sessions = pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        val s = startBuild(null)
        awaitStage(s, SimulatorStage.STARTING)
        val process = processOf(s)
        now.addAndGet(150)
        process.emit(
          SimulatorDevice.PHONE,
          kotlinx.serialization.json.buildJsonObject {
            put("event", JsonPrimitive("startup"))
            put("phase", JsonPrimitive("launched"))
          },
        )
        now.addAndGet(600)
        process.emit(
          SimulatorDevice.PHONE,
          kotlinx.serialization.json.buildJsonObject {
            put("event", JsonPrimitive("ready"))
            put("width", JsonPrimitive(1080))
            put("height", JsonPrimitive(2400))
            put("round", JsonPrimitive(false))
            put(
              "startup",
              kotlinx.serialization.json.buildJsonObject {
                put("pooled", JsonPrimitive(true))
                put("bindWaitMs", JsonPrimitive(45))
                put("applicationMs", JsonPrimitive(320))
                put("firstActivityMs", JsonPrimitive(210))
                put("dexTranslator", JsonPrimitive("apksim"))
                put(
                  "dex",
                  kotlinx.serialization.json.buildJsonObject {
                    put("dexInitMs", JsonPrimitive(25))
                    put("diskCacheHits", JsonPrimitive(500))
                    put("translatedClasses", JsonPrimitive(0))
                    put("translateMs", JsonPrimitive(0))
                  },
                )
              },
            )
          },
        )
        awaitStage(s, SimulatorStage.LIVE)
        assertEquals(
          SimulatorSessions.Display(1080, 2400, false),
          s.displayOf(SimulatorDevice.PHONE),
        )
        assertTrue(
          runtime.commands.none { (it.command["cmd"] as? JsonPrimitive)?.content == "info" },
          "expected no redundant info command when ready already carried display dimensions",
        )
        val recent = sessions.recentLaunches().single()
        assertEquals(150L, recent.startingMs)
        assertEquals(45L, recent.bindWaitMs)
        assertEquals(320L, recent.applicationMs)
        assertEquals(210L, recent.firstActivityMs)
        assertEquals(25L, recent.dexInitMs)
        assertEquals(0L, recent.setupMs)
      }

      test("an adb session is of an account the app names, one device, and half an hour at most") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxGuestUsers = 1))
        assertEquals(403 to "simulator_adb_refused", refusal(startAdb()), "off by default")
        registry.putConfig("demo", adbConfig.copy(maxSessionMinutes = 120))
        val refused = 403 to "simulator_adb_refused"
        for (owner in listOf(null, "operator", "octocat", "github:mallory", "github:token_1")) {
          assertEquals(refused, refusal(startAdb(owner = owner)), "$owner")
        }
        assertEquals(refused, refusal(startAdb(kind = Kind.EMBED)))
        assertEquals(refused, refusal(startAdb(guest = true)))
        assertEquals(
          422 to "simulator_adb_refused",
          refusal(startAdb(mode = SimulatorMode.PAIRED)),
        )
        runtime.adbReason = "no jail"
        val unavailable = assertIs<SimulatorSessions.Started.Unavailable>(startAdb())
        assertEquals(
          "simulator_adb_unavailable" to "no jail",
          unavailable.code to unavailable.reason,
        )
        assertTrue(runtime.launches.isEmpty())

        runtime.adbReason = null
        val s = assertIs<SimulatorSessions.Started.Ok>(startAdb()).session
        boot(s)
        assertTrue(runtime.launches.single().adb)
        assertEquals(now.get() + 30 * 60_000L, s.deadlineMillis)
      }

      test("an adb connection keeps its session awake while it is used, then the session ends") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        registry.putConfig("demo", adbConfig.copy(maxSessionMinutes = 120))
        val s = assertIs<SimulatorSessions.Started.Ok>(startAdb()).session
        boot(s)
        val adb = pool.connectAdb(s)
        // Nobody looks at it, and nothing but adb touches it.
        repeat(4) {
          now.addAndGet(5 * 60_000)
          adb.received()
          pool.sweep()
          assertEquals(SimulatorStage.LIVE, s.stage)
        }
        adb.close()
        adb.close()
        // Alone, it is paused like any other, and then ended: what adb installed would not wake.
        now.addAndGet(60_000)
        pool.sweep()
        assertTrue(
          s.stage == SimulatorStage.CLOSED || s.stage == SimulatorStage.PAUSED,
          "${s.stage}",
        )
        now.addAndGet(3 * 60_000)
        pool.sweep()
        assertEquals(SimulatorStage.CLOSED, s.stage)
        assertNull(pool.get(s.id))
      }

      test("an adb connection with nothing said on it does not hold its session for ever") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000))
        registry.putConfig("demo", adbConfig.copy(maxSessionMinutes = 120))
        val s = assertIs<SimulatorSessions.Started.Ok>(startAdb()).session
        boot(s)
        pool.connectAdb(s).use {
          now.addAndGet(11 * 60_000)
          pool.sweep()
          assertEquals(SimulatorStage.CLOSED, s.stage)
        }
      }

      test("adb connections are few, counted, and only to an adb session") {
        pool(SimulatorSessions.Capacity(memoryBudgetMb = 100_000, maxPerOwner = 3))
        registry.putConfig("demo", adbConfig)
        val plain = start("operator")
        boot(plain)
        assertFailsWith<SimulatorCommandException> { pool.connectAdb(plain) }
        val s = assertIs<SimulatorSessions.Started.Ok>(startAdb()).session
        assertFailsWith<SimulatorCommandException>("still starting") { pool.connectAdb(s) }
        boot(s)
        val open = List(SimulatorSessions.MAX_ADB_CONNECTIONS) { pool.connectAdb(s) }
        assertFailsWith<SimulatorCommandException> { pool.connectAdb(s) }
        open.first().close()
        pool.connectAdb(s).close()
      }
    }
}

private class SimulatorSessionsFixture {
  val dir: Path = createTempDirectory()

  val now = AtomicLong(1_000_000)

  val runtime = FakeSimulatorRuntime().apply { bootEvents = false }

  var rssMb = 500L

  var defaultBackend: String? = null

  lateinit var pool: SimulatorSessions

  lateinit var registry: SimulatorAppRegistry

  fun tearDown() = pool.close()

  fun pool(capacity: SimulatorSessions.Capacity): SimulatorSessions {
    registry = SimulatorAppRegistry(File(dir.toFile(), "apps"), onLog = {})
    registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk())
    registry.installApk("demo", SimulatorDevice.WATCH, SimulatorFixtures.watchApk())
    pool =
      SimulatorSessions(
        registry,
        runtime,
        clock = now::get,
        capacity = capacity,
        sweepMillis = 3_600_000,
        meter = { ProcessMeter.Sample(rssMb, 1.0) },
        onLog = {},
        kept = kept,
        defaultBackend = defaultBackend,
      )
    return pool
  }

  val kept by lazy {
    SimulatorKeptData(
      File(dir.toFile(), "kept"),
      clock = now::get,
      signersOf = { null },
      onLog = {},
    )
  }

  fun archive(vararg files: Pair<String, String>): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    java.util.zip.ZipOutputStream(out).use { zip ->
      for ((name, text) in files) {
        zip.putNextEntry(java.util.zip.ZipEntry(name))
        zip.write(text.toByteArray())
      }
    }
    return out.toByteArray()
  }

  fun exports(data: String) = exports(data.toByteArray())

  fun exports(data: ByteArray) {
    val zip = java.util.Base64.getEncoder().encodeToString(data)
    runtime.answers["exportData"] =
      kotlinx.serialization.json.JsonObject(mapOf("zip" to JsonPrimitive(zip)))
  }

  fun keeping(account: String = "github:1", mode: SimulatorMode = SimulatorMode.PHONE) =
    assertIs<SimulatorSessions.Started.Ok>(
        pool.start("demo", mode, Kind.PAGE, Tier.VIEWER, account, keepAs = account),
      )
      .session

  fun restored(s: SimulatorSessions.Session): Map<SimulatorDevice, String> =
    processOf(s).launch.restoreData.mapValues { it.value.decodeToString() }

  fun ended(s: SimulatorSessions.Session): String? =
    pool.close(s.id)!!.get(5, java.util.concurrent.TimeUnit.SECONDS)

  fun start(owner: String? = null, mode: SimulatorMode = SimulatorMode.PHONE) =
    assertIs<SimulatorSessions.Started.Ok>(
        pool.start("demo", mode, Kind.PAGE, Tier.OPERATOR, owner),
      )
      .session

  fun awaitStage(s: SimulatorSessions.Session, stage: SimulatorStage) {
    repeat(200) {
      if (s.stage == stage) return
      Thread.sleep(10)
    }
    error("${s.id} is ${s.stage}, never $stage")
  }

  fun processOf(s: SimulatorSessions.Session): FakeSimulatorRuntime.Process {
    repeat(200) {
      runtime.processes
        .firstOrNull { it.launch.sessionId == s.id && !it.closed }
        ?.let {
          return it
        }
      Thread.sleep(10)
    }
    error("no process for ${s.id}")
  }

  fun boot(s: SimulatorSessions.Session) {
    processOf(s).ready()
    awaitStage(s, SimulatorStage.LIVE)
  }

  fun startOn(
    backend: String?,
    mode: SimulatorMode = SimulatorMode.PHONE,
    kind: Kind = Kind.PAGE,
    setups: Map<SimulatorDevice, SimulatorDeviceSetup> = emptyMap(),
  ) = pool.start("demo", mode, kind, Tier.VIEWER, "github:me", setups = setups, backend = backend)

  fun awaitState(s: SimulatorSessions.Session, device: SimulatorDevice, state: String) {
    repeat(300) {
      if (s.deviceStates()[device] == state) return
      Thread.sleep(10)
    }
    error("${device.id} is ${s.deviceStates()[device]}, never $state")
  }

  fun deferredWatch(owner: String? = null) =
    assertIs<SimulatorSessions.Started.Ok>(
        pool.start(
          "demo",
          SimulatorMode.PAIRED,
          Kind.PAGE,
          Tier.OPERATOR,
          owner,
          deferred = setOf(SimulatorDevice.WATCH),
        ),
      )
      .session

  fun startGuest(owner: String): SimulatorSessions.Started =
    pool.start("demo", SimulatorMode.PHONE, Kind.PAGE, Tier.VIEWER, owner, guest = true)

  fun kotlinx.serialization.json.JsonElement.jsonObject() =
    this as kotlinx.serialization.json.JsonObject

  fun startBuild(
    startLink: String?,
    project: SimulatorProjectConfig = SimulatorProjectConfig(repositoryId = 1, ownerId = 1),
  ): SimulatorSessions.Session {
    val apk =
      File(dir.toFile(), "phone.apk").apply { writeBytes(SimulatorFixtures.phoneApk("ee.demo")) }
    val build =
      SimulatorBuildRecord(
        buildId = "B".repeat(22),
        project = "yschimke/demo",
        pr = 1,
        publisher = "yschimke",
        visibility = "write",
        createdAtEpochMillis = now.get(),
        expiresAtEpochMillis = now.get() + 3_600_000,
        apks = listOf(SimulatorApkV1("phone", "ee.demo", "0".repeat(64), apk.length(), now.get())),
        modes = listOf("phone"),
        archiveSha256 = "0".repeat(64),
        startLink = startLink,
      )
    return assertIs<SimulatorSessions.Started.Ok>(
        pool.startBuild(
          build = build,
          project = project,
          mode = SimulatorMode.PHONE,
          apks = mapOf(SimulatorDevice.PHONE to apk),
          tier = Tier.VIEWER,
          ownerKey = "github:yschimke",
          startLink = startLink,
        ),
      )
      .session
  }

  fun startActivities() =
    runtime.commands.filter { (it.command["cmd"] as JsonPrimitive).content == "startActivity" }

  fun startAdb(
    kind: Kind = Kind.PAGE,
    owner: String? = "github:octocat",
    guest: Boolean = false,
    mode: SimulatorMode = SimulatorMode.PHONE,
  ) =
    pool.start(
      "demo",
      mode,
      kind,
      Tier.VIEWER,
      owner,
      guest = guest,
      adb = true,
    )

  val adbConfig = SimulatorAppConfig(adb = true, adbUsers = listOf("octocat"))

  fun refusal(started: SimulatorSessions.Started) =
    assertIs<SimulatorSessions.Started.Invalid>(started).let { it.status to it.code }
}

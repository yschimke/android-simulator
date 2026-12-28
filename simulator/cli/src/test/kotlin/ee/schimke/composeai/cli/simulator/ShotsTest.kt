package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

val ShotsTest by testSuite {
  testFixture { ShotsFixture() } asContextForEach
    {
      test("a manifest's shots and configurations are read") {
        val m = manifest(twoConfigs)

        assertEquals("2026-06-01T09:30:00Z", m.clock)
        assertEquals("UTC", m.timeZone)
        assertEquals(File(dir, "goldens"), m.goldens)
        assertEquals(listOf("phone", "german"), m.configs.map { it.name })
        assertEquals(
          ShotConfig("phone", widthDp = 411, heightDp = 914, densityDpi = 420),
          m.configs[0],
        )
        assertEquals(
          ShotConfig("german", locale = "de-DE", night = true, fontScale = 1.5, animations = true),
          m.configs[1],
        )
        val (settings, conferences) = m.shots
        assertEquals(
          """{"component":".SettingsActivity","extras":{"faulty":true}}""",
          settings.intent().toString(),
        )
        assertEquals(ShotsManifest.DEFAULT_SETTLE_MS, settings.settleMs)
        assertEquals(
          """{"component":"androidx.compose.ui.tooling.PreviewActivity",""" +
            """"extras":{"composable":"com.example.MainActivityKt.ConferencesPreview"}}""",
          conferences.intent().toString(),
        )
        assertEquals(listOf("phone"), conferences.configs)
        assertEquals(0, conferences.settleMs)
        assertEquals(4, conferences.golden.tolerance)
      }

      test("a manifest without configs or a clock has one default config and a fixed clock") {
        val m = manifest("shots:\n  - name: main\n    activity: .MainActivity")

        assertEquals(listOf(ShotConfig("default")), m.configs)
        assertEquals(ShotsManifest.DEFAULT_CLOCK, m.clock)
        assertNull(manifest("clock: host\nshots:\n  - name: main\n    activity: .Main").clock)
      }

      test("a manifest's mistakes are named") {
        fun error(yaml: String) =
          assertFailsWith<IllegalArgumentException> { manifest(yaml) }.message!!

        assertTrue("shots" in error("apk: app.apk"))
        assertTrue("one of activity and preview" in error("shots:\n  - name: a"))
        assertTrue(
          "one of activity and preview" in
            error("shots:\n  - name: a\n    activity: .A\n    preview: b.C"),
        )
        assertTrue(
          "named twice" in
            error("shots:\n  - name: a\n    activity: .A\n  - name: a\n    activity: .B"),
        )
        assertTrue(
          "no such config 'tv'" in
            error("shots:\n  - name: a\n    activity: .A\n    configs: [tv]"),
        )
        assertTrue("has no 'activty'" in error("shots:\n  - name: a\n    activty: .A"))
        assertTrue("letters, digits" in error("shots:\n  - name: a/b\n    activity: .A"))
        assertTrue(
          "has no 'dpi'" in
            error("configs:\n  p:\n    dpi: 3\nshots:\n  - name: a\n    activity: .A"),
        )
      }

      test("each shot is drawn at a stopped clock, settled, and taken when still") {
        val backend = FakeBackend()
        runner(manifest(twoConfigs), backend, update = true).run()

        val phone = backend.log.filter { it.startsWith("phone ") }.map { it.removePrefix("phone ") }
        assertEquals("launch clock=2026-06-01T09:30:00Z tz=UTC", phone[0])
        // Animations are off for this configuration: the three scales, before any screen.
        assertEquals(
          ShotsRunner.ANIMATION_SCALES,
          phone.subList(1, 4).map {
            Json.parseToJsonElement(it.removePrefix("settings "))
              .jsonObject["key"]!!
              .jsonPrimitive
              .content
          },
        )
        assertEquals(
          listOf("clock", "startActivity", "wait", "clock", "wait", "screenshot"),
          phone.subList(4, 10).map { it.substringBefore(' ') },
        )
        assertEquals(
          """clock {"time":"2026-06-01T09:30:00Z","timeZone":"UTC","frozen":true}""",
          phone[4],
        )
        assertTrue(""""forceStop":true""" in phone[5])
        assertEquals("""clock {"advanceMs":3000}""", phone[7])
        // settleMs 0: the clock is not moved on.
        assertEquals(
          listOf("clock", "startActivity", "wait", "screenshot", "close"),
          phone.subList(10, phone.size).map { it.substringBefore(' ') },
        )
        // The german configuration keeps animations, and has only the shot that is not phone-only.
        val german = backend.log.filter { it.startsWith("german ") }
        assertFalse(german.any { " settings " in it })
        assertEquals(1, german.count { " screenshot " in it })
      }

      test("goldens are recorded per backend and configuration, then compared") {
        val m = manifest(twoConfigs)

        val first = runner(m, FakeBackend()).run()
        // A missing golden is recorded and the shot fails, so a first run can't pass by recording.
        assertFalse(first.passed)
        assertEquals(listOf("recorded", "recorded", "recorded"), first.results.map { it.status })
        assertTrue(File(dir, "goldens/fake/phone/settings.png").isFile)
        assertTrue(File(dir, "goldens/fake/phone/conferences.png").isFile)
        assertTrue(File(dir, "goldens/fake/german/settings.png").isFile)

        val second = runner(m, FakeBackend()).run()
        assertTrue(second.passed)
        assertEquals(listOf("passed", "passed", "passed"), second.results.map { it.status })

        // Another backend has goldens of its own: this one's are not compared with it.
        val other = runner(m, FakeBackend(name = "other")).run()
        assertEquals(listOf("recorded", "recorded", "recorded"), other.results.map { it.status })
        assertTrue(File(dir, "goldens/other/phone/settings.png").isFile)
      }

      test("a changed frame fails with a diff, and --update-goldens accepts it") {
        val m = manifest(twoConfigs)
        runner(m, FakeBackend(), update = true).run()

        val red = FakeBackend(colour = { _, _, _ -> 0xFFFF0000.toInt() })
        val changed = runner(m, red).run()
        assertFalse(changed.passed)
        val settings = changed.results.first { it.id == "phone.settings" }
        assertEquals("failed", settings.status)
        assertTrue(settings.diff!!.isFile)
        assertEquals(File(dir, "out/diff/phone/goldens/settings.diff.png"), settings.diff)

        val updated = runner(m, red, update = true).run()
        assertTrue(updated.passed)
        assertEquals(setOf("updated"), updated.results.map { it.status }.toSet())
        assertTrue(runner(m, red).run().passed)
      }

      test("index json lists the frames in order and report json their results") {
        val report = runner(manifest(twoConfigs), FakeBackend(), update = true).run()

        val index = Json.parseToJsonElement(File(dir, "out/index.json").readText()).jsonArray
        assertEquals(
          listOf(
            "phone.settings" to "Settings (phone)",
            "phone.conferences" to "conferences (phone)",
            "german.settings" to "Settings (german)",
          ),
          index.map {
            it.jsonObject["id"]!!.jsonPrimitive.content to
              it.jsonObject["title"]!!.jsonPrimitive.content
          },
        )
        index.forEach {
          assertTrue(File(dir, "out/${it.jsonObject["id"]!!.jsonPrimitive.content}.png").isFile)
        }
        val json = Json.parseToJsonElement(File(dir, "out/report.json").readText()).jsonObject
        assertEquals(JsonPrimitive("fake"), json["backend"])
        assertEquals(JsonPrimitive(true), json["passed"])
        assertEquals(3, (json["shots"] as JsonArray).size)
        assertEquals(64, report.results.first().sha256!!.length)
      }

      test("a frame that differs between runs is unstable") {
        val m = manifest(twoConfigs)
        val stable = FakeBackend()
        assertTrue(runner(m, stable, update = true, runs = 3).run().passed)
        // Every configuration is started once per run.
        assertEquals(6, stable.log.count { " launch " in it })
        assertFalse(File(dir, "out").list()!!.any { ".run" in it })

        // The second launch of the phone configuration (launch 3: phone, german, phone) draws
        // the settings screen in another colour.
        val flaky =
          FakeBackend(
            colour = { config, component, launch ->
              if (launch == 3 && component == ".SettingsActivity") 0xFF00FF00.toInt()
              else 0xFF000000.toInt() or (config + component).hashCode().and(0xFFFFFF)
            },
          )
        val report = runner(m, flaky, out = "flaky", runs = 2).run()
        assertFalse(report.passed)
        assertEquals(
          mapOf(
            "phone.settings" to "unstable",
            "phone.conferences" to "passed",
            "german.settings" to "passed",
          ),
          report.results.associate { it.id to it.status },
        )
        assertTrue(File(dir, "flaky/phone.settings.run2.png").isFile)
      }

      test("a simulator that does not start in a later run is those shots' error") {
        val m = manifest(twoConfigs)
        runner(m, FakeBackend(), update = true).run()

        // Launches: phone, german, then phone again for run 2, which fails.
        val report = runner(m, FakeBackend(failingLaunch = 3), runs = 2).run()

        assertFalse(report.passed)
        assertEquals(
          mapOf(
            "phone.settings" to "error",
            "phone.conferences" to "error",
            "german.settings" to "passed",
          ),
          report.results.associate { it.id to it.status },
        )
        assertEquals(
          "run 2: the app did not start: no display",
          report.results.first { it.id == "phone.settings" }.detail,
        )
      }

      test("a backend without clock or settings still draws, with a warning said once") {
        val backend = FakeBackend(unsupported = setOf("clock", "settings", "wait"))
        val report = runner(manifest(twoConfigs), backend, update = true).run()

        assertTrue(report.passed)
        assertEquals(4, report.warnings.size)
        assertTrue(report.warnings.any { "could not set the clock" in it })
        assertTrue(report.warnings.any { "could not move the clock on" in it })
        assertTrue(report.warnings.any { "could not turn animations off" in it })
        assertTrue(report.warnings.any { "could not wait for a still screen" in it })
      }

      test("a screen that does not start is that shot's error, and the others are drawn") {
        val m =
          manifest(
            "shots:\n  - name: missing\n    activity: .Missing\n  - name: main\n    activity: .Main",
          )
        val report = runner(m, FakeBackend(), update = true).run()

        assertFalse(report.passed)
        val missing = report.results.first { it.shot == "missing" }
        assertEquals("error", missing.status)
        assertEquals("startActivity: no such activity", missing.detail)
        assertEquals("updated", report.results.first { it.shot == "main" }.status)
        val index = Json.parseToJsonElement(File(dir, "out/index.json").readText()).jsonArray
        assertEquals(1, index.size)
      }

      test("a sized configuration is a display of its own, and another changes the form factor's") {
        fun launch(config: ShotConfig) = RobolectricShotsBackend.launchQualifiers(config)
        fun over(config: ShotConfig) = RobolectricShotsBackend.overrides(config)

        val default = ShotConfig("default")
        assertNull(launch(default))
        assertEquals(emptyList(), over(default))

        val sized = ShotConfig("p", 360, 640, 320, locale = "de-DE", night = true)
        assertEquals("de-rDE-w360dp-h640dp-night-320dpi", launch(sized))
        assertEquals(emptyList(), over(sized))
        assertEquals("w411dp-h914dp-420dpi", launch(ShotConfig("p", 411, 914, 420)))

        // A locale or night alone leaves the size, density and shape (a watch's) as they were.
        val german = ShotConfig("p", locale = "de-DE", night = true)
        assertNull(launch(german))
        assertEquals(listOf("+de-rDE", "+night"), over(german))
        assertEquals(
          listOf("+fr", "+notnight"),
          over(ShotConfig("p", locale = "fr", night = false)),
        )
        assertEquals(listOf("+b+sr+Latn+RS"), over(ShotConfig("p", locale = "sr-Latn-RS")))

        // The configuration's own qualifiers are the display; locale and night apply over them.
        val own =
          ShotConfig("p", widthDp = 1, night = true, qualifiers = "w227dp-h227dp-round-watch")
        assertEquals("w227dp-h227dp-round-watch", launch(own))
        assertEquals(listOf("+night"), over(own))

        // apksim starts in all of them.
        fun aglose(config: ShotConfig) = AgloseShotsBackend.launchDisplay(config)
        assertNull(aglose(default))
        assertEquals(launch(sized), aglose(sized))
        assertEquals("de-rDE-night", aglose(german))
      }
    }
}

private class ShotsFixture {
  val dir: File = Files.createTempDirectory("shots-test").toFile()

  val apk = File(dir, "app.apk").apply { writeText("apk") }

  fun manifest(yaml: String): ShotsManifest =
    ShotsManifest.parse(ScenarioRunner.parseDocument(yaml.trimIndent(), json = false), dir)

  val twoConfigs =
    """
    clock: "2026-06-01T09:30:00Z"
    configs:
      phone:
        widthDp: 411
        heightDp: 914
        densityDpi: 420
      german:
        locale: de-DE
        night: true
        fontScale: 1.5
        animations: true
    shots:
      - name: settings
        title: Settings
        activity: .SettingsActivity
        extras:
          faulty: true
      - name: conferences
        preview: com.example.MainActivityKt.ConferencesPreview
        configs: [phone]
        settleMs: 0
        tolerance: 4
    """

  fun runner(
    manifest: ShotsManifest,
    backend: ShotsBackend,
    out: String = "out",
    update: Boolean = false,
    runs: Int = 1,
  ) = ShotsRunner(manifest, backend, apk, File(dir, out), update = update, runs = runs)
}

/** A device that records what it is sent and draws a frame from the screen it was last shown. */
private class FakeDevice(
  private val config: ShotConfig,
  private val unsupported: Set<String>,
  private val colour: (config: String, component: String, launch: Int) -> Int,
  private val launch: Int,
  val log: MutableList<String>,
) : ShotsDevice {
  private var component = ""

  override fun command(cmd: String, args: JsonObject): JsonObject {
    log += "${config.name} $cmd $args"
    if (cmd in unsupported) throw ShotsCommandException(cmd, "unknown command: $cmd")
    when (cmd) {
      "startActivity" -> {
        val intent = args["intent"]!!.jsonObject
        component =
          intent["extras"]?.jsonObject?.get("composable")?.jsonPrimitive?.content
            ?: intent["component"]!!.jsonPrimitive.content
        if (component == ".Missing") throw ShotsCommandException(cmd, "no such activity")
      }
      "wait" -> return buildJsonObject { put("still", true) }
      "screenshot" -> {
        val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
        val argb = colour(config.name, component, launch)
        for (x in 0 until 4) for (y in 0 until 4) image.setRGB(x, y, argb)
        ImageIO.write(image, "png", File(args["path"]!!.jsonPrimitive.content))
      }
    }
    return JsonObject(emptyMap())
  }

  override fun close() {
    log += "${config.name} close"
  }
}

private class FakeBackend(
  override val name: String = "fake",
  private val unsupported: Set<String> = emptySet(),
  private val colour: (String, String, Int) -> Int = { config, component, _ ->
    0xFF000000.toInt() or (config + component).hashCode().and(0xFFFFFF)
  },
  /** The launch, counted from one, that fails. */
  private val failingLaunch: Int = 0,
) : ShotsBackend {
  val log = mutableListOf<String>()
  private var launches = 0

  override fun launch(apk: File, config: ShotConfig, clock: String?, timeZone: String) =
    FakeDevice(config, unsupported, colour, ++launches, log).also {
      check(launches != failingLaunch) { "no display" }
      log += "${config.name} launch clock=$clock tz=$timeZone"
    }
}

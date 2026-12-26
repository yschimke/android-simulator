package ee.schimke.composeai.simulator.sysui

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

val StatusBarRendererTest by testSuite {
  testFixture { StatusBarRendererFixture() } asContextForEach
    {
      test("the time is the devices clock running from where it was set") {
        assertEquals("9:30", StatusBarValues.time(clock, noon, is24Hour = false))
        assertEquals("9:31", StatusBarValues.time(clock, noon + 60_000L, is24Hour = false))
        val frozen = JsonObject(clock + buildJsonObject { put("frozen", true) })
        assertEquals("09:30", StatusBarValues.time(frozen, noon + 3_600_000L, is24Hour = true))
      }

      test("the radios and charging are the apps and the level the worlds") {
        fun flag(v: Map<String, RcNamedValue>, k: String) =
          (v.getValue(k) as RcNamedValue.BooleanValue).value
        val wifi = StatusBarValues.of(battery(80), radios(wifi = true), clock, 0, noon)
        assertTrue(flag(wifi, StatusBarDocument.WIFI))
        assertTrue(!flag(wifi, StatusBarDocument.CELLULAR), "on Wi-Fi, no mobile network")
        val mobile = StatusBarValues.of(battery(80), radios(cellular = true), clock, 0, noon)
        assertTrue(
          flag(mobile, StatusBarDocument.CELLULAR) && !flag(mobile, StatusBarDocument.WIFI),
        )
        val flying = StatusBarValues.of(battery(80), radios(airplane = true), clock, 0, noon)
        assertTrue(flag(flying, StatusBarDocument.AIRPLANE))
        assertTrue(
          !flag(flying, StatusBarDocument.WIFI) && !flag(flying, StatusBarDocument.CELLULAR),
        )
        // Wi-Fi turned back on in airplane mode: the app's bar shows both, and so does the host's.
        val flyingOnWifi =
          StatusBarValues.of(battery(80), radios(wifi = true, airplane = true), clock, 0, noon)
        assertTrue(
          flag(flyingOnWifi, StatusBarDocument.AIRPLANE) &&
            flag(flyingOnWifi, StatusBarDocument.WIFI),
        )
        val charging = StatusBarValues.of(battery(40, "ac"), radios(charging = true), null, 0, noon)
        assertTrue(flag(charging, StatusBarDocument.CHARGING))
        // Plugged in but not charging, as the app's BatteryManager has it: the host's bar agrees.
        val held = StatusBarValues.of(battery(40, "ac"), radios(charging = false), null, 0, noon)
        assertTrue(!flag(held, StatusBarDocument.CHARGING), "the app's charging, not the plug")
        assertEquals(
          40f,
          (charging.getValue(StatusBarDocument.BATTERY) as RcNamedValue.FloatValue).value,
        )
      }

      test("draws the bar and redraws it as the world changes") {
        StatusBarRenderer(width = 1080, height = 63, density = 2.625f).use { renderer ->
          val calm =
            renderer.render(StatusBarValues.of(battery(80), radios(wifi = true), clock, 0, noon))
          val calmPng = save(calm, "calm")
          assertTrue(drawn(calm) > 20, "the bar drew something")
          val busy =
            renderer.render(
              StatusBarValues.of(battery(9), radios(airplane = true), clock, 3, noon),
            )
          val busyPng = save(busy, "busy")
          assertNotEquals(calmPng.toList(), busyPng.toList(), "new values, a new bar")
          val dark =
            renderer.render(
              StatusBarValues.of(battery(80), radios(wifi = true), clock, 0, noon, dark = true),
            )
          save(dark, "dark")
        }
      }

      test("a tall bar keeps its contents size and centres it") {
        val values = StatusBarValues.of(battery(80), radios(wifi = true), clock, 0, noon)
        val standard =
          StatusBarRenderer(width = 1080, height = 63, density = 2.625f).use {
            rows(it.render(values))
          }
        val tall =
          StatusBarRenderer(width = 1080, height = 126, density = 2.625f).use {
            rows(it.render(values))
          }
        assertEquals(
          (standard.last - standard.first).toDouble(),
          (tall.last - tall.first).toDouble(),
          2.0,
          "the same size",
        )
        val middle = (tall.first + tall.last) / 2.0
        assertEquals(63.0, middle, 3.0, "centred in the tall bar")
      }

      test("the content stays clear of a cutout") {
        val values = StatusBarValues.of(battery(80), radios(wifi = true), clock, 0, noon)
        // A punch hole at the left, as `contentPx` reports it: the clock starts past it.
        StatusBarRenderer(width = 1080, height = 63, density = 2.625f, content = 300..1038).use {
          val columns = columns(it.render(values))
          assertTrue(columns.first >= 300, "clear of the cutout: ${columns.first}")
          assertTrue(columns.last <= 1038, "inside the end: ${columns.last}")
        }
      }

      test("the text follows the devices font scale") {
        val values = StatusBarValues.of(battery(80), radios(wifi = true), clock, 0, noon)
        // The clock, alone in the bar's left half: its glyphs' height grows with the text.
        fun clockHeight(fontScale: Float) =
          StatusBarRenderer(width = 1080, height = 126, density = 2.625f, fontScale = fontScale)
            .use {
              val clock = rows(it.render(values), 0 until 540)
              clock.last - clock.first
            }
        val ratio = clockHeight(1.5f).toDouble() / clockHeight(1f)
        assertEquals(1.5, ratio, 0.1, "the clock grows with the font scale")
      }
    }
}

private class StatusBarRendererFixture {
  val noon = 1_780_315_200_000L // 2026-06-01T12:00:00Z

  val clock = buildJsonObject {
    put("wallMillis", noon - 2 * 3_600_000L - 30 * 60_000L) // 09:30 UTC
    put("at", noon)
    put("rate", 1.0)
    put("frozen", false)
    put("timeZone", "UTC")
    put("autoTime", false)
  }

  fun battery(level: Int, plugged: String = "none") = buildJsonObject {
    put("level", level)
    put("plugged", plugged)
    put("health", "good")
    put("present", true)
    put("powerSave", false)
  }

  /** An app's `statusBar` answer: the radios its network model resolved, and whether it charges. */
  fun radios(
    wifi: Boolean = false,
    cellular: Boolean = false,
    airplane: Boolean = false,
    charging: Boolean = false,
  ) = buildJsonObject {
    put("wifi", wifi)
    put("cellular", cellular)
    put("airplane", airplane)
    put("charging", charging)
  }

  /** The first and last columns that draw anything. */
  fun columns(image: Image): IntRange {
    val bitmap = Bitmap.makeFromImage(image)
    val drawn =
      (0 until bitmap.width).filter { x ->
        (0 until bitmap.height).any { y -> (bitmap.getColor(x, y) ushr 24) != 0 }
      }
    image.close()
    return drawn.first()..drawn.last()
  }

  /** The first and last rows that draw anything, [within] those columns. */
  fun rows(image: Image, within: IntRange? = null): IntRange {
    val bitmap = Bitmap.makeFromImage(image)
    val drawn =
      (0 until bitmap.height).filter { y ->
        (within ?: 0 until bitmap.width).any { x -> (bitmap.getColor(x, y) ushr 24) != 0 }
      }
    image.close()
    return drawn.first()..drawn.last()
  }

  fun save(image: Image, name: String): ByteArray {
    val png = image.encodeToData(EncodedImageFormat.PNG)!!.bytes
    val dir = File(System.getProperty("sysui.render.dir", "build/sysui-render"))
    dir.mkdirs()
    File(dir, "$name.png").writeBytes(png)
    return png
  }

  /** How many sampled pixels are not transparent. */
  fun drawn(image: Image): Int {
    val bitmap = Bitmap.makeFromImage(image)
    var n = 0
    for (y in 0 until bitmap.height step 4) for (x in 0 until bitmap.width step 4) {
      if ((bitmap.getColor(x, y) ushr 24) != 0) n++
    }
    return n
  }
}

/**
 * What the host pays to draw a bar with no app running (`SIMULATOR_SYSUI_WORLD.md`, step 6): the
 * first bar in a fresh JVM (Skia's natives, Compose, the document), then each one after. Written to
 * `sysui.render.dir`/boot.txt; asserts nothing about the numbers.
 */
val StatusBarBootTest by testSuite {
  test("measures the first bar and the next") {
    val runtime = Runtime.getRuntime()
    fun rss() =
      java.io
        .File("/proc/self/status")
        .takeIf { it.exists() }
        ?.readLines()
        ?.firstOrNull { it.startsWith("VmRSS") }
        ?.filter(Char::isDigit)
        ?.toLong()
    val before = rss()
    val start = System.nanoTime()
    val values =
      StatusBarValues.of(null, null, null, 2, nowMillis = 1_780_315_200_000L, dark = false)
    val lines = mutableListOf<String>()
    StatusBarRenderer(width = 1080, height = 63, density = 2.625f).use { renderer ->
      renderer.render(values).close()
      lines += "first bar ms: ${(System.nanoTime() - start) / 1_000_000}"
      val next = System.nanoTime()
      repeat(10) { renderer.render(values).close() }
      lines += "next bar ms: ${(System.nanoTime() - next) / 10_000_000.0}"
      val flying = System.nanoTime()
      val airplane = buildJsonObject {
        put("mode", "offline")
        put("airplane", true)
      }
      renderer.render(StatusBarValues.of(null, airplane, null, 2, 1_780_315_200_000L)).close()
      lines += "airplane bar ms: ${(System.nanoTime() - flying) / 1_000_000}"
    }
    System.gc()
    lines += "heap used MB: ${(runtime.totalMemory() - runtime.freeMemory()) / (1 shl 20)}"
    val after = rss()
    if (before != null && after != null) {
      lines += "RSS MB: ${before / 1024} before, ${after / 1024} after"
    }
    val dir = java.io.File(System.getProperty("sysui.render.dir", "build/sysui-render"))
    dir.mkdirs()
    java.io.File(dir, "boot.txt").writeText(lines.joinToString("\n") + "\n")
  }
}

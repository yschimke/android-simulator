package ee.schimke.composeai.simulator.sysui

import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

class StatusBarRendererTest {
  private val noon = 1_780_315_200_000L // 2026-06-01T12:00:00Z

  private val clock = buildJsonObject {
    put("wallMillis", noon - 2 * 3_600_000L - 30 * 60_000L) // 09:30 UTC
    put("at", noon)
    put("rate", 1.0)
    put("frozen", false)
    put("timeZone", "UTC")
    put("autoTime", false)
  }

  private fun battery(level: Int, plugged: String = "none") = buildJsonObject {
    put("level", level)
    put("plugged", plugged)
    put("health", "good")
    put("present", true)
    put("powerSave", false)
  }

  private fun network(mode: String, airplane: Boolean = false) = buildJsonObject {
    put("mode", mode)
    put("airplane", airplane)
    put("wifi", true)
    put("associated", true)
    put("data", true)
  }

  @Test
  fun theTimeIsTheDevicesClockRunningFromWhereItWasSet() {
    assertEquals("9:30", StatusBarValues.time(clock, noon))
    assertEquals("9:31", StatusBarValues.time(clock, noon + 60_000L))
    val frozen24 =
      JsonObject(
        clock +
          buildJsonObject {
            put("frozen", true)
            put("is24Hour", true)
          },
      )
    assertEquals("09:30", StatusBarValues.time(frozen24, noon + 3_600_000L))
  }

  @Test
  fun theRadiosFollowTheNetworkPart() {
    fun flag(v: Map<String, RcNamedValue>, k: String) =
      (v.getValue(k) as RcNamedValue.BooleanValue).value
    val wifi = StatusBarValues.of(battery(80), network("wifi"), clock, 0, noon)
    assertTrue(flag(wifi, StatusBarDocument.WIFI))
    assertTrue(!flag(wifi, StatusBarDocument.CELLULAR), "on Wi-Fi, no mobile network")
    val mobile = StatusBarValues.of(battery(80), network("cellular"), clock, 0, noon)
    assertTrue(flag(mobile, StatusBarDocument.CELLULAR) && !flag(mobile, StatusBarDocument.WIFI))
    val flying = StatusBarValues.of(battery(80), network("wifi", airplane = true), clock, 0, noon)
    assertTrue(flag(flying, StatusBarDocument.AIRPLANE))
    assertTrue(!flag(flying, StatusBarDocument.WIFI) && !flag(flying, StatusBarDocument.CELLULAR))
    val charging = StatusBarValues.of(battery(40, "ac"), null, null, 0, noon)
    assertTrue(flag(charging, StatusBarDocument.CHARGING))
    val full = StatusBarValues.of(battery(100, "ac"), null, null, 0, noon)
    assertTrue(flag(full, StatusBarDocument.CHARGING), "a full battery on its charger charges")
  }

  @Test
  fun drawsTheBarAndRedrawsItAsTheWorldChanges() {
    StatusBarRenderer(width = 1080, density = 2.625f).use { renderer ->
      assertEquals(63, renderer.height)
      val calm = renderer.render(StatusBarValues.of(battery(80), network("wifi"), clock, 0, noon))
      val calmPng = save(calm, "calm")
      assertTrue(drawn(calm) > 20, "the bar drew something")
      val busy =
        renderer.render(
          StatusBarValues.of(battery(9), network("cellular", airplane = true), clock, 3, noon),
        )
      val busyPng = save(busy, "busy")
      assertNotEquals(calmPng.toList(), busyPng.toList(), "new values, a new bar")
      val dark =
        renderer.render(
          StatusBarValues.of(battery(80), network("wifi"), clock, 0, noon, dark = true),
        )
      save(dark, "dark")
    }
  }

  private fun save(image: Image, name: String): ByteArray {
    val png = image.encodeToData(EncodedImageFormat.PNG)!!.bytes
    val dir = File(System.getProperty("sysui.render.dir", "build/sysui-render"))
    dir.mkdirs()
    File(dir, "$name.png").writeBytes(png)
    return png
  }

  /** How many sampled pixels are not transparent. */
  private fun drawn(image: Image): Int {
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
class StatusBarBootTest {
  @Test
  fun measuresTheFirstBarAndTheNext() {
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
    StatusBarRenderer(width = 1080, density = 2.625f).use { renderer ->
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

package ee.schimke.composeai.cli.simulator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HostUiScaleTest {
  private fun scale(
    os: String = "Linux",
    env: Map<String, String> = mapOf("DISPLAY" to ":0"),
    property: String? = null,
    dpi: Double? = 144.0,
  ) =
    HostUiScale.scale(
      osName = os,
      env = env::get,
      property = { if (it == HostUiScale.PROPERTY) property else null },
      xftDpi = { dpi },
    )

  @Test
  fun `a fractional Xft dpi becomes the UI scale, rounded to a quarter`() {
    assertEquals("1.5", scale(dpi = 144.0))
    assertEquals("1.25", scale(dpi = 120.0))
    assertEquals("1.75", scale(dpi = 170.0))
    assertEquals("2", scale(dpi = 192.0))
  }

  @Test
  fun `100 percent, no dpi, no display or another OS leave Java's choice`() {
    assertNull(scale(dpi = 96.0))
    assertNull(scale(dpi = null))
    assertNull(scale(env = emptyMap()))
    assertNull(scale(os = "Mac OS X"))
    assertNull(scale(os = "Windows 11"))
  }

  @Test
  fun `a scale already chosen is kept`() {
    assertNull(scale(property = "1"))
    assertNull(scale(env = mapOf("DISPLAY" to ":0", "GDK_SCALE" to "2")))
    assertNull(scale(env = mapOf("DISPLAY" to ":0", "J2D_UISCALE" to "1.5")))
  }

  @Test
  fun `the override wins, and 1 turns it off`() {
    assertEquals("1.5", scale(env = mapOf(HostUiScale.ENV to "1.5"), dpi = null))
    assertEquals("1", scale(env = mapOf("DISPLAY" to ":0", HostUiScale.ENV to "1")))
    assertNull(scale(env = mapOf(HostUiScale.ENV to "huge")))
  }

  @Test
  fun `Xft dpi is read from xrdb's output`() {
    assertEquals(
      144.0,
      HostUiScale.parseXftDpi("Xft.antialias:\t1\nXft.dpi:\t144\nXft.hinting:\t1\n"),
    )
    assertNull(HostUiScale.parseXftDpi("Xcursor.size:\t24\n"))
  }
}

package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** How the host's scale splits into the whole number Java uses and the fraction the windows add. */
val HostUiScaleTest by testSuite {
  testFixture { HostUiScaleFixture() } asContextForEach
    {
      test("a 150 percent desktop is Java at 1 and the windows at 1_5") {
        assertEquals(1 to 1.5, plan(dpi = 144.0))
      }

      test("a 250 percent desktop is Java at 2 and the windows at 1_25") {
        assertEquals(2 to 1.25, plan(dpi = 240.0))
      }

      test("a whole-number scale needs no extra") {
        assertEquals(2 to 1.0, plan(dpi = 192.0))
      }

      test("100 percent leaves Java alone") {
        assertNull(plan(dpi = 96.0))
        assertNull(plan(dpi = null))
      }

      test("a scale the user chose wins") {
        assertNull(plan(env = x11 + ("GDK_SCALE" to "2")))
        assertNull(plan(env = x11 + ("J2D_UISCALE" to "2")))
        assertNull(plan(uiScale = "2"))
      }

      test("the override replaces what the desktop reports") {
        assertEquals(1 to 1.25, plan(env = x11 + (HostUiScale.ENV_OVERRIDE to "1.25"), dpi = 192.0))
        assertNull(plan(env = x11 + (HostUiScale.ENV_OVERRIDE to "1"), dpi = 144.0))
      }

      test("only on Linux with a display") {
        assertNull(plan(os = "Mac OS X"))
        assertNull(plan(os = "Windows 11"))
        assertNull(plan(env = emptyMap()))
      }

      test("xrdb's Xft_dpi is read") {
        assertEquals(
          144.0,
          HostUiScale.parseXftDpi("Xcursor.size:\t24\nXft.dpi:\t144\nXft.hinting:\t1\n"),
        )
        assertNull(HostUiScale.parseXftDpi("Xcursor.size:\t24\n"))
      }

      test("a bad extra factor is none") {
        assertEquals(1.5, HostUiScale.parseExtra("1.5000"))
        assertEquals(1.0, HostUiScale.parseExtra(null))
        assertEquals(1.0, HostUiScale.parseExtra("0.5"))
        assertEquals(1.0, HostUiScale.parseExtra("x"))
      }

      test("a phone too tall at 150 percent shrinks to the screen, keeping its shape") {
        // 1920 x 1080 less a 40-point panel, the window's frame and menu: 1000 points tall.
        val fitted =
          DesktopWindow.fitDp(412, 732, 1900, 1000, railDp = 44, statusDp = 24, extra = 1.5)!!
        assertEquals(1000.0 / 1.5 - 24, fitted.height.toDouble(), 1.0)
        assertEquals(412.0 / 732, fitted.width.toDouble() / fitted.height, 0.01)
      }

      test("a phone that fits keeps its size") {
        assertNull(
          DesktopWindow.fitDp(412, 732, 1900, 1000, railDp = 44, statusDp = 24, extra = 1.0),
        )
      }
    }
}

private class HostUiScaleFixture {
  val x11 = mapOf("DISPLAY" to ":0")

  fun plan(
    env: Map<String, String> = x11,
    os: String = "Linux",
    uiScale: String? = null,
    dpi: Double? = 144.0,
  ) = HostUiScale.plan(env, os, uiScale) { dpi }
}

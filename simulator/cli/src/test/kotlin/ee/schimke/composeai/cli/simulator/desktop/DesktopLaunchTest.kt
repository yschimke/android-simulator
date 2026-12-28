package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.awt.event.KeyEvent
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val DesktopLaunchTest by testSuite {
  test("the device's density follows the screen's scale") {
    assertEquals("w412dp-h732dp-mdpi", DesktopLaunch.qualifiers(1.0))
    assertEquals("w412dp-h732dp-xhdpi", DesktopLaunch.qualifiers(2.0))
    assertEquals("w412dp-h732dp-hdpi", DesktopLaunch.qualifiers(1.5))
    assertEquals("w412dp-h732dp-200dpi", DesktopLaunch.qualifiers(1.25))
  }

  test("the simulator streams frames to the file") {
    val properties = DesktopLaunch.properties(File("/tmp/x/frames"))
    assertEquals("true", properties["robolectric.recordVideo"])
    assertEquals("/tmp/x/frames", properties["robolectric.videoPath"])
    assertEquals("true", properties["composeai.simulator.desktop"])
  }

  test("keys that type nothing are pressed, with Ctrl for shortcuts") {
    assertEquals(KeyMapping.Key("DEL"), KeyMapping.key(KeyEvent.VK_BACK_SPACE, false))
    assertEquals(KeyMapping.Key("BACK"), KeyMapping.key(KeyEvent.VK_ESCAPE, false))
    assertEquals(KeyMapping.Key("V", listOf("ctrl")), KeyMapping.key(KeyEvent.VK_V, true))
    // Shift goes with them: a selection extends, focus goes back, a redo is Ctrl+Shift+Z.
    assertEquals(
      KeyMapping.Key("DPAD_LEFT", listOf("shift")),
      KeyMapping.key(KeyEvent.VK_LEFT, false, shift = true),
    )
    assertEquals(
      KeyMapping.Key("TAB", listOf("shift")),
      KeyMapping.key(KeyEvent.VK_TAB, false, true),
    )
    assertEquals(
      KeyMapping.Key("Z", listOf("ctrl", "shift")),
      KeyMapping.key(KeyEvent.VK_Z, true, shift = true),
    )
    // A letter is typed (keyTyped), not pressed.
    assertNull(KeyMapping.key(KeyEvent.VK_V, false))
    assertNull(KeyMapping.key(KeyEvent.VK_F5, true))
    assertTrue(KeyMapping.typeable('é'))
    assertFalse(KeyMapping.typeable('\b'))
  }
}

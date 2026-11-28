package ee.schimke.composeai.cli.simulator.desktop

import java.awt.event.KeyEvent
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopLaunchTest {

  @Test
  fun `the device's density follows the screen's scale`() {
    assertEquals("w412dp-h732dp-mdpi", DesktopLaunch.qualifiers(1.0))
    assertEquals("w412dp-h732dp-xhdpi", DesktopLaunch.qualifiers(2.0))
    assertEquals("w412dp-h732dp-hdpi", DesktopLaunch.qualifiers(1.5))
    assertEquals("w412dp-h732dp-200dpi", DesktopLaunch.qualifiers(1.25))
  }

  @Test
  fun `the simulator streams frames to the file`() {
    val properties = DesktopLaunch.properties(File("/tmp/x/frames"))
    assertEquals("true", properties["robolectric.recordVideo"])
    assertEquals("/tmp/x/frames", properties["robolectric.videoPath"])
    assertEquals("true", properties["composeai.simulator.desktop"])
  }

  @Test
  fun `keys that type nothing are pressed, with Ctrl for shortcuts`() {
    assertEquals(KeyMapping.Key("DEL"), KeyMapping.key(KeyEvent.VK_BACK_SPACE, false))
    assertEquals(KeyMapping.Key("BACK"), KeyMapping.key(KeyEvent.VK_ESCAPE, false))
    assertEquals(KeyMapping.Key("V", "ctrl"), KeyMapping.key(KeyEvent.VK_V, true))
    // A letter is typed (keyTyped), not pressed.
    assertNull(KeyMapping.key(KeyEvent.VK_V, false))
    assertNull(KeyMapping.key(KeyEvent.VK_F5, true))
    assertTrue(KeyMapping.typeable('é'))
    assertFalse(KeyMapping.typeable('\b'))
  }
}

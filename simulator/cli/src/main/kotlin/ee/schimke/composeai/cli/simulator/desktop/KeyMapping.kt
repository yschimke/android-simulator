package ee.schimke.composeai.cli.simulator.desktop

import java.awt.event.KeyEvent

/**
 * Desktop keys as the simulator's `key` command names them. Characters are typed with `text`
 * (`keyTyped`, so the host's layout and input method decide what a key means); only keys that type
 * nothing are mapped here.
 */
internal object KeyMapping {

  private val CTRL = listOf("ctrl")

  /**
   * An Android key, by its `KEYCODE_` name, with the modifiers it is pressed with (`key`'s meta).
   */
  data class Key(val name: String, val meta: List<String> = emptyList())

  /**
   * The Android key for AWT's [keyCode], pressed with the platform's shortcut modifier (Ctrl, or ⌘
   * on macOS) when [shortcut] and with Shift when [shift], so Shift+arrows extend a selection and
   * Shift+Tab moves focus back; null for a key the simulator should not hear, or one that types a
   * character instead.
   */
  fun key(keyCode: Int, shortcut: Boolean, shift: Boolean = false): Key? =
    base(keyCode, shortcut)?.let { if (shift) it.copy(meta = it.meta + "shift") else it }

  private fun base(keyCode: Int, shortcut: Boolean): Key? {
    if (shortcut) {
      // Android's text fields take these from a hardware keyboard with Ctrl held.
      return when (keyCode) {
        KeyEvent.VK_A -> Key("A", CTRL)
        KeyEvent.VK_C -> Key("C", CTRL)
        KeyEvent.VK_V -> Key("V", CTRL)
        KeyEvent.VK_X -> Key("X", CTRL)
        KeyEvent.VK_Z -> Key("Z", CTRL)
        KeyEvent.VK_Y -> Key("Y", CTRL)
        else -> null
      }
    }
    return when (keyCode) {
      KeyEvent.VK_ENTER -> Key("ENTER")
      KeyEvent.VK_BACK_SPACE -> Key("DEL")
      KeyEvent.VK_DELETE -> Key("FORWARD_DEL")
      KeyEvent.VK_TAB -> Key("TAB")
      KeyEvent.VK_LEFT -> Key("DPAD_LEFT")
      KeyEvent.VK_RIGHT -> Key("DPAD_RIGHT")
      KeyEvent.VK_UP -> Key("DPAD_UP")
      KeyEvent.VK_DOWN -> Key("DPAD_DOWN")
      KeyEvent.VK_HOME -> Key("MOVE_HOME")
      KeyEvent.VK_END -> Key("MOVE_END")
      KeyEvent.VK_PAGE_UP -> Key("PAGE_UP")
      KeyEvent.VK_PAGE_DOWN -> Key("PAGE_DOWN")
      // A desktop app's Escape is the nearest thing to Back.
      KeyEvent.VK_ESCAPE -> Key("BACK")
      else -> null
    }
  }

  /** Whether [c], from `keyTyped`, is text to type rather than a control character. */
  fun typeable(c: Char): Boolean = c != KeyEvent.CHAR_UNDEFINED && !Character.isISOControl(c)
}

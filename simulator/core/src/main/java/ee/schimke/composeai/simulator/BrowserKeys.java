package ee.schimke.composeai.simulator;

import android.view.KeyEvent;

/**
 * Android key codes as the page of the device's browser hears them: the DOM {@code key} and {@code
 * code} and the Windows virtual key code {@code Input.dispatchKeyEvent} takes, for the keys that
 * are not text (a printable key is typed as its character instead), and the editing command of a
 * Ctrl / Meta shortcut.
 */
final class BrowserKeys {

  /** A key that is not text. */
  static final class Key {
    final String key;
    final String code;
    final int windowsCode;

    Key(String key, String code, int windowsCode) {
      this.key = key;
      this.code = code;
      this.windowsCode = windowsCode;
    }
  }

  /** The key [keyCode] is, or null when it types a character (or is none the page hears). */
  static Key of(int keyCode) {
    switch (keyCode) {
      case KeyEvent.KEYCODE_ENTER:
      case KeyEvent.KEYCODE_NUMPAD_ENTER:
        return new Key("Enter", "Enter", 13);
      case KeyEvent.KEYCODE_DEL:
        return new Key("Backspace", "Backspace", 8);
      case KeyEvent.KEYCODE_FORWARD_DEL:
        return new Key("Delete", "Delete", 46);
      case KeyEvent.KEYCODE_TAB:
        return new Key("Tab", "Tab", 9);
      case KeyEvent.KEYCODE_ESCAPE:
        return new Key("Escape", "Escape", 27);
      case KeyEvent.KEYCODE_DPAD_LEFT:
        return new Key("ArrowLeft", "ArrowLeft", 37);
      case KeyEvent.KEYCODE_DPAD_UP:
        return new Key("ArrowUp", "ArrowUp", 38);
      case KeyEvent.KEYCODE_DPAD_RIGHT:
        return new Key("ArrowRight", "ArrowRight", 39);
      case KeyEvent.KEYCODE_DPAD_DOWN:
        return new Key("ArrowDown", "ArrowDown", 40);
      case KeyEvent.KEYCODE_MOVE_HOME:
        return new Key("Home", "Home", 36);
      case KeyEvent.KEYCODE_MOVE_END:
        return new Key("End", "End", 35);
      case KeyEvent.KEYCODE_PAGE_UP:
        return new Key("PageUp", "PageUp", 33);
      case KeyEvent.KEYCODE_PAGE_DOWN:
        return new Key("PageDown", "PageDown", 34);
      default:
        return null;
    }
  }

  /** The editing command Ctrl / Meta with [keyCode] runs, or null. */
  static String command(int keyCode) {
    switch (keyCode) {
      case KeyEvent.KEYCODE_A:
        return "selectAll";
      case KeyEvent.KEYCODE_C:
        return "copy";
      case KeyEvent.KEYCODE_V:
        return "paste";
      case KeyEvent.KEYCODE_X:
        return "cut";
      case KeyEvent.KEYCODE_Z:
        return "undo";
      default:
        return null;
    }
  }

  /** The lower-case letter of a letter key. */
  static String letter(int keyCode) {
    return String.valueOf((char) ('a' + keyCode - KeyEvent.KEYCODE_A));
  }

  /** The Windows virtual key code of a letter key ({@code VK_A} is 65). */
  static int windowsLetter(int keyCode) {
    return 'A' + keyCode - KeyEvent.KEYCODE_A;
  }

  private BrowserKeys() {}
}

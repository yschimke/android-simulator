package ee.schimke.composeai.simulator.shadows;

import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowKeyCharacterMap;

/**
 * Robolectric's key map, with the one rule of a device's ({@code Generic.kcm}: {@code ctrl, alt,
 * meta: none}) it leaves out: a key held with Ctrl, Alt or Meta has no character. Robolectric gave
 * Ctrl+A an {@code 'a'}, so Compose's text fields typed the letter instead of taking the shortcut
 * (select all, copy, paste, undo), which a desktop keyboard ({@code android-simulator --desktop})
 * sends all the time.
 */
@Implements(KeyCharacterMap.class)
public class SimulatorShadowKeyCharacterMap extends ShadowKeyCharacterMap {

  private static final int CHORD =
      KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON | KeyEvent.META_META_ON;

  @Implementation
  protected static char nativeGetCharacter(long ptr, int keyCode, int metaState) {
    if ((metaState & CHORD) != 0) return 0;
    return ShadowKeyCharacterMap.nativeGetCharacter(ptr, keyCode, metaState);
  }
}

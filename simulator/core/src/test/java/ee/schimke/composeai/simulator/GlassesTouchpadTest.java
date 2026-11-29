package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import org.junit.Test;

public class GlassesTouchpadTest {

  @Test
  public void theArrowKeysSwipeAndEnterOrSpaceTaps() {
    assertEquals("swipe_forward", GlassesTouchpad.gestureForKey(KeyEvent.VK_RIGHT, 0));
    assertEquals("swipe_backward", GlassesTouchpad.gestureForKey(KeyEvent.VK_LEFT, 0));
    assertEquals("swipe_up", GlassesTouchpad.gestureForKey(KeyEvent.VK_UP, 0));
    assertEquals("swipe_down", GlassesTouchpad.gestureForKey(KeyEvent.VK_DOWN, 0));
    assertEquals("tap", GlassesTouchpad.gestureForKey(KeyEvent.VK_ENTER, 0));
    assertEquals("tap", GlassesTouchpad.gestureForKey(KeyEvent.VK_SPACE, 0));
  }

  @Test
  public void otherKeysAndShortcutsStayKeys() {
    assertNull(GlassesTouchpad.gestureForKey(KeyEvent.VK_A, 0));
    assertNull(GlassesTouchpad.gestureForKey(KeyEvent.VK_ESCAPE, 0));
    assertNull(GlassesTouchpad.gestureForKey(KeyEvent.VK_RIGHT, InputEvent.SHIFT_DOWN_MASK));
    assertNull(GlassesTouchpad.gestureForKey(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK));
  }

  @Test
  public void eachKeysGestureIsAStroke() {
    for (int key : new int[] {KeyEvent.VK_RIGHT, KeyEvent.VK_LEFT, KeyEvent.VK_UP, KeyEvent.VK_DOWN}) {
      float[] stroke = GlassesTouchpad.gesture(GlassesTouchpad.gestureForKey(key, 0));
      assertEquals(4, stroke.length);
    }
    float[] forward = GlassesTouchpad.gesture("swipe_forward");
    assertEquals(220f, forward[2] - forward[0], 0);
  }
}

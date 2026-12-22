package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import java.nio.ByteBuffer;
import org.junit.Test;

public class WidgetOperationsTest {

  /** A header as Glance Wear writes it: a width, an empty description, and [profiles]. */
  private static byte[] document(int magic, int profiles) {
    return ByteBuffer.allocate(43)
        .put((byte) 0)
        .putInt(magic << 16 | 1)
        .putInt(1)
        .putInt(0)
        .putInt(3)
        .putShort((short) 5)
        .putShort((short) 4)
        .putInt(320)
        .putShort((short) (3 << 10 | 9))
        .putShort((short) 4)
        .putInt(0)
        .putShort((short) 14)
        .putShort((short) 4)
        .putInt(profiles)
        .putShort((short) 0x7F7F)
        .array();
  }

  @Test
  public void aWearWidgetIsReadWithAndroidXsOperationsToo() {
    byte[] original = document(0x048C, 2048);
    byte[] before = original.clone();
    byte[] played = WidgetOperations.playable(original);
    assertArrayEquals(document(0x048C, 2048 | 512), played);
    assertArrayEquals("the answer itself is not changed", before, original);
  }

  @Test
  public void anyOtherDocumentIsLeftAsItIs() {
    byte[] launcher = document(0x048C, 256);
    assertSame(launcher, WidgetOperations.playable(launcher));
    byte[] old = document(0, 2048);
    assertSame(old, WidgetOperations.playable(old));
    byte[] cut = java.util.Arrays.copyOf(document(0x048C, 2048), 30);
    assertSame(cut, WidgetOperations.playable(cut));
  }

  @Test
  public void theLatestRendererAddsTheOperationsMeasuredOnAWatch() {
    assertEquals(27, WidgetOperations.LATEST_ADDS.size());
  }
}

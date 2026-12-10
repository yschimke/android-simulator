package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VisionFilterTest {

  private static int[] filtered(String kind, int... argb) {
    int[] px = argb.clone();
    VisionFilter.apply(px, px.length, 1, kind, 1);
    return px;
  }

  private static int r(int p) {
    return (p >> 16) & 0xFF;
  }

  private static int g(int p) {
    return (p >> 8) & 0xFF;
  }

  private static int b(int p) {
    return p & 0xFF;
  }

  @Test
  public void greysAndAlphaAreKept() {
    for (String kind : new String[] {"protanopia", "deuteranopia", "tritanopia", "achromatopsia"}) {
      int[] out = filtered(kind, 0xFF000000, 0xFFFFFFFF, 0x80808080);
      assertEquals(kind, 0xFF000000, out[0]);
      // Each matrix's rows sum to about 1: white stays (near) white.
      assertTrue(kind + " " + Integer.toHexString(out[1]), r(out[1]) >= 253 && g(out[1]) >= 253);
      assertEquals(kind, 0x80, out[2] >>> 24);
    }
  }

  @Test
  public void redAndGreenConvergeForRedGreenDeficiencies() {
    for (String kind : new String[] {"protanopia", "deuteranopia"}) {
      int[] out = filtered(kind, 0xFFE53935, 0xFF43A047);
      // Red and green both turn yellowish-brown: their red and green channels move together.
      int redGap = Math.abs(r(out[0]) - g(out[0]));
      int greenGap = Math.abs(r(out[1]) - g(out[1]));
      assertTrue(kind + " red " + Integer.toHexString(out[0]), redGap < 60);
      assertTrue(kind + " green " + Integer.toHexString(out[1]), greenGap < 60);
    }
    // Tritanopia leaves red as red.
    int[] tri = filtered("tritanopia", 0xFFE53935);
    assertTrue(r(tri[0]) > g(tri[0]) + 100);
  }

  @Test
  public void achromatopsiaIsGrey() {
    int p = filtered("achromatopsia", 0xFF2196F3)[0];
    assertEquals(r(p), g(p));
    assertEquals(g(p), b(p));
  }

  @Test
  public void blurSpreadsAnEdge() {
    int w = 20;
    int h = 5;
    int[] px = new int[w * h];
    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) px[y * w + x] = x < w / 2 ? 0xFF000000 : 0xFFFFFFFF;
    }
    VisionFilter.apply(px, w, h, "blurred", 2);
    int edge = px[2 * w + w / 2];
    assertTrue(Integer.toHexString(edge), r(edge) > 40 && r(edge) < 215);
    assertEquals(0xFF000000, px[2 * w]);
    assertEquals(0xFFFFFFFF, px[2 * w + w - 1]);
  }

  @Test
  public void unknownKindsAreNamed() {
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> VisionFilter.kind("colourblind"));
    assertTrue(e.getMessage(), e.getMessage().contains("deuteranopia"));
    assertEquals("deuteranopia", VisionFilter.kind("Deuteranopia"));
  }
}

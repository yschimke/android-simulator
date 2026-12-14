package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HierarchyTextOverflowTest {

  @Test
  public void aShortTextInAWiderParagraphDoesNotOverflow() {
    // "Choose what to listen to": a 235px box, its paragraph laid out at the 372px offered.
    assertFalse(Hierarchy.widerThan(new float[] {234.6f}, 235));
  }

  @Test
  public void aLineWiderThanItsBoxOverflows() {
    assertTrue(Hierarchy.widerThan(new float[] {120f, 372f}, 235));
  }

  @Test
  public void lessThanAPixelOverIsRounding() {
    assertFalse(Hierarchy.widerThan(new float[] {235.9f}, 235));
    assertTrue(Hierarchy.widerThan(new float[] {236f}, 235));
  }
}

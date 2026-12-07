package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.LinkedHashSet;
import org.junit.Test;

public class ComposeThemeTest {
  @Test
  public void propertyOfAValueClassGetter() {
    assertEquals("onPrimary", ComposeTheme.property("getOnPrimary-0d7_KjU"));
    assertEquals("onPrimary", ComposeTheme.property("getOnPrimary_0d7_KjU"));
    assertEquals("bodyLarge", ComposeTheme.property("getBodyLarge"));
    assertEquals("surface_container", ComposeTheme.property("getSurface_container"));
    assertNull(ComposeTheme.property("getClass"));
    assertNull(ComposeTheme.property("copy"));
    assertNull(ComposeTheme.property("getFoo$ui_release"));
  }

  @Test
  public void materialOrderThenByName() {
    assertEquals(
        Arrays.asList("primary", "onPrimary", "surface", "brand", "zebra"),
        ComposeTheme.ordered(
            new LinkedHashSet<>(Arrays.asList("zebra", "surface", "brand", "onPrimary", "primary"))));
  }

  @Test
  public void textUnits() {
    long sp14 = 0x1_0000_0000L | (Float.floatToIntBits(14f) & 0xFFFFFFFFL);
    assertArrayEquals(new long[] {Float.floatToIntBits(14f), 1}, ComposeTheme.textUnit(sp14));
    long em = 0x2_0000_0000L | (Float.floatToIntBits(0.5f) & 0xFFFFFFFFL);
    assertEquals(2, ComposeTheme.textUnit(em)[1]);
    // TextUnit.Unspecified: no type, NaN.
    assertNull(ComposeTheme.textUnit(Float.floatToIntBits(Float.NaN) & 0xFFFFFFFFL));
  }
}

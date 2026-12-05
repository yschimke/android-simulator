package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Locale;
import org.junit.Test;

public class PseudolocalesTest {

  @Test
  public void detectsPseudolocaleModes() {
    assertEquals(Pseudolocales.Mode.ACCENTED, Pseudolocales.mode(new Locale("en", "XA")));
    assertEquals(Pseudolocales.Mode.BIDI, Pseudolocales.mode(new Locale("ar", "XB")));
    assertEquals(Pseudolocales.Mode.NONE, Pseudolocales.mode(Locale.US));
    assertEquals(Pseudolocales.Mode.NONE, Pseudolocales.mode(Locale.GERMANY));
    assertEquals(Pseudolocales.Mode.ACCENTED, Pseudolocales.mode("en-XA"));
    assertEquals(Pseudolocales.Mode.ACCENTED, Pseudolocales.mode("en-rXA"));
    assertEquals(Pseudolocales.Mode.BIDI, Pseudolocales.mode("ar-XB"));
    assertEquals(Pseudolocales.Mode.BIDI, Pseudolocales.mode("ar-rXB"));
  }

  @Test
  public void accentedExpandsAndBracketsWhilePreservingPlaceholders() {
    String out = Pseudolocales.transform("Hello %1$s (%2$d items)", Pseudolocales.Mode.ACCENTED);
    assertTrue("wrapped in brackets: " + out, out.startsWith("[") && out.endsWith("]"));
    assertTrue("preserves %1$s: " + out, out.contains("%1$s"));
    assertTrue("preserves %2$d: " + out, out.contains("%2$d"));
    assertTrue("expands length: " + out, out.length() > "Hello %1$s (%2$d items)".length() + 4);
    assertTrue("accented letters: " + out, out.contains("\u0124\u00E9\u013C\u013C\u00F6"));
    // Valid format string: String.format must succeed.
    String formatted = String.format(Locale.US, out, "Alice", 3);
    assertTrue(formatted.contains("Alice"));
    assertTrue(formatted.contains("3"));
    // Idempotent: does not double-bracket.
    assertEquals(out, Pseudolocales.transform(out, Pseudolocales.Mode.ACCENTED));
  }

  @Test
  public void bidiWrapsWordsWithRloAndPreservesPlaceholders() {
    String out = Pseudolocales.transform("Save %s now", Pseudolocales.Mode.BIDI);
    assertTrue("contains RLO: " + out, out.contains("\u202E"));
    assertTrue("contains PDF: " + out, out.contains("\u202C"));
    assertTrue("preserves %s: " + out, out.contains("%s"));
    assertTrue(Pseudolocales.isPseudolocalized(out, Pseudolocales.Mode.BIDI));
    // Valid format string.
    assertTrue(String.format(Locale.US, out, "file.txt").contains("file.txt"));
    // Idempotent.
    assertEquals(out, Pseudolocales.transform(out, Pseudolocales.Mode.BIDI));
  }

  @Test
  public void skipsTechnicalClassNamesAndUrls() {
    String behavior = "com.google.android.material.appbar.AppBarLayout$ScrollingViewBehavior";
    assertEquals(behavior, Pseudolocales.transform(behavior, Pseudolocales.Mode.ACCENTED));
    assertEquals(behavior, Pseudolocales.transform(behavior, Pseudolocales.Mode.BIDI));

    String url = "https://example.com/help";
    assertEquals(url, Pseudolocales.transform(url, Pseudolocales.Mode.ACCENTED));
    assertEquals(url, Pseudolocales.transform(url, Pseudolocales.Mode.BIDI));
  }

  @Test
  public void appResourceIdDistinguishesAppFromFramework() {
    assertTrue(Pseudolocales.isAppResource(0x7f120001));
    assertFalse(Pseudolocales.isAppResource(0x0104000a)); // android.R.string.ok
    assertFalse(Pseudolocales.isAppResource(0));
  }

  @Test
  public void deviceDisplayPairsRtlLocalesWithLayoutDirection() {
    assertEquals("+ar-rXB-ldrtl", DeviceDisplay.withLocaleDirection("+ar-rXB"));
    assertEquals("+en-rXA-ldltr", DeviceDisplay.withLocaleDirection("+en-rXA"));
    assertEquals("+de-rDE-ldltr", DeviceDisplay.withLocaleDirection("+de-rDE"));
    assertEquals("+night", DeviceDisplay.withLocaleDirection("+night"));
    assertEquals("+car", DeviceDisplay.withLocaleDirection("+car"));
    assertEquals("+ar-rXB-ldltr", DeviceDisplay.withLocaleDirection("+ar-rXB-ldltr"));
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** {@link PlayServicesFontsProvider.Request}: what a {@code FontRequest}'s query asks for. */
public class PlayServicesFontsProviderTest {

  @Test
  public void aBareFamilyIsItsRegularStyle() {
    PlayServicesFontsProvider.Request request =
        PlayServicesFontsProvider.Request.parse("Open Sans");
    assertEquals("Open Sans", request.family);
    assertEquals(400, request.weight);
    assertFalse(request.italic);
  }

  @Test
  public void composesGoogleFontQueryIsReadForWeightAndStyle() {
    // AndroidX Compose's GoogleFont: name, weight, italic as a float, besteffort.
    PlayServicesFontsProvider.Request request =
        PlayServicesFontsProvider.Request.parse(
            "name=Lobster Two&weight=700&italic=1.0&besteffort=true");
    assertEquals("Lobster Two", request.family);
    assertEquals(700, request.weight);
    assertTrue(request.italic);
    assertFalse(PlayServicesFontsProvider.Request.parse("name=Lato&italic=0.0").italic);
  }

  @Test
  public void aQueryWithNoFamilyAsksForNothing() {
    assertNull(PlayServicesFontsProvider.Request.parse(""));
    assertNull(PlayServicesFontsProvider.Request.parse("weight=700"));
    assertNull(PlayServicesFontsProvider.Request.parse("name=Lato&weight=bold"));
  }
}

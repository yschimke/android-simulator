package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class LocalizationAuditTest {

  private static LocalizationAudit.Item item(
      String text, int l, int t, int r, int b, String... flags) {
    return new LocalizationAudit.Item(text, null, l, t, r, b, List.of(flags));
  }

  @Test
  public void detectsOverflowsMissingTranslationsAndHardCodedStringsInGerman() throws Exception {
    ResourceStrings catalog =
        new ResourceStrings(
            Map.of(
                "Settings", "settings_title",
                "Welcome, %1$s!", "welcome_user",
                "Save", "save_button"),
            Map.of("de", Set.of("settings_title", "welcome_user")),
            Set.of("Settings", "Einstellungen", "Welcome, %1$s!", "Willkommen, %1$s!", "Save"),
            true);

    List<LocalizationAudit.Item> items =
        List.of(
            // Translated German label that overflows its container
            item("Einstellungen", 10, 10, 120, 60, "ellipsized", "textOverflow"),
            // Formatted German resource: should NOT be flagged as hard-coded
            item("Willkommen, Alice!", 10, 80, 500, 130),
            // Missing German translation (falls back to default "Save")
            item("Save", 10, 150, 200, 200),
            // Hard-coded string (in no resource)
            item("Debug build v1", 10, 220, 400, 270),
            // Allow-listed brand name: should NOT be flagged
            item("AcmeCorp", 10, 290, 300, 340),
            // Pure number/time: non-translatable
            item("12:00", 10, 360, 120, 400));

    JSONObject report =
        LocalizationAudit.auditItems(items, Locale.GERMANY, catalog, Set.of("AcmeCorp"));

    assertEquals("de-DE", report.getString("locale"));
    assertFalse(report.getBoolean("pseudolocale"));

    JSONArray overflows = report.getJSONArray("overflows");
    assertEquals(1, overflows.length());
    assertEquals("Einstellungen", overflows.getJSONObject(0).getString("text"));

    JSONArray missing = report.getJSONArray("missingTranslations");
    assertEquals(1, missing.length());
    assertEquals("Save", missing.getJSONObject(0).getString("text"));
    assertEquals("save_button", missing.getJSONObject(0).getString("resource"));

    JSONArray hardCoded = report.getJSONArray("hardCodedStrings");
    assertEquals(1, hardCoded.length());
    assertEquals("Debug build v1", hardCoded.getJSONObject(0).getString("text"));
  }

  @Test
  public void detectsHardCodedStringsInOnTheFlyPseudolocale() throws Exception {
    String pseudo = Pseudolocales.transform("Settings", Pseudolocales.Mode.ACCENTED);
    List<LocalizationAudit.Item> items =
        List.of(item(pseudo, 10, 10, 400, 60), item("Hardcoded Title", 10, 80, 400, 130));

    JSONObject report =
        LocalizationAudit.auditItems(
            items, new Locale("en", "XA"), ResourceStrings.EMPTY, Set.of());

    assertTrue(report.getBoolean("pseudolocale"));
    JSONArray hardCoded = report.getJSONArray("hardCodedStrings");
    assertEquals(1, hardCoded.length());
    assertEquals("Hardcoded Title", hardCoded.getJSONObject(0).getString("text"));
  }

  @Test
  public void findingScanReportsTextOverflowAndOverlapRules() {
    FindingScan.Node root = new FindingScan.Node("android.widget.FrameLayout", 0, 0, 400, 800);
    root.add(
        new FindingScan.Node("android.widget.TextView", 10, 10, 200, 50)
            .text("Truncated label")
            .flag("ellipsized")
            .flag("textOverflow"));
    root.add(
        new FindingScan.Node("android.widget.TextView", 10, 100, 200, 150).text("First"));
    root.add(
        new FindingScan.Node("android.widget.TextView", 50, 110, 250, 160).text("Second"));
    FindingScan.Screen screen = new FindingScan.Screen(400, 800, 2f);

    List<FindingScan.Hit> overflowHits =
        FindingScan.scan(List.of(root), screen, id -> id.equals("text.overflow"), null);
    assertEquals(1, overflowHits.size());
    assertEquals("text.overflow", overflowHits.get(0).id);
    assertTrue(overflowHits.get(0).summary.contains("ellipsized"));

    List<FindingScan.Hit> overlapHits =
        FindingScan.scan(List.of(root), screen, id -> id.equals("text.overlap"), null);
    assertEquals(1, overlapHits.size());
    assertEquals("text.overlap", overlapHits.get(0).id);
  }
}

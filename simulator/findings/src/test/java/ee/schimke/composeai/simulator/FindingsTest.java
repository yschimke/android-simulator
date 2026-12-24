package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Which rules a selection turns on, and how findings are kept and reported. */
public class FindingsTest {

  private final List<JSONObject> events = new ArrayList<>();

  private Findings findings(String enable, String ignore) {
    return new Findings(events::add, enable, ignore);
  }

  @Test
  public void nothingIsOnWithoutASelection() {
    Findings findings = findings(null, null);
    assertFalse(findings.any());
    for (Findings.Rule rule : Findings.RULES) assertFalse(rule.id, findings.on(rule.id));
    assertFalse(findings.add("a11y.touch-target", "x", "small", "high", null));
    assertTrue(events.isEmpty());
  }

  @Test
  public void allTurnsOnEveryRule() {
    Findings findings = findings("all", null);
    assertEquals(Findings.RULES.size(), findings.enabledIds().size());
  }

  @Test
  public void aGroupSelectsItsRulesWithOrWithoutTheWildcard() {
    assertEquals(Findings.select("a11y"), Findings.select("a11y.*"));
    assertTrue(Findings.select("a11y").contains("a11y.contrast"));
    assertFalse(Findings.select("a11y").contains("wear.round-clip"));
    assertEquals(
        List.of("wear.round-clip", "a11y.contrast"),
        new ArrayList<>(Findings.select(" wear.round-clip , a11y.contrast ")));
  }

  @Test
  public void ignoringBeatsEnabling() {
    Findings findings = findings("a11y", "a11y.contrast");
    assertTrue(findings.on("a11y.touch-target"));
    assertFalse(findings.on("a11y.contrast"));
  }

  @Test
  public void anUnknownSelectorNamesTheChoices() {
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> Findings.select("a11y,colour"));
    assertTrue(e.getMessage(), e.getMessage().contains("no finding rule or group colour"));
    assertTrue(e.getMessage(), e.getMessage().contains("a11y"));
  }

  @Test
  public void aFindingIsReportedOncePerSubjectWithItsSkill() throws Exception {
    Findings findings = findings("wear", null);
    assertTrue(findings.add("wear.round-clip", "Save", "\"Save\" is cut off", "medium", null));
    assertFalse(findings.add("wear.round-clip", "Save", "\"Save\" is cut off", "medium", null));
    assertTrue(findings.add("wear.round-clip", "Cancel", "\"Cancel\" is cut off", "medium", null));
    assertEquals(2, events.size());
    JSONObject first = events.get(0);
    assertEquals("wear.round-clip", first.getString("id"));
    assertEquals(1, first.getInt("seq"));
    assertEquals("warn", first.getString("severity"));
    assertEquals("wear-compose-m3", first.getJSONObject("skill").getString("id"));
    assertEquals(
        "android skills add wear-compose-m3", first.getJSONObject("skill").getString("install"));
  }

  @Test
  public void theCommandChangesTheSelectionAndPagesBySeq() throws Exception {
    Findings findings = findings(null, null);
    JSONObject on =
        findings.command(new JSONObject().put("enable", new JSONArray().put("a11y").put("anr")));
    assertTrue(on.getJSONArray("enabled").toString().contains("anr.main-stall"));
    findings.add("a11y.missing-label", "a", "no label", "high", null);
    findings.add("a11y.missing-label", "b", "no label", "high", null);
    JSONObject page = findings.command(new JSONObject().put("since", 1));
    assertEquals(1, page.getJSONArray("findings").length());
    assertEquals(2, page.getInt("next"));
    assertEquals(2, page.getJSONObject("counts").getInt("a11y.missing-label"));

    JSONObject ignored = findings.command(new JSONObject().put("ignore", "a11y.missing-label"));
    assertFalse(ignored.getJSONArray("enabled").toString().contains("a11y.missing-label"));
    // Enabling it again lifts the ignore.
    findings.command(new JSONObject().put("enable", "a11y.missing-label"));
    assertTrue(findings.on("a11y.missing-label"));

    // Clearing forgets what was found, so it is reported again.
    findings.command(new JSONObject().put("clear", true));
    assertTrue(findings.add("a11y.missing-label", "a", "no label", "high", null));

    JSONObject reset = findings.command(new JSONObject().put("reset", true).put("rules", true));
    assertEquals(0, reset.getJSONArray("enabled").length());
    assertEquals(Findings.RULES.size(), reset.getJSONArray("rules").length());
  }

  @Test
  public void everyRuleHasAGroupAndSomewhereToLook() {
    for (Findings.Rule rule : Findings.RULES) {
      assertTrue(rule.id, rule.id.contains("."));
      assertTrue(rule.id, rule.skill != null || rule.doc != null);
      assertEquals(rule.id, rule.skill == null, rule.section == null);
    }
  }
}

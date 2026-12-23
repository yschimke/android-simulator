package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** Regression tests for #218 (item 3): Wear {@code back} settles longer than phone by default. */
public class SessionSettleTest {

  @Test
  public void wearBackUsesLongerDefaultSettle() {
    assertEquals(
        SessionSettle.DEFAULT_WEAR_BACK_MS, SessionSettle.defaultMs("back", true, true));
    assertEquals(SessionSettle.DEFAULT_MS, SessionSettle.defaultMs("back", true, false));
    assertEquals(SessionSettle.DEFAULT_MS, SessionSettle.defaultMs("tap", true, true));
    assertEquals(0L, SessionSettle.defaultMs("info", false, true));
    // A person's touch, relayed event by event: its moves and the frames between must not wait.
    assertEquals(0L, SessionSettle.defaultMs("touch", true, false));
    assertEquals(SessionSettle.DEFAULT_MS, SessionSettle.defaultMs("scroll", true, false));
  }

  @Test
  public void gesturesAndStateChangesSettleButBareReadsDoNot() throws Exception {
    JSONObject bare = new JSONObject().put("id", 1).put("cmd", "permissions").put("device", "phone");
    assertTrue(SessionSettle.changesUi("scroll", new JSONObject()));
    assertTrue(SessionSettle.changesUi("touch", new JSONObject()));
    assertFalse(SessionSettle.changesUi("permissions", bare));
    assertTrue(
        SessionSettle.changesUi(
            "permissions", new JSONObject(bare.toString()).put("answer", "grant")));
    assertTrue(
        SessionSettle.changesUi("telephony", new JSONObject().put("op", "incoming")));
    assertFalse(SessionSettle.changesUi("info", new JSONObject().put("x", 1)));
    // A command nobody listed settles, as every command did before reads were told apart.
    assertTrue(SessionSettle.changesUi("debugSurface", new JSONObject().put("op", "add-tile")));
    assertTrue(SessionSettle.changesUi("someFutureCommand", new JSONObject()));
    assertFalse(SessionSettle.changesUi("hierarchy", new JSONObject()));
    assertFalse(SessionSettle.changesUi("screenshot", new JSONObject().put("path", "/tmp/x.png")));
    // A display list reads the screen as a screenshot does, whatever it is told to write.
    assertFalse(
        SessionSettle.changesUi(
            "displayList", new JSONObject().put("reset", true).put("path", "/tmp/x.json")));
    assertFalse(SessionSettle.changesUi("prefs", new JSONObject()));
    assertFalse(SessionSettle.changesUi("prefs", new JSONObject().put("op", "get")));
    assertTrue(SessionSettle.changesUi("prefs", new JSONObject().put("op", "set")));
    assertTrue(SessionSettle.changesUi("prefs", new JSONObject().put("op", "clear")));
  }
}

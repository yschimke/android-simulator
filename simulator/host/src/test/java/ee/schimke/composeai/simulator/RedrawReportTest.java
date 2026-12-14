package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class RedrawReportTest {

  private static RedrawReport.UiNode text(String key, int top, int bottom, String text) {
    return new RedrawReport.UiNode(key, "compose", 0, top, 540, bottom, text, null, null, null);
  }

  private static RedrawReport.UiNode tagged(String key, int top, int bottom, String tag) {
    return new RedrawReport.UiNode(key, "compose", 0, top, 540, bottom, null, null, tag, null);
  }

  private static List<RedrawReport.UiNode> sessions(int from, int dy) {
    List<RedrawReport.UiNode> out = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      int top = from + i * 60 + dy;
      out.add(text("s" + i, top, top + 60, "session " + i));
    }
    return out;
  }

  @Test
  public void aHeaderReplacedInPlaceWithNoInputIsASwap() throws Exception {
    List<RedrawReport.UiNode> before = new ArrayList<>();
    before.add(text("h1", 0, 90, "Bookmarked Sessions"));
    before.addAll(sessions(90, 0));
    List<RedrawReport.UiNode> after = new ArrayList<>();
    after.add(tagged("h2", 0, 240, "livery:section:bookmarks"));
    after.add(text("h3", 24, 72, "Bookmarked"));
    after.addAll(sessions(90, 150));

    JSONObject diff = RedrawReport.diff(before, after, false);

    JSONArray swaps = diff.getJSONArray("swaps");
    assertEquals(diff.toString(), 1, swaps.length());
    JSONObject swap = swaps.getJSONObject(0);
    assertEquals("replaced", swap.getString("kind"));
    assertEquals("Bookmarked Sessions", swap.getJSONObject("before").getString("text"));
    assertEquals("Bookmarked", swap.getJSONObject("after").getString("text"));
    assertEquals(
        "livery:section:bookmarks", swap.getJSONObject("within").getString("testTag"));
    // The sessions below jumped together: moved, not removed and added.
    JSONArray moved = diff.getJSONArray("moved");
    assertEquals(1, moved.length());
    assertEquals(150, moved.getJSONObject(0).getJSONArray("by").getInt(1));
    assertEquals(6, moved.getJSONObject(0).getInt("nodes"));
    // The header the design replaced is gone; the design's two nodes are new.
    assertEquals(1, diff.getJSONArray("removed").length());
    assertEquals(2, diff.getJSONArray("added").length());
  }

  @Test
  public void textThatChangesInPlaceIsASwap() throws Exception {
    List<RedrawReport.UiNode> before = List.of(text("t", 0, 50, "Loading"));
    List<RedrawReport.UiNode> after = List.of(text("t", 0, 50, "Welcome back"));

    JSONObject diff = RedrawReport.diff(before, after, false);

    assertEquals(1, diff.getJSONArray("changed").length());
    assertEquals("content", diff.getJSONArray("swaps").getJSONObject(0).getString("kind"));
  }

  @Test
  public void aChangeThatFollowsInputIsNotASwap() throws Exception {
    List<RedrawReport.UiNode> before = List.of(text("t", 0, 50, "Bookmark"));
    List<RedrawReport.UiNode> after = List.of(text("t", 0, 50, "Bookmarked"));

    JSONObject diff = RedrawReport.diff(before, after, true);

    assertEquals(1, diff.getJSONArray("changed").length());
    assertEquals(0, diff.getJSONArray("swaps").length());
  }

  @Test
  public void aScrollIsMovedNodesNotSwaps() throws Exception {
    // A lazy list scrolled up by 60: each item moved, the top one left, a new one came in, and
    // one item's node was reused for the next item's content (as a lazy list recycles it).
    List<RedrawReport.UiNode> before = sessions(0, 0);
    List<RedrawReport.UiNode> after = new ArrayList<>();
    for (RedrawReport.UiNode n : sessions(0, -60)) {
      if (!n.key.equals("s0") && !n.key.equals("s3")) after.add(n);
    }
    // s3's node now shows session 4's content where session 3 was... while session 3 moved up
    // under a new id.
    after.add(text("s3", 180, 240, "session 4"));
    after.add(text("n3", 120, 180, "session 3"));
    after.removeIf(n -> n.key.equals("s4"));
    after.add(text("s6", 300, 360, "session 6"));

    JSONObject diff = RedrawReport.diff(before, after, false);

    assertEquals(diff.toString(), 0, diff.getJSONArray("swaps").length());
    assertEquals(-60, diff.getJSONArray("moved").getJSONObject(0).getJSONArray("by").getInt(1));
  }

  @Test
  public void aNodeRecreatedUnderANewIdWhereItWasIsNoChange() throws Exception {
    List<RedrawReport.UiNode> before = List.of(text("a", 0, 50, "Title"));
    List<RedrawReport.UiNode> after = List.of(text("b", 0, 50, "Title"));

    JSONObject diff = RedrawReport.diff(before, after, false);

    assertEquals(0, diff.getJSONArray("added").length());
    assertEquals(0, diff.getJSONArray("removed").length());
    assertEquals(0, diff.getJSONArray("moved").length());
  }

  @Test
  public void aNewScreenIsAScreenChangeNotSwaps() throws Exception {
    List<RedrawReport.UiNode> before = sessions(0, 0);
    List<RedrawReport.UiNode> after = new ArrayList<>();
    for (int i = 0; i < 6; i++) after.add(text("d" + i, i * 60, i * 60 + 60, "detail " + i));

    JSONObject diff = RedrawReport.diff(before, after, false);

    assertTrue(diff.getBoolean("screenChanged"));
    assertEquals(0, diff.getJSONArray("swaps").length());
  }

  @Test
  public void sameComparesPlaceAndContent() throws Exception {
    assertTrue(RedrawReport.same(sessions(0, 0), sessions(0, 0)));
    assertFalse(RedrawReport.same(sessions(0, 0), sessions(0, 1)));
  }
}

package ee.schimke.composeai.simulator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What changed on screen between two frames, as semantics: the {@code capture} command's per-frame
 * report. Nodes are matched by identity first (a Compose semantics id, a view), then by content at
 * an offset, so a list that scrolled or shifted reads as {@code moved}, not as nodes removed and
 * added.
 *
 * <p>A <em>swap</em> is a region whose content changed in place with no input since the last frame:
 * a node whose text, content description or test tag changed at the same place, or one node
 * replaced by another over the same bounds. A server-driven design that replaces an app's own
 * composable a few frames after the screen appeared is one; the screen changing in answer to a tap
 * is not (it follows input), nor is a whole screen replaced (most of its nodes at once).
 */
final class RedrawReport {

  /** How much of the old node a new one must cover, intersection over union, to replace it. */
  static final double REPLACE_OVERLAP = 0.4;

  /** The share of the last frame's nodes that, gone at once, make a new screen rather than swaps. */
  static final double SCREEN_CHANGE = 0.5;

  /** A screen of fewer nodes than this changes node by node: each change can be a swap. */
  static final int SCREEN_MIN_NODES = 3;

  private RedrawReport() {}

  /** One node on screen: its identity, its place, and the content a person or a test reads. */
  static final class UiNode {
    final String key;
    final String cls;
    final int left;
    final int top;
    final int right;
    final int bottom;
    final String text;
    final String desc;
    final String testTag;
    final String resourceId;

    UiNode(
        String key,
        String cls,
        int left,
        int top,
        int right,
        int bottom,
        String text,
        String desc,
        String testTag,
        String resourceId) {
      this.key = key;
      this.cls = cls;
      this.left = left;
      this.top = top;
      this.right = right;
      this.bottom = bottom;
      this.text = text;
      this.desc = desc;
      this.testTag = testTag;
      this.resourceId = resourceId;
    }

    /** What the node says, without where: two nodes with equal content are the same to a reader. */
    String content() {
      return cls + "\u0000" + text + "\u0000" + desc + "\u0000" + testTag + "\u0000" + resourceId;
    }

    int width() {
      return right - left;
    }

    int height() {
      return bottom - top;
    }

    boolean sameBounds(UiNode other) {
      return left == other.left
          && top == other.top
          && right == other.right
          && bottom == other.bottom;
    }

    boolean sameSize(UiNode other) {
      return width() == other.width() && height() == other.height();
    }

    JSONObject toJson() {
      Protocol.Json json = new Protocol.Json();
      if (cls != null) json.put("cls", cls);
      if (text != null) json.put("text", text);
      if (desc != null) json.put("desc", desc);
      if (testTag != null) json.put("testTag", testTag);
      if (resourceId != null) json.put("resourceId", resourceId);
      json.put("bounds", bounds());
      return json.object();
    }

    JSONArray bounds() {
      return new JSONArray().put(left).put(top).put(right).put(bottom);
    }

    @Override
    public String toString() {
      return toJson().toString();
    }
  }

  /** {@code a}'s and {@code b}'s overlap, intersection over union: 1 for equal bounds. */
  static double overlap(UiNode a, UiNode b) {
    long w = Math.min(a.right, b.right) - (long) Math.max(a.left, b.left);
    long h = Math.min(a.bottom, b.bottom) - (long) Math.max(a.top, b.top);
    if (w <= 0 || h <= 0) return 0;
    long inter = w * h;
    long union = (long) a.width() * a.height() + (long) b.width() * b.height() - inter;
    return union <= 0 ? 0 : inter / (double) union;
  }

  /**
   * The changes from {@code before} to {@code after}: {@code added}, {@code removed}, {@code
   * changed} (a node whose content changed), {@code moved} (groups of nodes that moved together,
   * by an offset: a scroll, or a layout shift), {@code swaps}, and {@code screenChanged} when most
   * of the screen was replaced. {@code afterInput} says an action ran since {@code before}, so
   * nothing in this frame is a swap.
   */
  static JSONObject diff(List<UiNode> before, List<UiNode> after, boolean afterInput) {
    Map<String, UiNode> old = byKey(before);
    Map<String, UiNode> now = byKey(after);
    List<UiNode[]> changed = new ArrayList<>();
    List<UiNode[]> moved = new ArrayList<>();
    List<UiNode> removed = new ArrayList<>();
    List<UiNode> added = new ArrayList<>();
    for (UiNode a : old.values()) {
      UiNode b = now.get(a.key);
      if (b == null) {
        removed.add(a);
      } else if (!a.content().equals(b.content())) {
        changed.add(new UiNode[] {a, b});
      } else if (!a.sameBounds(b)) {
        moved.add(new UiNode[] {a, b});
      }
    }
    for (UiNode b : now.values()) if (!old.containsKey(b.key)) added.add(b);

    // A node with a new identity but the same content and size: the same node, re-created (a lazy
    // list's item composed again as it scrolls), where it was or moved.
    for (int i = removed.size() - 1; i >= 0; i--) {
      UiNode a = removed.get(i);
      UiNode best = null;
      long bestDistance = Long.MAX_VALUE;
      for (UiNode b : added) {
        if (!b.content().equals(a.content()) || !b.sameSize(a)) continue;
        long distance = Math.abs((long) b.left - a.left) + Math.abs((long) b.top - a.top);
        if (distance < bestDistance) {
          best = b;
          bestDistance = distance;
        }
      }
      if (best != null) {
        removed.remove(i);
        added.remove(best);
        if (bestDistance > 0) moved.add(new UiNode[] {a, best});
      }
    }

    // The offsets nodes moved by, most common first.
    Map<String, int[]> offsets = new LinkedHashMap<>();
    for (UiNode[] pair : moved) {
      int dx = pair[1].left - pair[0].left;
      int dy = pair[1].top - pair[0].top;
      offsets.computeIfAbsent(dx + "," + dy, k -> new int[] {dx, dy, 0})[2]++;
    }
    List<int[]> deltas = new ArrayList<>(offsets.values());
    deltas.sort((x, y) -> Integer.compare(y[2], x[2]));

    int gone = removed.size() + changed.size();
    boolean screenChanged =
        before.size() >= SCREEN_MIN_NODES && gone > before.size() * SCREEN_CHANGE;
    boolean swapsPossible = !afterInput && !screenChanged;

    JSONArray swaps = new JSONArray();
    JSONArray changedJson = new JSONArray();
    for (UiNode[] pair : changed) {
      UiNode a = pair[0];
      UiNode b = pair[1];
      boolean recycled =
          contentMovedTo(a, after, deltas) || contentMovedFrom(b, before, deltas);
      JSONObject entry =
          new Protocol.Json().put("before", a.toJson()).put("after", b.toJson()).object();
      if (recycled) put(entry, "recycled", true);
      changedJson.put(entry);
      if (swapsPossible && !recycled && overlap(a, b) >= REPLACE_OVERLAP) {
        swaps.put(swap("content", a, b, after));
      }
    }
    // One node replaced by another over the same place.
    Set<UiNode> paired = new HashSet<>();
    for (UiNode a : removed) {
      UiNode best = null;
      double bestOverlap = REPLACE_OVERLAP;
      for (UiNode b : added) {
        if (paired.contains(b)) continue;
        double o = overlap(a, b);
        if (o >= bestOverlap) {
          best = b;
          bestOverlap = o;
        }
      }
      if (best == null) continue;
      paired.add(best);
      if (swapsPossible
          && !contentMovedTo(a, after, deltas)
          && !contentMovedFrom(best, before, deltas)) {
        swaps.put(swap("replaced", a, best, after));
      }
    }

    JSONArray movedJson = new JSONArray();
    for (int[] d : deltas) {
      movedJson.put(
          new Protocol.Json()
              .put("by", new JSONArray().put(d[0]).put(d[1]))
              .put("nodes", d[2])
              .object());
    }
    Protocol.Json json = new Protocol.Json();
    json.put("added", nodes(added));
    json.put("removed", nodes(removed));
    json.put("changed", changedJson);
    json.put("moved", movedJson);
    json.put("swaps", swaps);
    if (screenChanged) json.put("screenChanged", true);
    return json.object();
  }

  /** Whether {@code a}'s content is in {@code after} at {@code a}'s place moved by an offset. */
  private static boolean contentMovedTo(UiNode a, List<UiNode> after, List<int[]> deltas) {
    for (int[] d : deltas) {
      for (UiNode b : after) {
        if (b.left == a.left + d[0]
            && b.top == a.top + d[1]
            && b.sameSize(a)
            && b.content().equals(a.content())) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether {@code b}'s content was in {@code before}, an offset from {@code b}'s place. */
  private static boolean contentMovedFrom(UiNode b, List<UiNode> before, List<int[]> deltas) {
    for (int[] d : deltas) {
      for (UiNode a : before) {
        if (a.left == b.left - d[0]
            && a.top == b.top - d[1]
            && a.sameSize(b)
            && a.content().equals(b.content())) {
          return true;
        }
      }
    }
    return false;
  }

  private static JSONObject swap(String kind, UiNode a, UiNode b, List<UiNode> after) {
    Protocol.Json json =
        new Protocol.Json()
            .put("kind", kind)
            .put("bounds", b.bounds())
            .put("before", a.toJson())
            .put("after", b.toJson());
    UiNode tagged = taggedContainer(b, after);
    if (tagged != null) json.put("within", tagged.toJson());
    return json.object();
  }

  /**
   * The smallest node with a test tag whose bounds hold [node]'s, other than [node]: a design's
   * section, say, that the text which replaced the app's own is drawn in.
   */
  static UiNode taggedContainer(UiNode node, List<UiNode> nodes) {
    if (node.testTag != null) return null;
    UiNode best = null;
    for (UiNode n : nodes) {
      if (n == node || n.testTag == null) continue;
      if (n.left > node.left || n.top > node.top || n.right < node.right || n.bottom < node.bottom) {
        continue;
      }
      if (best == null || (long) n.width() * n.height() < (long) best.width() * best.height()) {
        best = n;
      }
    }
    return best;
  }

  private static JSONArray nodes(List<UiNode> nodes) {
    JSONArray array = new JSONArray();
    for (UiNode n : nodes) array.put(n.toJson());
    return array;
  }

  private static Map<String, UiNode> byKey(List<UiNode> nodes) {
    Map<String, UiNode> map = new LinkedHashMap<>();
    Map<String, Integer> seen = new HashMap<>();
    for (UiNode n : nodes) {
      // Keys are unique per frame; a duplicate (a view drawn twice) is kept apart, not merged.
      int count = seen.merge(n.key, 1, Integer::sum);
      map.put(count == 1 ? n.key : n.key + "#" + count, n);
    }
    return map;
  }

  /** Whether the two frames' nodes are the same, place and content. */
  static boolean same(List<UiNode> a, List<UiNode> b) {
    if (a.size() != b.size()) return false;
    for (int i = 0; i < a.size(); i++) {
      UiNode x = a.get(i);
      UiNode y = b.get(i);
      if (!Objects.equals(x.key, y.key) || !x.sameBounds(y) || !x.content().equals(y.content())) {
        return false;
      }
    }
    return true;
  }

  private static void put(JSONObject json, String key, Object value) {
    try {
      json.put(key, value);
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}

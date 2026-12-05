package ee.schimke.composeai.simulator;

import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Keyboard and D-pad focus inspection, traversal and auditing.
 *
 * <p>Drives real Android input focus via {@link KeyEvent}s ({@code KEYCODE_TAB}, {@code
 * Shift+TAB}, {@code DPAD_*}, {@code KEYCODE_ENTER}) through {@link Displays#inject}, inspects the
 * focused view or Compose virtual node, and detects focus traps and invisible focus.
 */
final class KeyboardFocus {

  private static final int DEFAULT_MAX_STEPS = 64;

  /** Snapshot of the currently keyboard-focused control (real View or Compose virtual node). */
  static final class FocusedNode {
    final String key;
    final String cls;
    final String text;
    final String desc;
    final String hint;
    final String resourceId;
    final Rect bounds;
    final boolean visible;
    final boolean editable;
    final boolean clickable;
    final boolean checkable;
    final boolean checked;

    FocusedNode(
        String key,
        String cls,
        String text,
        String desc,
        String hint,
        String resourceId,
        Rect bounds,
        boolean visible,
        boolean editable,
        boolean clickable,
        boolean checkable,
        boolean checked) {
      this.key = key;
      this.cls = cls;
      this.text = text;
      this.desc = desc;
      this.hint = hint;
      this.resourceId = resourceId;
      this.bounds = bounds;
      this.visible = visible;
      this.editable = editable;
      this.clickable = clickable;
      this.checkable = checkable;
      this.checked = checked;
    }

    String label() {
      if (desc != null) return desc;
      if (text != null) return text;
      if (hint != null) return hint;
      if (resourceId != null) return resourceId;
      return cls != null ? cls : key;
    }

    JSONObject toJson() {
      Protocol.Json json = new Protocol.Json().put("key", key);
      if (cls != null) json.put("cls", cls);
      if (text != null) json.put("text", text);
      if (desc != null) json.put("desc", desc);
      if (hint != null) json.put("hint", hint);
      if (resourceId != null) json.put("resourceId", resourceId);
      json.put("visible", visible);
      json.put("editable", editable);
      json.put(
          "bounds",
          new JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom));
      JSONArray flags = new JSONArray();
      if (clickable) flags.put("clickable");
      if (checkable) flags.put(checked ? "checked" : "unchecked");
      if (editable) flags.put("editable");
      if (flags.length() > 0) json.put("flags", flags);
      return json.object();
    }
  }

  private final List<JSONObject> focusTraps = new ArrayList<>();
  private final List<JSONObject> invisibleFocus = new ArrayList<>();
  private final List<JSONObject> unreachable = new ArrayList<>();
  private final Set<String> seenInvisible = new LinkedHashSet<>();

  /**
   * Executes the {@code focus} control command.
   *
   * <p>Operations ({@code op}): {@code current}, {@code next}, {@code previous}, {@code direction},
   * {@code to}, {@code activate}, {@code audit}, {@code report}, {@code clear}.
   */
  JSONObject command(JSONObject c, int displayId, Runnable pump) throws JSONException {
    String op = c.optString("op", "current").toLowerCase(Locale.ROOT);
    switch (op) {
      case "current":
      case "status":
        return currentStatus(displayId);
      case "next":
        return stepKey(KeyEvent.KEYCODE_TAB, 0, c.optInt("count", 1), displayId, pump);
      case "previous":
      case "prev":
        return stepKey(
            KeyEvent.KEYCODE_TAB,
            KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON,
            c.optInt("count", 1),
            displayId,
            pump);
      case "direction":
        return stepKey(dpadKeyFor(c.getString("direction")), 0, c.optInt("count", 1), displayId, pump);
      case "to":
        return moveTo(c, displayId, pump);
      case "activate":
      case "click":
        return activate(c, displayId, pump);
      case "audit":
        return audit(c.optInt("maxSteps", DEFAULT_MAX_STEPS), displayId, pump);
      case "report":
        return report();
      case "clear":
        focusTraps.clear();
        invisibleFocus.clear();
        unreachable.clear();
        seenInvisible.clear();
        return report();
      default:
        throw new IllegalArgumentException(
            "unknown focus op: "
                + op
                + " (expected current, next, previous, direction, to, activate, audit, report,"
                + " clear)");
    }
  }

  JSONObject report() {
    JSONArray traps = new JSONArray();
    for (JSONObject t : focusTraps) traps.put(t);
    JSONArray inv = new JSONArray();
    for (JSONObject i : invisibleFocus) inv.put(i);
    JSONArray unreach = new JSONArray();
    for (JSONObject u : unreachable) unreach.put(u);
    return new Protocol.Json()
        .put("focusTraps", traps)
        .put("invisibleFocus", inv)
        .put("unreachable", unreach)
        .object();
  }

  private JSONObject currentStatus(int displayId) {
    View window = Displays.focusedWindow(displayId);
    FocusedNode focused = inspectFocused(displayId);
    if (focused != null && !focused.visible) recordInvisible(focused);
    Protocol.Json json =
        new Protocol.Json()
            .put("inTouchMode", window != null && window.isInTouchMode())
            .put("focused", focused == null ? JSONObject.NULL : focused.toJson());
    return json.object();
  }

  private JSONObject stepKey(int keyCode, int meta, int count, int displayId, Runnable pump) {
    int steps = Math.max(1, count);
    FocusedNode before = inspectFocused(displayId);
    FocusedNode after = before;
    for (int i = 0; i < steps; i++) {
      sendKey(keyCode, meta, displayId, pump);
      after = inspectFocused(displayId);
      if (after != null && !after.visible) recordInvisible(after);
    }
    boolean moved =
        (before == null && after != null)
            || (before != null && after != null && !before.key.equals(after.key));
    return new Protocol.Json()
        .put("moved", moved)
        .put("focused", after == null ? JSONObject.NULL : after.toJson())
        .object();
  }

  private JSONObject moveTo(JSONObject c, int displayId, Runnable pump) throws JSONException {
    String label = c.has("label") ? c.getString("label") : null;
    int maxSteps = c.optInt("maxSteps", DEFAULT_MAX_STEPS);
    FocusedNode cur = inspectFocused(displayId);
    if (cur != null && matches(cur, label, c)) {
      if (!cur.visible) recordInvisible(cur);
      return new Protocol.Json().put("steps", 0).put("focused", cur.toJson()).object();
    }
    Map<String, FocusedNode> visited = new LinkedHashMap<>();
    if (cur != null) visited.put(cur.key, cur);
    String lastKey = cur != null ? cur.key : null;
    int stuckCount = 0;
    for (int step = 1; step <= maxSteps; step++) {
      sendKey(KeyEvent.KEYCODE_TAB, 0, displayId, pump);
      cur = inspectFocused(displayId);
      if (cur == null) continue;
      if (!cur.visible) recordInvisible(cur);
      if (matches(cur, label, c)) {
        return new Protocol.Json().put("steps", step).put("focused", cur.toJson()).object();
      }
      if (cur.key.equals(lastKey)) {
        stuckCount++;
        if (stuckCount >= 2) {
          recordFocusTrap(cur, "Tab focus remained stuck on " + cur.label());
          break;
        }
      } else {
        stuckCount = 0;
      }
      lastKey = cur.key;
      if (visited.containsKey(cur.key) && visited.size() >= 1 && step > visited.size()) {
        // Completed a full cycle without finding the target.
        break;
      }
      visited.put(cur.key, cur);
    }
    String targetDesc = label != null ? "\"" + label + "\"" : c.toString();
    List<String> reached = new ArrayList<>();
    for (FocusedNode n : visited.values()) reached.add(n.label());
    JSONObject record =
        new Protocol.Json()
            .put("target", targetDesc)
            .put("mode", "keyboard")
            .put("reachedCount", reached.size())
            .object();
    unreachable.add(record);
    Findings.report(
        "a11y.unreachable",
        "keyboard:" + targetDesc,
        targetDesc + " is unreachable by keyboard Tab traversal (reached: " + reached + ")",
        "high",
        record);
    throw new IllegalStateException(
        targetDesc + " is unreachable by keyboard Tab traversal; reached: " + reached);
  }

  private JSONObject activate(JSONObject c, int displayId, Runnable pump) {
    FocusedNode cur = inspectFocused(displayId);
    if (cur == null) {
      throw new IllegalStateException("no control has keyboard focus to activate");
    }
    boolean forceKey = c.optBoolean("forceKey", false);
    if (cur.editable && !forceKey) {
      // An EditText / text field is already focused for typing; do not submit it with Enter.
      return new Protocol.Json()
          .put("activated", true)
          .put("focused", cur.toJson())
          .put("via", "focus")
          .object();
    }
    String keyName = c.optString("key", "ENTER").toUpperCase(Locale.ROOT);
    int code =
        keyName.equals("SPACE")
            ? KeyEvent.KEYCODE_SPACE
            : (keyName.equals("DPAD_CENTER") ? KeyEvent.KEYCODE_DPAD_CENTER : KeyEvent.KEYCODE_ENTER);
    sendKey(code, 0, displayId, pump);
    return new Protocol.Json()
        .put("activated", true)
        .put("focused", cur.toJson())
        .put("via", keyName)
        .object();
  }

  private JSONObject audit(int maxSteps, int displayId, Runnable pump) {
    List<FocusedNode> order = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    List<JSONObject> traps = new ArrayList<>();
    List<JSONObject> invisible = new ArrayList<>();
    String lastKey = null;
    int stuck = 0;
    for (int step = 0; step < maxSteps; step++) {
      sendKey(KeyEvent.KEYCODE_TAB, 0, displayId, pump);
      FocusedNode cur = inspectFocused(displayId);
      if (cur == null) continue;
      if (!cur.visible) {
        recordInvisible(cur);
        invisible.add(cur.toJson());
      }
      if (cur.key.equals(lastKey)) {
        stuck++;
        if (stuck >= 2) {
          JSONObject trap = recordFocusTrap(cur, "Tab focus trapped on " + cur.label());
          traps.add(trap);
          break;
        }
        continue;
      }
      stuck = 0;
      lastKey = cur.key;
      if (!seen.add(cur.key)) {
        // Cycled back to an already-visited node after moving through others.
        break;
      }
      order.add(cur);
    }
    JSONArray nodes = new JSONArray();
    for (FocusedNode n : order) nodes.put(n.toJson());
    return new Protocol.Json()
        .put("count", order.size())
        .put("nodes", nodes)
        .put("focusTraps", new JSONArray(traps))
        .put("invisibleFocus", new JSONArray(invisible))
        .object();
  }

  private JSONObject recordFocusTrap(FocusedNode node, String reason) {
    JSONObject trap =
        new Protocol.Json().put("node", node.toJson()).put("reason", reason).object();
    focusTraps.add(trap);
    Findings.report("a11y.focus-trap", node.label(), reason, "high", trap);
    return trap;
  }

  private void recordInvisible(FocusedNode node) {
    if (!seenInvisible.add(node.key)) return;
    JSONObject info = node.toJson();
    invisibleFocus.add(info);
    Findings.report(
        "a11y.invisible-focus",
        node.label(),
        "Keyboard focus landed on an invisible or off-screen control (" + node.label() + ")",
        "high",
        info);
  }

  private void sendKey(int keyCode, int meta, int displayId, Runnable pump) {
    long now = SystemClock.uptimeMillis();
    Displays.inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta), displayId);
    Displays.inject(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta), displayId);
    if (pump != null) pump.run();
  }

  /** Inspects the currently keyboard-focused view or Compose virtual node on [displayId]. */
  static FocusedNode inspectFocused(int displayId) {
    return SystemWork.run(
        () -> {
          View window = Displays.focusedWindow(displayId);
          if (window == null) return null;
          Rect windowBounds = new Rect();
          window.getGlobalVisibleRect(windowBounds);
          View focused = window.findFocus();
          if (focused == null) return null;
          // If the focused view hosts virtual accessibility nodes (e.g., AndroidComposeView),
          // find the virtual node with isFocused() == true.
          AccessibilityNodeProvider provider = focused.getAccessibilityNodeProvider();
          if (provider != null) {
            FocusedNode virtual = findFocusedVirtual(focused, provider, windowBounds);
            if (virtual != null) return virtual;
          }
          AccessibilityNodeInfo info = focused.createAccessibilityNodeInfo();
          Rect bounds = new Rect();
          if (info != null) {
            info.getBoundsInScreen(bounds);
          } else {
            int[] loc = new int[2];
            focused.getLocationOnScreen(loc);
            bounds.set(loc[0], loc[1], loc[0] + focused.getWidth(), loc[1] + focused.getHeight());
          }
          boolean visible =
              focused.isShown()
                  && focused.getVisibility() == View.VISIBLE
                  && focused.getAlpha() > 0f
                  && bounds.width() > 0
                  && bounds.height() > 0
                  && (windowBounds.isEmpty() || Rect.intersects(bounds, windowBounds));
          String cls =
              info != null && info.getClassName() != null
                  ? info.getClassName().toString()
                  : focused.getClass().getName();
          String text = info != null ? nonEmpty(info.getText()) : null;
          String desc = info != null ? nonEmpty(info.getContentDescription()) : null;
          String hint =
              info != null && Build.VERSION.SDK_INT >= 26 ? nonEmpty(info.getHintText()) : null;
          String id = info != null ? nonEmpty(info.getViewIdResourceName()) : null;
          boolean editable =
              (info != null && info.isEditable()) || focused.onCheckIsTextEditor();
          boolean clickable = info != null ? info.isClickable() : focused.isClickable();
          boolean checkable = info != null && info.isCheckable();
          boolean checked = info != null && info.isChecked();
          return new FocusedNode(
              System.identityHashCode(focused) + ":-1",
              cls,
              text,
              desc,
              hint,
              id,
              bounds,
              visible,
              editable,
              clickable,
              checkable,
              checked);
        });
  }

  private static FocusedNode findFocusedVirtual(
      View host, AccessibilityNodeProvider provider, Rect windowBounds) {
    AccessibilityNodeInfo root =
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
    if (root == null) return null;
    return searchVirtualFocused(host, provider, root, windowBounds, new LinkedHashSet<>(), 0);
  }

  private static FocusedNode searchVirtualFocused(
      View host,
      AccessibilityNodeProvider provider,
      AccessibilityNodeInfo parent,
      Rect windowBounds,
      Set<Integer> visited,
      int depth) {
    if (depth > 80) return null;
    for (int i = 0; i < parent.getChildCount(); i++) {
      long childId = childId(parent, i);
      int virtualId = (int) (childId >> 32);
      if (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) continue;
      if (!visited.add(virtualId)) continue;
      AccessibilityNodeInfo info = provider.createAccessibilityNodeInfo(virtualId);
      if (info == null) continue;
      // Search deepest focused virtual node first.
      FocusedNode deeper =
          searchVirtualFocused(host, provider, info, windowBounds, visited, depth + 1);
      if (deeper != null) return deeper;
      if (info.isFocused()) {
        Rect bounds = new Rect();
        info.getBoundsInScreen(bounds);
        boolean visible =
            info.isVisibleToUser()
                && bounds.width() > 0
                && bounds.height() > 0
                && (windowBounds.isEmpty() || Rect.intersects(bounds, windowBounds));
        String cls = info.getClassName() != null ? info.getClassName().toString() : null;
        String text = nonEmpty(info.getText());
        String desc = nonEmpty(info.getContentDescription());
        if (text == null && desc == null && info.getChildCount() > 0) {
          String[] childLabel = collectVirtualDescendantLabel(provider, info, new LinkedHashSet<>(), 0);
          text = childLabel[0];
          desc = childLabel[1];
        }
        String hint = Build.VERSION.SDK_INT >= 26 ? nonEmpty(info.getHintText()) : null;
        String id = nonEmpty(info.getViewIdResourceName());
        return new FocusedNode(
            System.identityHashCode(host) + ":" + virtualId,
            cls,
            text,
            desc,
            hint,
            id,
            bounds,
            visible,
            info.isEditable(),
            info.isClickable(),
            info.isCheckable(),
            info.isChecked());
      }
    }
    return null;
  }

  /** Collects the first non-empty text and contentDescription from [parent]'s virtual descendants. */
  private static String[] collectVirtualDescendantLabel(
      AccessibilityNodeProvider provider,
      AccessibilityNodeInfo parent,
      Set<Integer> visited,
      int depth) {
    String foundText = null;
    String foundDesc = null;
    if (depth > 20) return new String[] {null, null};
    for (int i = 0; i < parent.getChildCount(); i++) {
      long childId = childId(parent, i);
      int virtualId = (int) (childId >> 32);
      if (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID || !visited.add(virtualId)) {
        continue;
      }
      AccessibilityNodeInfo child = provider.createAccessibilityNodeInfo(virtualId);
      if (child == null) continue;
      if (foundText == null) foundText = nonEmpty(child.getText());
      if (foundDesc == null) foundDesc = nonEmpty(child.getContentDescription());
      if (foundText == null && foundDesc == null && child.getChildCount() > 0) {
        String[] sub = collectVirtualDescendantLabel(provider, child, visited, depth + 1);
        if (foundText == null) foundText = sub[0];
        if (foundDesc == null) foundDesc = sub[1];
      }
      if (foundText != null && foundDesc != null) break;
    }
    return new String[] {foundText, foundDesc};
  }

  private static int dpadKeyFor(String direction) {
    switch (direction.toLowerCase(Locale.ROOT)) {
      case "up":
        return KeyEvent.KEYCODE_DPAD_UP;
      case "down":
        return KeyEvent.KEYCODE_DPAD_DOWN;
      case "left":
        return KeyEvent.KEYCODE_DPAD_LEFT;
      case "right":
        return KeyEvent.KEYCODE_DPAD_RIGHT;
      case "forward":
      case "next":
        return KeyEvent.KEYCODE_TAB;
      default:
        throw new IllegalArgumentException(
            "unknown focus direction: " + direction + " (expected up, down, left, right, next)");
    }
  }

  private static boolean matches(FocusedNode node, String label, JSONObject c)
      throws JSONException {
    if (label != null) {
      if (label.equals(node.text) || label.equals(node.desc) || label.equals(node.hint)) {
        return true;
      }
      if (containsIgnoreCase(node.text, label)
          || containsIgnoreCase(node.desc, label)
          || containsIgnoreCase(node.hint, label)) {
        return true;
      }
      return false;
    }
    boolean any = false;
    if (c.has("text")) {
      any = true;
      if (!c.getString("text").equals(node.text)) return false;
    }
    if (c.has("desc")) {
      any = true;
      if (!c.getString("desc").equals(node.desc)) return false;
    }
    if (c.has("textContains")) {
      any = true;
      if (!containsIgnoreCase(node.text, c.getString("textContains"))) return false;
    }
    if (c.has("descContains")) {
      any = true;
      if (!containsIgnoreCase(node.desc, c.getString("descContains"))) return false;
    }
    if (c.has("resourceId")) {
      any = true;
      String want = c.getString("resourceId");
      if (node.resourceId == null) return false;
      if (!node.resourceId.equals(want) && !node.resourceId.endsWith(":id/" + want)) return false;
    }
    if (c.has("cls")) {
      any = true;
      if (node.cls == null || !node.cls.endsWith(c.getString("cls"))) return false;
    }
    return any;
  }

  private static boolean containsIgnoreCase(String haystack, String needle) {
    return haystack != null
        && haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
  }

  private static String nonEmpty(CharSequence value) {
    if (value == null) return null;
    String s = value.toString().trim();
    return s.isEmpty() ? null : s;
  }

  private static java.lang.reflect.Method getChildId;

  private static long childId(AccessibilityNodeInfo parent, int index) {
    try {
      if (getChildId == null) {
        getChildId = AccessibilityNodeInfo.class.getDeclaredMethod("getChildId", int.class);
        getChildId.setAccessible(true);
      }
      return (long) getChildId.invoke(parent, index);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot read accessibility child ids", e);
    }
  }
}

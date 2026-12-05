package ee.schimke.composeai.simulator;

import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inspector.WindowInspector;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowAccessibilityManager;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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
 * Simulated screen reader (and switch-access scanner) for the simulator.
 *
 * <p>Enabled by {@code --screen-reader} ({@value #PROPERTY}) or the {@code screenReader} command.
 * Computes an approximate TalkBack-style linear traversal order over the live accessibility tree
 * ({@code traversalBefore}/{@code traversalAfter}, {@code isScreenReaderFocusable}, merged Compose
 * semantics, headings, containers, live regions, pane titles), builds TalkBack-style announcement
 * text (label, state, role, hint, {@code stateDescription}, collection info), and acts strictly
 * through accessibility actions ({@code ACTION_ACCESSIBILITY_FOCUS}, {@code ACTION_CLICK}, {@code
 * ACTION_LONG_CLICK}, {@code ACTION_SCROLL_FORWARD}/{@code BACKWARD}, and custom actions).
 *
 * <p>Because TalkBack itself is closed-source, the ordering and phrasing are documented
 * approximations intended to verify whether a screen-reader or switch-access user can reach and
 * activate every control in a flow.
 */
final class ScreenReader {

  static final String PROPERTY = "composeai.simulator.screenReader";

  private static final int MAX_DEPTH = 80;
  private static final int MAX_NODES = 8000;
  private static final int MAX_TRANSCRIPT = 2000;

  private static Method getChildId;
  private static Method getAccessibilityViewId;

  /** One live accessibility node with its backing view/provider so actions can be performed. */
  static final class A11yNode {
    final View hostView;
    final AccessibilityNodeProvider provider;
    final int virtualId;
    final String key;
    final String cls;
    final String text;
    final String desc;
    final String stateDescription;
    final String hint;
    final String paneTitle;
    final String resourceId;
    final Rect bounds = new Rect();
    final boolean visibleToUser;
    final boolean importantForAccessibility;
    final boolean screenReaderFocusable;
    final boolean focusable;
    final boolean clickable;
    final boolean longClickable;
    final boolean checkable;
    final boolean checked;
    final boolean scrollable;
    final boolean editable;
    final boolean selected;
    final boolean enabled;
    final boolean password;
    final boolean heading;
    final int liveRegion;
    final int traversalBeforeViewId;
    final int traversalAfterViewId;
    final int rowCount;
    final int columnCount;
    final int rowIndex;
    final int columnIndex;
    final boolean hasCollectionItem;
    final List<ActionEntry> actions = new ArrayList<>();
    final List<A11yNode> children = new ArrayList<>();

    /** Merged spoken label when a clickable/screenReaderFocusable container groups child text. */
    String mergedLabel;

    boolean unlabelled;
    String announcement;

    A11yNode(
        View hostView,
        AccessibilityNodeProvider provider,
        int virtualId,
        AccessibilityNodeInfo info) {
      this.hostView = hostView;
      this.provider = provider;
      this.virtualId = virtualId;
      this.key = System.identityHashCode(hostView) + ":" + virtualId;
      CharSequence clsSeq = info.getClassName();
      this.cls =
          clsSeq != null
              ? clsSeq.toString()
              : (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID
                  ? hostView.getClass().getName()
                  : null);
      this.text = nonEmpty(info.getText());
      this.desc = nonEmpty(info.getContentDescription());
      this.resourceId = nonEmpty(info.getViewIdResourceName());
      this.hint = Build.VERSION.SDK_INT >= 26 ? nonEmpty(info.getHintText()) : null;
      this.stateDescription =
          Build.VERSION.SDK_INT >= 30 ? nonEmpty(info.getStateDescription()) : null;
      this.paneTitle = Build.VERSION.SDK_INT >= 28 ? nonEmpty(info.getPaneTitle()) : null;
      info.getBoundsInScreen(this.bounds);
      this.visibleToUser = info.isVisibleToUser();
      this.importantForAccessibility =
          Build.VERSION.SDK_INT < 24 || info.isImportantForAccessibility();
      this.screenReaderFocusable = Build.VERSION.SDK_INT >= 28 && info.isScreenReaderFocusable();
      this.focusable = info.isFocusable();
      this.clickable = info.isClickable();
      this.longClickable = info.isLongClickable();
      this.checkable = info.isCheckable();
      this.checked = info.isChecked();
      this.scrollable = info.isScrollable();
      this.editable = info.isEditable();
      this.selected = info.isSelected();
      this.enabled = info.isEnabled();
      this.password = info.isPassword();
      this.heading = Build.VERSION.SDK_INT >= 28 && info.isHeading();
      this.liveRegion = info.getLiveRegion();
      if (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) {
        this.traversalBeforeViewId = hostView.getAccessibilityTraversalBefore();
        this.traversalAfterViewId = hostView.getAccessibilityTraversalAfter();
      } else {
        this.traversalBeforeViewId = View.NO_ID;
        this.traversalAfterViewId = View.NO_ID;
      }
      AccessibilityNodeInfo.CollectionInfo col = info.getCollectionInfo();
      if (col != null) {
        this.rowCount = col.getRowCount();
        this.columnCount = col.getColumnCount();
      } else {
        this.rowCount = -1;
        this.columnCount = -1;
      }
      AccessibilityNodeInfo.CollectionItemInfo item = info.getCollectionItemInfo();
      if (item != null) {
        this.hasCollectionItem = true;
        this.rowIndex = item.getRowIndex();
        this.columnIndex = item.getColumnIndex();
      } else {
        this.hasCollectionItem = false;
        this.rowIndex = -1;
        this.columnIndex = -1;
      }
      for (AccessibilityNodeInfo.AccessibilityAction action : info.getActionList()) {
        actions.add(new ActionEntry(action.getId(), nonEmpty(action.getLabel())));
      }
    }

    boolean isInteractive() {
      return clickable || longClickable || checkable || editable;
    }

    boolean isActionable() {
      return isInteractive() || scrollable || hasCustomAction();
    }

    boolean hasCustomAction() {
      for (ActionEntry a : actions) {
        if (a.label != null && a.id >= 0x01000000) return true;
        if (a.id > AccessibilityNodeInfo.ACTION_DISMISS && a.label != null) return true;
      }
      return false;
    }

    boolean hasAction(int actionId) {
      for (ActionEntry a : actions) {
        if (a.id == actionId) return true;
      }
      return false;
    }

    String ownLabel() {
      if (desc != null) return desc;
      if (text != null) return text;
      return null;
    }

    String effectiveLabel() {
      if (mergedLabel != null) return mergedLabel;
      if (desc != null) return desc;
      if (text != null) return text;
      if (editable && hint != null) return hint;
      return null;
    }

    boolean performAction(int actionId, Bundle args) {
      if (provider != null && virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) {
        return provider.performAction(virtualId, actionId, args);
      }
      return hostView.performAccessibilityAction(actionId, args);
    }

    JSONObject toJson() {
      Protocol.Json json = new Protocol.Json();
      if (cls != null) json.put("cls", cls);
      if (text != null) json.put("text", text);
      if (desc != null) json.put("desc", desc);
      if (resourceId != null) json.put("resourceId", resourceId);
      if (hint != null) json.put("hint", hint);
      if (stateDescription != null) json.put("state", stateDescription);
      if (paneTitle != null) json.put("paneTitle", paneTitle);
      json.put("announcement", announcement != null ? announcement : "");
      if (unlabelled) json.put("unlabelled", true);
      if (heading) json.put("heading", true);
      if (liveRegion != View.ACCESSIBILITY_LIVE_REGION_NONE) {
        json.put(
            "liveRegion",
            liveRegion == View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE ? "assertive" : "polite");
      }
      json.put(
          "bounds",
          new JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom));
      JSONArray flags = new JSONArray();
      if (clickable) flags.put("clickable");
      if (longClickable) flags.put("longClickable");
      if (checkable) flags.put(checked ? "checked" : "unchecked");
      if (scrollable) flags.put("scrollable");
      if (editable) flags.put("editable");
      if (selected) flags.put("selected");
      if (password) flags.put("password");
      if (!enabled) flags.put("disabled");
      if (heading) flags.put("heading");
      if (screenReaderFocusable) flags.put("screenReaderFocusable");
      if (flags.length() > 0) json.put("flags", flags);
      JSONArray custom = new JSONArray();
      for (ActionEntry a : actions) {
        if (a.label != null) {
          custom.put(new Protocol.Json().put("id", a.id).put("label", a.label).object());
        }
      }
      if (custom.length() > 0) json.put("customActions", custom);
      return json.object();
    }
  }

  static final class ActionEntry {
    final int id;
    final String label;

    ActionEntry(int id, String label) {
      this.id = id;
      this.label = label;
    }
  }

  private final Context app;
  private final Protocol protocol;
  private boolean enabled;
  private String focusedKey;
  private int focusedIndex = -1;
  private final List<JSONObject> transcript = new ArrayList<>();
  private final Map<String, JSONObject> unlabelledSeen = new LinkedHashMap<>();
  private final List<JSONObject> unreachable = new ArrayList<>();
  private final Map<String, String> lastLiveRegionText = new HashMap<>();

  ScreenReader(Context app, Protocol protocol) {
    this.app = app;
    this.protocol = protocol;
    if (Boolean.parseBoolean(System.getProperty(PROPERTY, "false"))) {
      setEnabled(true);
    }
  }

  boolean isEnabled() {
    return enabled;
  }

  void setEnabled(boolean on) {
    if (this.enabled == on) return;
    this.enabled = on;
    SimulatorShadowAccessibilityManager.setScreenReaderEnabled(app, on);
    if (on) {
      SimulatorShadowAccessibilityManager.setEventListener(this::onAccessibilityEvent);
    } else {
      SimulatorShadowAccessibilityManager.setEventListener(null);
      focusedKey = null;
      focusedIndex = -1;
    }
  }

  private void onAccessibilityEvent(AccessibilityEvent event) {
    if (!enabled || event == null) return;
    int type = event.getEventType();
    if (type == AccessibilityEvent.TYPE_ANNOUNCEMENT) {
      String text = joinEventText(event);
      if (text != null) {
        recordAnnouncement(text, "announcement", null);
      }
      return;
    }
    if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        || type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
      AccessibilityNodeInfo source = event.getSource();
      if (source != null && source.getLiveRegion() != View.ACCESSIBILITY_LIVE_REGION_NONE) {
        String text = nonEmpty(source.getContentDescription());
        if (text == null) text = nonEmpty(source.getText());
        if (text == null) text = joinEventText(event);
        if (text != null) {
          String liveKey = liveRegionKey(source);
          String prev = lastLiveRegionText.put(liveKey, text);
          if (!text.equals(prev)) {
            recordAnnouncement(text, "liveRegion", null);
          }
        }
      }
    }
  }

  private static String joinEventText(AccessibilityEvent event) {
    StringBuilder sb = new StringBuilder();
    for (CharSequence part : event.getText()) {
      if (part != null && part.length() > 0) {
        if (sb.length() > 0) sb.append(", ");
        sb.append(part);
      }
    }
    return sb.length() > 0 ? sb.toString() : null;
  }

  private static String liveRegionKey(AccessibilityNodeInfo source) {
    String id = nonEmpty(source.getViewIdResourceName());
    if (id != null) return "id:" + id;
    Rect b = new Rect();
    source.getBoundsInScreen(b);
    return source.getClassName() + "@" + b.left + "," + b.top + "," + b.right + "," + b.bottom;
  }

  /**
   * Executes the {@code screenReader} control command.
   *
   * <p>Operations ({@code op}): {@code enable}, {@code disable}, {@code status}, {@code next},
   * {@code previous}, {@code nextHeading}, {@code previousHeading}, {@code to}, {@code activate},
   * {@code longClick}, {@code customAction}, {@code scroll}, {@code nodes}, {@code transcript},
   * {@code report}, {@code clearTranscript}, {@code scan}. Passing {@code switchAccess: true}
   * restricts traversal to actionable controls (switch-access linear scanning).
   */
  JSONObject command(JSONObject c, Set<Object> hiddenWindowTokens, int displayId)
      throws JSONException {
    if (c.has("enabled") && !c.has("op")) {
      setEnabled(c.getBoolean("enabled"));
      return status(hiddenWindowTokens, displayId, c.optBoolean("switchAccess", false));
    }
    String op = c.optString("op", "status").toLowerCase(Locale.ROOT);
    boolean switchMode = c.optBoolean("switchAccess", false);
    switch (op) {
      case "enable":
      case "on":
        setEnabled(true);
        return status(hiddenWindowTokens, displayId, switchMode);
      case "disable":
      case "off":
        setEnabled(false);
        return status(hiddenWindowTokens, displayId, switchMode);
      case "status":
        return status(hiddenWindowTokens, displayId, switchMode);
      case "nodes":
      case "list":
        return listNodes(hiddenWindowTokens, displayId, switchMode);
      case "scan":
        return scan(hiddenWindowTokens, displayId, switchMode);
      case "transcript":
      case "report":
        return report();
      case "cleartranscript":
      case "clear":
        transcript.clear();
        unlabelledSeen.clear();
        unreachable.clear();
        focusedKey = null;
        focusedIndex = -1;
        return report();
      case "next":
        ensureEnabled();
        return step(hiddenWindowTokens, displayId, +1, c.optInt("count", 1), false, switchMode);
      case "previous":
      case "prev":
        ensureEnabled();
        return step(hiddenWindowTokens, displayId, -1, c.optInt("count", 1), false, switchMode);
      case "nextheading":
        ensureEnabled();
        return step(hiddenWindowTokens, displayId, +1, c.optInt("count", 1), true, switchMode);
      case "previousheading":
      case "prevheading":
        ensureEnabled();
        return step(hiddenWindowTokens, displayId, -1, c.optInt("count", 1), true, switchMode);
      case "to":
        ensureEnabled();
        return moveTo(c, hiddenWindowTokens, displayId, switchMode);
      case "activate":
      case "click":
        ensureEnabled();
        return activate(hiddenWindowTokens, displayId, AccessibilityNodeInfo.ACTION_CLICK, switchMode);
      case "longclick":
        ensureEnabled();
        return activate(
            hiddenWindowTokens, displayId, AccessibilityNodeInfo.ACTION_LONG_CLICK, switchMode);
      case "customaction":
        ensureEnabled();
        return customAction(c, hiddenWindowTokens, displayId, switchMode);
      case "scroll":
        ensureEnabled();
        return scroll(c, hiddenWindowTokens, displayId, switchMode);
      default:
        throw new IllegalArgumentException(
            "unknown screenReader op: "
                + op
                + " (expected enable, disable, status, next, previous, nextHeading,"
                + " previousHeading, to, activate, longClick, customAction, scroll, nodes,"
                + " transcript, report, clearTranscript, scan)");
    }
  }

  private void ensureEnabled() {
    if (!enabled) setEnabled(true);
  }

  private JSONObject status(Set<Object> hiddenWindowTokens, int displayId, boolean switchMode) {
    List<A11yNode> nodes = traversalList(hiddenWindowTokens, displayId, switchMode);
    int idx = resolveFocusedIndex(nodes);
    Protocol.Json json =
        new Protocol.Json()
            .put("enabled", enabled)
            .put("switchAccess", switchMode)
            .put("count", nodes.size())
            .put("index", idx)
            .put("transcriptCount", transcript.size())
            .put("unlabelledCount", unlabelledSeen.size())
            .put("unreachableCount", unreachable.size());
    if (idx >= 0 && idx < nodes.size()) {
      A11yNode cur = nodes.get(idx);
      json.put("focused", cur.toJson());
      json.put("announcement", cur.announcement);
    }
    return json.object();
  }

  private JSONObject listNodes(Set<Object> hiddenWindowTokens, int displayId, boolean switchMode) {
    List<A11yNode> nodes = traversalList(hiddenWindowTokens, displayId, switchMode);
    JSONArray list = new JSONArray();
    JSONArray unlabelled = new JSONArray();
    for (int i = 0; i < nodes.size(); i++) {
      A11yNode node = nodes.get(i);
      JSONObject obj = node.toJson();
      try {
        obj.put("index", i);
      } catch (JSONException ignored) {
      }
      list.put(obj);
      if (node.unlabelled) unlabelled.put(obj);
    }
    return new Protocol.Json()
        .put("count", nodes.size())
        .put("switchAccess", switchMode)
        .put("nodes", list)
        .put("unlabelled", unlabelled)
        .object();
  }

  private JSONObject scan(Set<Object> hiddenWindowTokens, int displayId, boolean switchMode) {
    List<A11yNode> nodes = traversalList(hiddenWindowTokens, displayId, switchMode);
    JSONArray unlabelled = new JSONArray();
    for (A11yNode node : nodes) {
      if (node.unlabelled) {
        recordUnlabelled(node);
        unlabelled.put(node.toJson());
      }
    }
    return new Protocol.Json()
        .put("count", nodes.size())
        .put("unlabelled", unlabelled)
        .put("unlabelledCount", unlabelled.length())
        .object();
  }

  JSONObject report() {
    JSONArray trans = new JSONArray();
    for (JSONObject entry : transcript) trans.put(entry);
    JSONArray unlab = new JSONArray();
    for (JSONObject entry : unlabelledSeen.values()) unlab.put(entry);
    JSONArray unreach = new JSONArray();
    for (JSONObject entry : unreachable) unreach.put(entry);
    return new Protocol.Json()
        .put("enabled", enabled)
        .put("transcript", trans)
        .put("unlabelled", unlab)
        .put("unreachable", unreach)
        .object();
  }

  private JSONObject step(
      Set<Object> hiddenWindowTokens,
      int displayId,
      int delta,
      int count,
      boolean headingsOnly,
      boolean switchMode) {
    List<A11yNode> nodes = traversalList(hiddenWindowTokens, displayId, switchMode);
    if (nodes.isEmpty()) {
      throw new IllegalStateException("screen reader found no focusable nodes on screen");
    }
    int steps = Math.max(1, count);
    int idx = resolveFocusedIndex(nodes);
    boolean wrapped = false;
    A11yNode target = null;
    for (int s = 0; s < steps; s++) {
      int nextIdx = findNextIndex(nodes, idx, delta, headingsOnly);
      if (nextIdx < 0) {
        throw new IllegalStateException(
            headingsOnly
                ? "no heading found in screen-reader traversal"
                : "no focusable node found in screen-reader traversal");
      }
      if ((delta > 0 && idx >= 0 && nextIdx <= idx) || (delta < 0 && idx >= 0 && nextIdx >= idx)) {
        wrapped = true;
      }
      idx = nextIdx;
      target = nodes.get(idx);
      focusNode(target, idx, headingsOnly ? "heading" : (delta > 0 ? "next" : "previous"));
    }
    return new Protocol.Json()
        .put("index", idx)
        .put("count", nodes.size())
        .put("wrapped", wrapped)
        .put("announcement", target.announcement)
        .put("focused", target.toJson())
        .object();
  }

  private int findNextIndex(List<A11yNode> nodes, int current, int delta, boolean headingsOnly) {
    int n = nodes.size();
    if (n == 0) return -1;
    int start = current < 0 ? (delta > 0 ? 0 : n - 1) : Math.floorMod(current + delta, n);
    for (int i = 0; i < n; i++) {
      int idx = Math.floorMod(start + i * delta, n);
      if (!headingsOnly || nodes.get(idx).heading) return idx;
    }
    return -1;
  }

  private JSONObject moveTo(
      JSONObject c, Set<Object> hiddenWindowTokens, int displayId, boolean switchMode)
      throws JSONException {
    List<A11yNode> nodes = traversalList(hiddenWindowTokens, displayId, switchMode);
    String label = c.has("label") ? c.getString("label") : null;
    int wantedIndex = c.optInt("index", 0);
    int start = Math.max(0, resolveFocusedIndex(nodes));
    // First, check every node reachable by linear traversal for unlabelled interactive controls
    // and find all matches in traversal order.
    List<Integer> matches = new ArrayList<>();
    for (int i = 0; i < nodes.size(); i++) {
      A11yNode node = nodes.get(i);
      if (node.unlabelled) recordUnlabelled(node);
      if (matchesTarget(node, label, c)) {
        matches.add(i);
      }
    }
    if (matches.isEmpty()) {
      String targetDesc = label != null ? "\"" + label + "\"" : c.toString();
      List<String> reachable = new ArrayList<>();
      List<String> unlab = new ArrayList<>();
      for (A11yNode node : nodes) {
        reachable.add(node.announcement);
        if (node.unlabelled) unlab.add(node.resourceId != null ? node.resourceId : node.cls);
      }
      JSONObject record =
          new Protocol.Json()
              .put("target", targetDesc)
              .put("mode", switchMode ? "switch" : "screen-reader")
              .put("reachableCount", nodes.size())
              .put("unlabelledCount", unlab.size())
              .object();
      unreachable.add(record);
      Findings.report(
          "a11y.unreachable",
          targetDesc,
          targetDesc
              + " is unreachable by "
              + (switchMode ? "switch-access" : "screen-reader")
              + " traversal"
              + (unlab.isEmpty() ? "" : " (unlabelled controls present: " + unlab + ")"),
          "high",
          record);
      throw new IllegalStateException(
          targetDesc
              + " is unreachable by "
              + (switchMode ? "switch-access" : "screen-reader")
              + " traversal; reachable: "
              + reachable
              + (unlab.isEmpty() ? "" : "; unlabelled: " + unlab));
    }
    int chosen = matches.get(Math.floorMod(wantedIndex, matches.size()));
    int traversed = 0;
    if (focusedIndex < 0) {
      // Traverse linearly from the start of the screen to the target, announcing each item.
      for (int i = 0; i <= chosen; i++) {
        focusNode(nodes.get(i), i, "to");
        traversed++;
      }
    } else if (chosen == focusedIndex) {
      focusNode(nodes.get(chosen), chosen, "to");
    } else {
      int cur = start;
      int guard = nodes.size() + 1;
      while (cur != chosen && guard-- > 0) {
        cur = (cur + 1) % nodes.size();
        focusNode(nodes.get(cur), cur, "to");
        traversed++;
      }
    }
    A11yNode target = nodes.get(chosen);
    return new Protocol.Json()
        .put("index", chosen)
        .put("count", nodes.size())
        .put("steps", traversed)
        .put("announcement", target.announcement)
        .put("focused", target.toJson())
        .object();
  }

  private JSONObject activate(
      Set<Object> hiddenWindowTokens, int displayId, int actionId, boolean switchMode) {
    List<A11yNode> nodes = traversalList(hiddenWindowTokens, displayId, switchMode);
    int idx = resolveFocusedIndex(nodes);
    if (idx < 0 || idx >= nodes.size()) {
      throw new IllegalStateException(
          "no node has screen-reader focus; move focus with next or to before activating");
    }
    A11yNode target = nodes.get(idx);
    // Snapshot live regions before activation so we can announce any polite/assertive updates.
    Map<String, String> beforeLive = snapshotLiveRegions(hiddenWindowTokens, displayId);
    boolean performed = target.performAction(actionId, null);
    if (target.editable && actionId == AccessibilityNodeInfo.ACTION_CLICK) {
      // Focusing an edit box via TalkBack double-tap also moves input focus so typing works.
      target.performAction(AccessibilityNodeInfo.ACTION_FOCUS, null);
      if (target.virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) {
        target.hostView.requestFocus();
      }
    }
    if (!performed && actionId == AccessibilityNodeInfo.ACTION_CLICK && target.editable) {
      // EditText views may not handle ACTION_CLICK as true even after taking focus.
      performed = target.hostView.hasFocus() || target.hostView.requestFocus();
    }
    if (!performed) {
      throw new IllegalStateException(
          "accessibility action "
              + (actionId == AccessibilityNodeInfo.ACTION_CLICK ? "ACTION_CLICK" : actionId)
              + " failed on "
              + target.announcement);
    }
    // Check for live-region updates triggered by the activation.
    List<String> liveAnnouncements =
        detectLiveRegionUpdates(beforeLive, hiddenWindowTokens, displayId);
    Protocol.Json result =
        new Protocol.Json()
            .put("activated", true)
            .put("announcement", target.announcement)
            .put("focused", target.toJson());
    if (!liveAnnouncements.isEmpty()) {
      result.put("liveAnnouncements", new JSONArray(liveAnnouncements));
    }
    return result.object();
  }

  private JSONObject customAction(
      JSONObject c, Set<Object> hiddenWindowTokens, int displayId, boolean switchMode)
      throws JSONException {
    List<A11yNode> nodes = traversalList(hiddenWindowTokens, displayId, switchMode);
    int idx = resolveFocusedIndex(nodes);
    if (idx < 0 || idx >= nodes.size()) {
      throw new IllegalStateException("no node has screen-reader focus for customAction");
    }
    A11yNode target = nodes.get(idx);
    String wantLabel = c.optString("label", null);
    int wantId = c.optInt("id", -1);
    ActionEntry match = null;
    for (ActionEntry a : target.actions) {
      if (wantId >= 0 && a.id == wantId) {
        match = a;
        break;
      }
      if (wantLabel != null && a.label != null && a.label.equalsIgnoreCase(wantLabel)) {
        match = a;
        break;
      }
    }
    if (match == null) {
      throw new IllegalStateException(
          "no matching custom action ("
              + (wantLabel != null ? wantLabel : wantId)
              + ") on "
              + target.announcement);
    }
    Map<String, String> beforeLive = snapshotLiveRegions(hiddenWindowTokens, displayId);
    boolean ok = target.performAction(match.id, null);
    if (!ok) {
      throw new IllegalStateException("custom action failed: " + match.label);
    }
    List<String> liveAnnouncements =
        detectLiveRegionUpdates(beforeLive, hiddenWindowTokens, displayId);
    Protocol.Json result =
        new Protocol.Json()
            .put("performed", true)
            .put("action", match.label != null ? match.label : String.valueOf(match.id))
            .put("focused", target.toJson());
    if (!liveAnnouncements.isEmpty()) {
      result.put("liveAnnouncements", new JSONArray(liveAnnouncements));
    }
    return result.object();
  }

  private JSONObject scroll(
      JSONObject c, Set<Object> hiddenWindowTokens, int displayId, boolean switchMode) {
    String dir = c.optString("direction", "forward").toLowerCase(Locale.ROOT);
    int actionId =
        (dir.equals("backward") || dir.equals("up") || dir.equals("left"))
            ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    List<A11yNode> all = allNodes(hiddenWindowTokens, displayId);
    A11yNode scrollable = null;
    for (A11yNode node : all) {
      if (node.key.equals(focusedKey) && node.scrollable) {
        scrollable = node;
        break;
      }
    }
    if (scrollable == null) {
      for (A11yNode node : all) {
        if (node.scrollable && node.visibleToUser) {
          scrollable = node;
          break;
        }
      }
    }
    if (scrollable == null) {
      throw new IllegalStateException("no scrollable node found for screen-reader scroll");
    }
    boolean ok = scrollable.performAction(actionId, null);
    return new Protocol.Json()
        .put("scrolled", ok)
        .put("direction", dir)
        .put("node", scrollable.toJson())
        .object();
  }

  private void focusNode(A11yNode node, int index, String action) {
    focusedKey = node.key;
    focusedIndex = index;
    node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
    if (node.unlabelled) recordUnlabelled(node);
    recordAnnouncement(node.announcement, action, node);
  }

  private void recordAnnouncement(String text, String action, A11yNode node) {
    Protocol.Json entry = new Protocol.Json().put("text", text).put("action", action);
    if (node != null) {
      if (node.resourceId != null) entry.put("resourceId", node.resourceId);
      if (node.cls != null) entry.put("cls", node.cls);
      if (node.unlabelled) entry.put("unlabelled", true);
    }
    JSONObject obj = entry.object();
    transcript.add(obj);
    if (transcript.size() > MAX_TRANSCRIPT) transcript.remove(0);
    protocol.event("screenReader", obj);
  }

  private void recordUnlabelled(A11yNode node) {
    if (unlabelledSeen.containsKey(node.key)) return;
    JSONObject info = node.toJson();
    unlabelledSeen.put(node.key, info);
    String subject =
        node.resourceId != null
            ? node.resourceId
            : (node.cls != null ? node.cls : "node")
                + "@"
                + node.bounds.left
                + ","
                + node.bounds.top;
    Findings.report(
        "a11y.missing-label",
        subject,
        "Unlabelled interactive control in screen-reader traversal (" + node.announcement + ")",
        "high",
        info);
  }

  private int resolveFocusedIndex(List<A11yNode> nodes) {
    if (focusedKey == null) return -1;
    for (int i = 0; i < nodes.size(); i++) {
      if (nodes.get(i).key.equals(focusedKey)) {
        focusedIndex = i;
        return i;
      }
    }
    focusedKey = null;
    focusedIndex = -1;
    return -1;
  }

  private static String liveRegionKey(A11yNode node) {
    if (node.resourceId != null) return "id:" + node.resourceId;
    return node.cls
        + "@"
        + node.bounds.left
        + ","
        + node.bounds.top
        + ","
        + node.bounds.right
        + ","
        + node.bounds.bottom;
  }

  private Map<String, String> snapshotLiveRegions(Set<Object> hiddenWindowTokens, int displayId) {
    Map<String, String> map = new LinkedHashMap<>();
    for (A11yNode node : allNodes(hiddenWindowTokens, displayId)) {
      if (node.liveRegion != View.ACCESSIBILITY_LIVE_REGION_NONE) {
        String label = node.effectiveLabel();
        String key = liveRegionKey(node);
        String text = label != null ? label : "";
        map.put(key, text);
        lastLiveRegionText.putIfAbsent(key, text);
      }
    }
    return map;
  }

  private List<String> detectLiveRegionUpdates(
      Map<String, String> before, Set<Object> hiddenWindowTokens, int displayId) {
    Map<String, String> after = snapshotLiveRegions(hiddenWindowTokens, displayId);
    List<String> announced = new ArrayList<>();
    for (Map.Entry<String, String> e : after.entrySet()) {
      String prev = before.get(e.getKey());
      String now = e.getValue();
      if (now != null && !now.isEmpty() && !now.equals(prev)) {
        String already = lastLiveRegionText.put(e.getKey(), now);
        if (!now.equals(already)) {
          recordAnnouncement(now, "liveRegion", null);
          announced.add(now);
        }
      }
    }
    return announced;
  }

  // ---------------------------------------------------------------------------------------------
  // Tree walking & TalkBack-style traversal ordering

  private List<A11yNode> allNodes(Set<Object> hiddenWindowTokens, int displayId) {
    return SystemWork.run(
        () -> {
          List<A11yNode> windows = walkWindows(hiddenWindowTokens, displayId);
          List<A11yNode> flat = new ArrayList<>();
          for (A11yNode w : windows) collectAll(w, flat);
          return flat;
        });
  }

  private static void collectAll(A11yNode node, List<A11yNode> into) {
    into.add(node);
    for (A11yNode child : node.children) collectAll(child, into);
  }

  /**
   * Computes the ordered list of nodes visited by screen-reader traversal (or actionable-only nodes
   * when [switchMode] is true).
   */
  List<A11yNode> traversalList(
      Set<Object> hiddenWindowTokens, int displayId, boolean switchMode) {
    return SystemWork.run(
        () -> {
          List<A11yNode> windows = walkWindows(hiddenWindowTokens, displayId);
          if (windows.isEmpty()) return Collections.emptyList();
          // Use the top-most window (a dialog/popup when showing, else the activity window).
          A11yNode activeWindow = windows.get(windows.size() - 1);
          List<A11yNode> focusable = new ArrayList<>();
          collectFocusable(activeWindow, focusable, switchMode);
          List<A11yNode> ordered = applyTraversalOrder(focusable);
          for (A11yNode node : ordered) {
            buildAnnouncement(node);
          }
          return ordered;
        });
  }

  private List<A11yNode> walkWindows(Set<Object> hiddenWindowTokens, int displayId) {
    int[] counter = {0};
    List<A11yNode> windows = new ArrayList<>();
    for (View root : WindowInspector.getGlobalWindowViews()) {
      if (!root.isShown()) continue;
      if (Displays.displayOf(root) != displayId) continue;
      if (hiddenWindowTokens.contains(root.getApplicationWindowToken())) continue;
      if (root.getLayoutParams() instanceof WindowManager.LayoutParams
          && hiddenWindowTokens.contains(
              ((WindowManager.LayoutParams) root.getLayoutParams()).token)) {
        continue;
      }
      A11yNode node = walkView(root, 0, counter);
      if (node != null) windows.add(node);
    }
    return windows;
  }

  private A11yNode walkView(View view, int depth, int[] counter) {
    if (!view.isShown() || depth > MAX_DEPTH || counter[0] >= MAX_NODES) return null;
    counter[0]++;
    AccessibilityNodeInfo info = view.createAccessibilityNodeInfo();
    if (info == null) return null;
    AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
    A11yNode node = new A11yNode(view, provider, AccessibilityNodeProvider.HOST_VIEW_ID, info);
    if (provider != null) {
      AccessibilityNodeInfo host =
          provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
      if (host != null) {
        walkVirtualChildren(view, provider, host, node, depth + 1, new HashSet<>(), counter);
      }
    } else if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) {
        A11yNode child = walkView(group.getChildAt(i), depth + 1, counter);
        if (child != null) node.children.add(child);
      }
    }
    return node;
  }

  private void walkVirtualChildren(
      View host,
      AccessibilityNodeProvider provider,
      AccessibilityNodeInfo parent,
      A11yNode into,
      int depth,
      Set<Integer> visited,
      int[] counter) {
    if (depth > MAX_DEPTH) return;
    for (int i = 0; i < parent.getChildCount() && counter[0] < MAX_NODES; i++) {
      long childId = childId(parent, i);
      int virtualId = (int) (childId >> 32);
      if (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) {
        View real = findByAccessibilityViewId(host, (int) childId);
        A11yNode child = real == null || real == host ? null : walkView(real, depth, counter);
        if (child != null) into.children.add(child);
        continue;
      }
      if (!visited.add(virtualId)) continue;
      AccessibilityNodeInfo info = provider.createAccessibilityNodeInfo(virtualId);
      if (info == null) continue;
      counter[0]++;
      A11yNode child = new A11yNode(host, provider, virtualId, info);
      walkVirtualChildren(host, provider, info, child, depth + 1, visited, counter);
      into.children.add(child);
    }
  }

  /**
   * TalkBack-style focusability selection: collects screen-reader focusable nodes in tree order,
   * grouping non-interactive descendant text into clickable or {@code isScreenReaderFocusable}
   * containers.
   */
  private void collectFocusable(A11yNode node, List<A11yNode> into, boolean switchMode) {
    if (!node.visibleToUser) return;
    boolean hasBounds = node.bounds.width() > 0 && node.bounds.height() > 0;
    if (switchMode) {
      // Switch access scans actionable controls only.
      if (hasBounds && node.importantForAccessibility && node.isActionable() && !node.scrollable) {
        if (node.ownLabel() == null && !node.children.isEmpty()) {
          node.mergedLabel = collectNonInteractiveText(node);
        }
        into.add(node);
        // Still descend if a container has interactive children inside it.
        for (A11yNode child : node.children) collectFocusable(child, into, true);
        return;
      }
      for (A11yNode child : node.children) collectFocusable(child, into, true);
      return;
    }

    if (hasBounds && node.importantForAccessibility) {
      boolean isGroup = node.screenReaderFocusable || node.isInteractive();
      if (isGroup && !hasInteractiveDescendant(node)) {
        if (node.ownLabel() == null && !node.children.isEmpty()) {
          node.mergedLabel = collectNonInteractiveText(node);
        }
        into.add(node);
        // Non-interactive children are merged into this group's announcement, as TalkBack does.
        return;
      }
      if (isGroup) {
        // Container is interactive/focusable AND also contains interactive descendants:
        // only focus the container itself if it has its own label or is directly clickable.
        if (node.ownLabel() != null || node.clickable) {
          into.add(node);
        }
        for (A11yNode child : node.children) collectFocusable(child, into, false);
        return;
      }
      if (node.heading || node.ownLabel() != null) {
        into.add(node);
        return;
      }
    }
    for (A11yNode child : node.children) collectFocusable(child, into, false);
  }

  private static boolean hasInteractiveDescendant(A11yNode node) {
    for (A11yNode child : node.children) {
      if (child.visibleToUser && (child.isInteractive() || hasInteractiveDescendant(child))) {
        return true;
      }
    }
    return false;
  }

  private static String collectNonInteractiveText(A11yNode node) {
    List<String> parts = new ArrayList<>();
    collectTextParts(node, parts);
    return parts.isEmpty() ? null : String.join(", ", parts);
  }

  private static void collectTextParts(A11yNode node, List<String> parts) {
    for (A11yNode child : node.children) {
      if (!child.visibleToUser) continue;
      if (child.isInteractive()) continue;
      String label = child.ownLabel();
      if (label != null) {
        parts.add(label);
      } else {
        collectTextParts(child, parts);
      }
    }
  }

  /**
   * Reorders [nodes] according to {@code accessibilityTraversalBefore} / {@code
   * accessibilityTraversalAfter} view ids using a stable topological sort (preserving original tree
   * order for unconstrained nodes and gracefully breaking cycles).
   */
  private static List<A11yNode> applyTraversalOrder(List<A11yNode> nodes) {
    int n = nodes.size();
    boolean anyConstraint = false;
    Map<Integer, Integer> indexByViewId = new HashMap<>();
    for (int i = 0; i < n; i++) {
      A11yNode node = nodes.get(i);
      if (node.virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) {
        int id = node.hostView.getId();
        if (id != View.NO_ID) indexByViewId.put(id, i);
      }
      if (node.traversalBeforeViewId != View.NO_ID || node.traversalAfterViewId != View.NO_ID) {
        anyConstraint = true;
      }
    }
    if (!anyConstraint) return nodes;

    List<List<Integer>> adj = new ArrayList<>(n);
    for (int i = 0; i < n; i++) adj.add(new ArrayList<>());
    int[] indegree = new int[n];
    for (int i = 0; i < n; i++) {
      A11yNode node = nodes.get(i);
      if (node.traversalBeforeViewId != View.NO_ID) {
        Integer anchor = indexByViewId.get(node.traversalBeforeViewId);
        if (anchor != null && anchor != i && !adj.get(i).contains(anchor)) {
          adj.get(i).add(anchor);
          indegree[anchor]++;
        }
      }
      if (node.traversalAfterViewId != View.NO_ID) {
        Integer anchor = indexByViewId.get(node.traversalAfterViewId);
        if (anchor != null && anchor != i && !adj.get(anchor).contains(i)) {
          adj.get(anchor).add(i);
          indegree[i]++;
        }
      }
    }

    java.util.PriorityQueue<Integer> ready = new java.util.PriorityQueue<>();
    for (int i = 0; i < n; i++) {
      if (indegree[i] == 0) ready.add(i);
    }
    List<A11yNode> ordered = new ArrayList<>(n);
    boolean[] emitted = new boolean[n];
    while (!ready.isEmpty()) {
      int u = ready.poll();
      emitted[u] = true;
      ordered.add(nodes.get(u));
      for (int v : adj.get(u)) {
        if (--indegree[v] == 0) ready.add(v);
      }
    }
    // Any remaining nodes participate in a cycle; append them in their original tree order.
    if (ordered.size() < n) {
      for (int i = 0; i < n; i++) {
        if (!emitted[i]) ordered.add(nodes.get(i));
      }
    }
    return ordered;
  }

  /** Builds a TalkBack-style announcement string for [node] and sets {@code node.unlabelled}. */
  static void buildAnnouncement(A11yNode node) {
    List<String> parts = new ArrayList<>();
    String label = node.effectiveLabel();
    if (label == null) {
      if (node.isInteractive()) {
        node.unlabelled = true;
        parts.add("Unlabelled");
      }
    } else {
      parts.add(label);
    }

    // State: stateDescription > checked/unchecked > selected > disabled.
    if (node.stateDescription != null) {
      parts.add(node.stateDescription);
    } else if (node.checkable) {
      boolean isSwitch = node.cls != null && node.cls.endsWith("Switch");
      parts.add(
          isSwitch ? (node.checked ? "on" : "off") : (node.checked ? "checked" : "not checked"));
    }
    if (node.selected) parts.add("selected");
    if (!node.enabled) parts.add("disabled");

    // Role.
    String role = roleFor(node);
    if (role != null) parts.add(role);

    // Hint (if distinct from label).
    if (node.hint != null && !node.hint.equals(label)) {
      parts.add(node.hint);
    }

    // Collection item position.
    if (node.hasCollectionItem && node.rowIndex >= 0) {
      if (node.columnIndex >= 0) {
        parts.add("row " + (node.rowIndex + 1) + ", column " + (node.columnIndex + 1));
      } else {
        parts.add("item " + (node.rowIndex + 1));
      }
    }

    node.announcement = String.join(", ", parts);
  }

  private static String roleFor(A11yNode node) {
    if (node.heading) return "heading";
    String cls = node.cls != null ? node.cls : "";
    if (node.editable || cls.endsWith("EditText")) return "edit box";
    if (cls.endsWith("CheckBox")) return "checkbox";
    if (cls.endsWith("Switch") || cls.endsWith("ToggleButton")) return "switch";
    if (cls.endsWith("RadioButton")) return "radio button";
    if (cls.endsWith("SeekBar")) return "slider";
    if (cls.endsWith("ImageButton") || cls.endsWith("Button")) return "button";
    if (cls.endsWith("ImageView")) return node.clickable ? "button" : "image";
    if (node.clickable && !node.checkable) return "button";
    return null;
  }

  private static boolean matchesTarget(A11yNode node, String label, JSONObject c)
      throws JSONException {
    if (label != null) {
      String eff = node.effectiveLabel();
      if (label.equals(node.text) || label.equals(node.desc) || label.equals(eff)) return true;
      if (containsIgnoreCase(node.text, label)
          || containsIgnoreCase(node.desc, label)
          || containsIgnoreCase(eff, label)) {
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
    if (c.has("clickable")) {
      any = true;
      if (c.getBoolean("clickable") != node.clickable) return false;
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

  private static View findByAccessibilityViewId(View root, int id) {
    try {
      if (getAccessibilityViewId == null) {
        getAccessibilityViewId = View.class.getDeclaredMethod("getAccessibilityViewId");
        getAccessibilityViewId.setAccessible(true);
      }
      if ((int) getAccessibilityViewId.invoke(root) == id) return root;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot read accessibility view ids", e);
    }
    if (root instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) root;
      for (int i = 0; i < group.getChildCount(); i++) {
        View found = findByAccessibilityViewId(group.getChildAt(i), id);
        if (found != null) return found;
      }
    }
    return null;
  }
}

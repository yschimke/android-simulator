package ee.schimke.composeai.simulator;

import android.graphics.Rect;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inspector.WindowInspector;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The on-screen UI as accessibility nodes: classic views through {@code
 * View.createAccessibilityNodeInfo()}, and anything that exposes an {@link
 * AccessibilityNodeProvider} — a Compose {@code AndroidComposeView} above all — through its virtual
 * node tree, so Compose semantics (text, content descriptions, {@code testTag}s exposed as resource
 * ids, click and scroll actions) appear alongside views.
 *
 * <p>Only the windows a user could see on one display are walked: the resumed activity's, and
 * dialogs and popups on top of it. Stopped activities further down the back stack are skipped.
 */
final class Hierarchy {

  private static final int MAX_DEPTH = 80;
  private static final int MAX_NODES = 8000;

  /** One node, kept as data so both the dump and the selectors read the same snapshot. */
  static final class Node {
    String cls;
    String text;
    String desc;
    String id;
    String hint;
    String state;
    final Rect bounds = new Rect();
    final List<String> flags = new ArrayList<>();
    final List<Node> children = new ArrayList<>();

    /**
     * Where this node is drawn among its siblings, 0 first (under the rest): the view's place in
     * its parent's drawing order, else its index. Not in the JSON; picking reads it.
     */
    int drawRank;

    /**
     * A TextView's text size in pixels, and whether it is bold; 0 where it is not known (Compose's
     * text, which says nothing of its size). Not in the JSON; the findings' contrast rule reads it.
     */
    float textSizePx;

    boolean bold;

    /**
     * A View's id as {@code pkg:id/name}, which its accessibility node leaves out unless a service
     * asks for it. Not in the JSON; {@link UiAutomatorDump} reads it.
     */
    String viewId;

    /** Whether it can take focus. Not in the JSON; {@link UiAutomatorDump} reads it. */
    boolean focusable;

    /** The package it says it is from. Not in the JSON; {@link UiAutomatorDump} reads it. */
    String packageName;

    /** Whether an accessibility provider reported it (a WebView's page, Compose): not a View. */
    boolean virtual;

    /**
     * Where a TextView's text is drawn on screen, inside its bounds (gravity and padding place it):
     * null where not known. Not in the JSON; the findings' overlap rule reads it.
     */
    Rect textBounds;

    boolean has(String flag) {
      return flags.contains(flag);
    }

    JSONObject toJson(boolean recursive) {
      Protocol.Json json = new Protocol.Json();
      json.put("cls", cls);
      if (text != null) json.put("text", text);
      if (desc != null) json.put("desc", desc);
      if (id != null) json.put("resourceId", id);
      if (hint != null) json.put("hint", hint);
      if (state != null) json.put("state", state);
      json.put(
          "bounds",
          new JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom));
      if (!flags.isEmpty()) json.put("flags", new JSONArray(flags));
      if (recursive && !children.isEmpty()) {
        JSONArray kids = new JSONArray();
        for (Node child : children) kids.put(child.toJson(true));
        json.put("children", kids);
      }
      return json.object();
    }
  }

  private static Method getChildId;
  private static Method getAccessibilityViewId;

  private int count;

  /** The window views {@link #windowsOf} returned, in the same order. */
  final List<View> windowRoots = new ArrayList<>();

  /** Snapshots every visible window on display [displayId], top-most last ({@link SystemWork}). */
  List<Node> snapshot(Set<Object> hiddenWindowTokens, int displayId) {
    return SystemWork.run(() -> walk(hiddenWindowTokens, displayId));
  }

  /**
   * Snapshots an activity's windows ({@link SystemWork}), top-most last: [decor]'s and those shown
   * on its behalf, its dialogs and popups, which carry its window token. Not the simulator's own
   * windows (its status and navigation bars), which have tokens of their own.
   */
  List<Node> windowsOf(View decor) {
    return SystemWork.run(
        () -> {
          count = 0;
          windowRoots.clear();
          List<Node> windows = new ArrayList<>();
          Object token = decor.getApplicationWindowToken();
          for (View root : WindowInspector.getGlobalWindowViews()) {
            if (!root.isShown()) continue;
            boolean own =
                root == decor || (token != null && token == root.getApplicationWindowToken());
            if (!own && root.getLayoutParams() instanceof android.view.WindowManager.LayoutParams) {
              own =
                  token != null
                      && token
                          == ((android.view.WindowManager.LayoutParams) root.getLayoutParams())
                              .token;
            }
            if (!own) continue;
            Node node = view(root, 0);
            if (node != null) {
              markTextOverlaps(node);
              windows.add(node);
              windowRoots.add(root);
            }
          }
          return windows;
        });
  }

  /**
   * The active window on display [displayId] ({@link Displays#activeWindow}), which is all {@code
   * uiautomator dump} writes; null when none shows.
   */
  Node activeWindow(int displayId) {
    return SystemWork.run(
        () -> {
          count = 0;
          View root = Displays.activeWindow(displayId);
          return root == null ? null : view(root, 0);
        });
  }

  private List<Node> walk(Set<Object> hiddenWindowTokens, int displayId) {
    count = 0;
    boolean spatialActive = SimulatorHooks.spatialDisplayActive(displayId);
    if (spatialActive) SimulatorHooks.beginSpatialHierarchy(displayId);
    List<Node> windows = new ArrayList<>();
    for (View root : shownRoots(hiddenWindowTokens, displayId)) {
      Node node = view(root, 0);
      if (node != null) {
        markTextOverlaps(node);
        if (spatialActive && SimulatorHooks.isSpatialPanelRoot(root)) {
          if (!projectSpatialTree(root, node)) continue;
        }
        windows.add(node);
      }
    }
    return windows;
  }

  /**
   * The window roots a person sees on display [displayId], bottom-most first: not a stopped
   * activity's, nor its dialogs'. The view hierarchy and the Compose tree ({@link ComposeTree}) both
   * read these.
   */
  static List<View> shownRoots(Set<Object> hiddenWindowTokens, int displayId) {
    boolean spatialActive = SimulatorHooks.spatialDisplayActive(displayId);
    List<View> roots = new ArrayList<>();
    for (View root : WindowInspector.getGlobalWindowViews()) {
      if (!root.isShown()) continue;
      if (Displays.displayOf(root) != displayId) continue;
      if (hiddenWindowTokens.contains(root.getApplicationWindowToken())) continue;
      // A stopped activity's dialog: a window of its own, carrying the activity's token.
      if (root.getLayoutParams() instanceof android.view.WindowManager.LayoutParams
          && hiddenWindowTokens.contains(
              ((android.view.WindowManager.LayoutParams) root.getLayoutParams()).token)) {
        continue;
      }
      if (spatialActive && SimulatorHooks.isSpatialHiddenMainRoot(root)) continue;
      roots.add(root);
    }
    return roots;
  }

  private static boolean projectSpatialTree(View root, Node node) {
    if (!SimulatorHooks.mapSpatialRootRect(root, node.bounds)) return false;
    if (node.textBounds != null) {
      SimulatorHooks.mapSpatialRootRect(root, node.textBounds);
    }
    for (Node child : node.children) {
      projectSpatialTree(root, child);
    }
    return true;
  }

  private Node view(View view, int depth) {
    if (!view.isShown() || depth > MAX_DEPTH || count >= MAX_NODES) return null;
    count++;
    AccessibilityNodeInfo info = view.createAccessibilityNodeInfo();
    if (info == null) return null;
    Node node = describe(info, view.getClass().getName());
    node.viewId = node.id != null ? node.id : viewId(view);
    if (view instanceof android.widget.TextView) {
      android.widget.TextView text = (android.widget.TextView) view;
      node.textSizePx = text.getTextSize();
      android.graphics.Typeface face = text.getTypeface();
      node.bold = (face != null && face.isBold()) || text.getPaint().isFakeBoldText();
      node.textBounds = textBounds(text);
      detectTextViewOverflow(text, node);
    }
    AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
    if (provider == null) provider = FlutterHost.provider(view);
    if (provider != null) {
      AccessibilityNodeInfo host =
          provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
      if (host != null) {
        java.util.Map<Integer, List<String>> composeOverflows = composeTextOverflows(view);
        virtualChildren(view, provider, host, node, depth + 1, new HashSet<>(), composeOverflows);
      }
    } else if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      int[] ranks = drawRanks(group);
      for (int i = 0; i < group.getChildCount(); i++) {
        Node child = view(group.getChildAt(i), depth + 1);
        if (child == null) continue;
        child.drawRank = ranks[i];
        node.children.add(child);
      }
    }
    return node;
  }

  /**
   * The provider's virtual children of [parent]. A child can also be a real view inside the host (a
   * Compose {@code AndroidView}): its id names that view, with no virtual part, and asking the
   * provider for it would answer the host again. Such a child is walked as a view; [visited] stops
   * any other cycle a provider reports.
   */
  private void virtualChildren(
      View host,
      AccessibilityNodeProvider provider,
      AccessibilityNodeInfo parent,
      Node into,
      int depth,
      Set<Integer> visited,
      java.util.Map<Integer, List<String>> composeOverflows) {
    if (depth > MAX_DEPTH) return;
    for (int i = 0; i < parent.getChildCount() && count < MAX_NODES; i++) {
      long childId = childId(parent, i);
      int virtualId = (int) (childId >> 32);
      if (virtualId == AccessibilityNodeProvider.HOST_VIEW_ID) {
        View real = findByAccessibilityViewId(host, (int) childId);
        Node child = real == null || real == host ? null : view(real, depth);
        if (child != null) into.children.add(child);
        continue;
      }
      if (!visited.add(virtualId)) continue;
      AccessibilityNodeInfo info = provider.createAccessibilityNodeInfo(virtualId);
      if (info == null) continue;
      count++;
      Node child = describe(info, null);
      child.virtual = true;
      List<String> extraFlags = composeOverflows.get(virtualId);
      if (extraFlags != null) {
        for (String f : extraFlags) addFlag(child, f);
      }
      virtualChildren(host, provider, info, child, depth + 1, visited, composeOverflows);
      into.children.add(child);
    }
  }

  /**
   * The {@code i}th child's node id. {@code AccessibilityNodeInfo.getChildId(int)} is hidden, but
   * the framework jar the sandbox runs is the real one: the id packs the virtual descendant id in
   * its upper 32 bits and the view's accessibility id in its lower.
   */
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

  /** The view under [root] whose (hidden) accessibility view id is [id], else null. */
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

  /** Where [view]'s laid-out text is on screen, or null before it is laid out or with no text. */
  private static Rect textBounds(android.widget.TextView view) {
    android.text.Layout layout = view.getLayout();
    if (layout == null || layout.getLineCount() == 0 || view.length() == 0) return null;
    float left = Float.MAX_VALUE;
    float right = -Float.MAX_VALUE;
    for (int i = 0; i < layout.getLineCount(); i++) {
      left = Math.min(left, layout.getLineLeft(i));
      right = Math.max(right, layout.getLineRight(i));
    }
    int[] at = new int[2];
    view.getLocationOnScreen(at);
    // The total padding includes gravity's offset: where the layout's first line starts.
    int x = at[0] + view.getTotalPaddingLeft() - view.getScrollX();
    int y = at[1] + view.getTotalPaddingTop() - view.getScrollY();
    Rect bounds =
        new Rect(x + (int) Math.floor(left), y, x + (int) Math.ceil(right), y + layout.getHeight());
    Rect visible = new Rect(at[0], at[1], at[0] + view.getWidth(), at[1] + view.getHeight());
    return bounds.intersect(visible) ? bounds : null;
  }

  private static void addFlag(Node node, String flag) {
    if (!node.flags.contains(flag)) node.flags.add(flag);
  }

  /**
   * Detects text truncation, self-clipping, and parent clipping on a classic {@link
   * android.widget.TextView}, setting {@code ellipsized}, {@code clipped}, and {@code
   * textOverflow} flags on [node].
   */
  private static void detectTextViewOverflow(android.widget.TextView view, Node node) {
    android.text.Layout layout = view.getLayout();
    if (layout == null || layout.getLineCount() == 0 || view.length() == 0) return;
    boolean ellipsized = false;
    float maxLineWidth = 0f;
    for (int i = 0; i < layout.getLineCount(); i++) {
      if (layout.getEllipsisCount(i) > 0) ellipsized = true;
      maxLineWidth = Math.max(maxLineWidth, layout.getLineWidth(i));
    }
    if (ellipsized) {
      addFlag(node, "ellipsized");
      addFlag(node, "textOverflow");
    }
    int availW = view.getWidth() - view.getTotalPaddingLeft() - view.getTotalPaddingRight();
    int availH = view.getHeight() - view.getTotalPaddingTop() - view.getTotalPaddingBottom();
    boolean clipped = false;
    if (!node.has("scrollable") && view.getWidth() > 0 && view.getHeight() > 0) {
      if (availW >= 0 && maxLineWidth > availW + 2f) clipped = true;
      if (availH >= 0 && layout.getHeight() > availH + 2) clipped = true;
    }
    // Check if an ancestor ViewGroup clips this TextView's laid-out text bounds.
    if (!clipped && view.getWidth() > 0 && view.getHeight() > 0) {
      int[] at = new int[2];
      view.getLocationOnScreen(at);
      float left = Float.MAX_VALUE;
      float right = -Float.MAX_VALUE;
      for (int i = 0; i < layout.getLineCount(); i++) {
        left = Math.min(left, layout.getLineLeft(i));
        right = Math.max(right, layout.getLineRight(i));
      }
      int x = at[0] + view.getTotalPaddingLeft() - view.getScrollX();
      int y = at[1] + view.getTotalPaddingTop() - view.getScrollY();
      int textLeft = x + (int) Math.floor(left);
      int textRight = x + (int) Math.ceil(right);
      int textTop = y;
      int textBottom = y + layout.getHeight();
      android.view.ViewParent parent = view.getParent();
      while (parent instanceof ViewGroup) {
        ViewGroup group = (ViewGroup) parent;
        String clsName = group.getClass().getName();
        // Scrollable containers intentionally clip off-screen items.
        if (group.canScrollVertically(1)
            || group.canScrollVertically(-1)
            || group.canScrollHorizontally(1)
            || group.canScrollHorizontally(-1)
            || clsName.contains("ScrollView")
            || clsName.contains("RecyclerView")
            || clsName.contains("ListView")) {
          break;
        }
        if (group.getClipChildren() && group.getWidth() > 0 && group.getHeight() > 0) {
          int[] pat = new int[2];
          group.getLocationOnScreen(pat);
          int pLeft = pat[0] + (group.getClipToPadding() ? group.getPaddingLeft() : 0);
          int pTop = pat[1] + (group.getClipToPadding() ? group.getPaddingTop() : 0);
          int pRight =
              pat[0] + group.getWidth() - (group.getClipToPadding() ? group.getPaddingRight() : 0);
          int pBottom =
              pat[1]
                  + group.getHeight()
                  - (group.getClipToPadding() ? group.getPaddingBottom() : 0);
          if (textLeft < pLeft - 2
              || textRight > pRight + 2
              || textTop < pTop - 2
              || textBottom > pBottom + 2) {
            clipped = true;
            break;
          }
        }
        parent = group.getParent();
      }
    }
    if (clipped) {
      addFlag(node, "clipped");
      addFlag(node, "textOverflow");
    }
  }

  /**
   * Inspects a Compose {@code AndroidComposeView}'s {@code SemanticsOwner} via reflection, invoking
   * {@code GetTextLayoutResult} on each semantics node to detect {@code
   * TextLayoutResult.hasVisualOverflow} / {@code didOverflowWidth} / {@code didOverflowHeight}.
   * Returns a map of semantics node id (matching {@link AccessibilityNodeProvider} virtual id) to
   * overflow flags.
   */
  private static java.util.Map<Integer, List<String>> composeTextOverflows(View host) {
    java.util.Map<Integer, List<String>> out = new java.util.HashMap<>();
    try {
      Method getOwner = host.getClass().getMethod("getSemanticsOwner");
      Object owner = getOwner.invoke(host);
      if (owner == null) return out;
      Set<Integer> seen = new HashSet<>();
      for (String rootMethod :
          new String[] {"getRootSemanticsNode", "getUnmergedRootSemanticsNode"}) {
        try {
          Method m = owner.getClass().getMethod(rootMethod);
          Object root = m.invoke(owner);
          if (root != null) collectComposeTextOverflows(root, seen, out);
        } catch (NoSuchMethodException ignored) {
          // Older or newer Compose version without this accessor.
        }
      }
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      // Not a Compose host view or incompatible Compose version.
    }
    return out;
  }

  private static void collectComposeTextOverflows(
      Object semanticsNode, Set<Integer> seen, java.util.Map<Integer, List<String>> out) {
    try {
      int id = (int) semanticsNode.getClass().getMethod("getId").invoke(semanticsNode);
      if (!seen.add(id)) return;
      Object config = semanticsNode.getClass().getMethod("getConfig").invoke(semanticsNode);
      if (config instanceof Iterable<?>) {
        for (Object entry : (Iterable<?>) config) {
          if (!(entry instanceof java.util.Map.Entry<?, ?>)) continue;
          java.util.Map.Entry<?, ?> pair = (java.util.Map.Entry<?, ?>) entry;
          Object key = pair.getKey();
          if (key == null) continue;
          Object keyName = key.getClass().getMethod("getName").invoke(key);
          if (!"GetTextLayoutResult".equals(keyName)) continue;
          Object action = pair.getValue();
          if (action == null) continue;
          Object fn = action.getClass().getMethod("getAction").invoke(action);
          if (fn == null) continue;
          List<Object> results = new ArrayList<>();
          Method invoke = fn.getClass().getMethod("invoke", Object.class);
          invoke.setAccessible(true);
          invoke.invoke(fn, results);
          for (Object tlr : results) {
            if (tlr == null) continue;
            boolean width =
                Boolean.TRUE.equals(tlr.getClass().getMethod("getDidOverflowWidth").invoke(tlr))
                    && linesOverflow(tlr);
            boolean height =
                Boolean.TRUE.equals(tlr.getClass().getMethod("getDidOverflowHeight").invoke(tlr));
            if (width || height) {
              List<String> flags = out.computeIfAbsent(id, k -> new ArrayList<>());
              if (!flags.contains("textOverflow")) flags.add("textOverflow");
              if (width && !flags.contains("overflowWidth")) flags.add("overflowWidth");
              if (height && !flags.contains("overflowHeight")) flags.add("overflowHeight");
            }
          }
        }
      }
      Object children = semanticsNode.getClass().getMethod("getChildren").invoke(semanticsNode);
      if (children instanceof Iterable<?>) {
        for (Object child : (Iterable<?>) children) {
          if (child != null) collectComposeTextOverflows(child, seen, out);
        }
      }
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      // Skip nodes that cannot be inspected.
    }
  }

  /**
   * Whether a Compose text's lines are wider than the text's own box. {@code didOverflowWidth} is
   * the paragraph's width against the box, and the layout result semantics hand out for a {@code
   * String} text is laid out again at the whole width it was offered: a short text in a row (235px
   * of text, 372px offered) reports overflowing with nothing cut off. Its lines are what is drawn,
   * so they decide. Without the accessors to measure them, Compose's flag stands.
   */
  private static boolean linesOverflow(Object layoutResult) {
    try {
      int boxWidth = -1;
      for (Method m : layoutResult.getClass().getMethods()) {
        if (m.getName().startsWith("getSize") && m.getParameterCount() == 0
            && m.getReturnType() == long.class) {
          boxWidth = (int) (((Long) m.invoke(layoutResult)) >> 32); // IntSize packs width high
          break;
        }
      }
      if (boxWidth < 0) return true;
      Object paragraph = layoutResult.getClass().getMethod("getMultiParagraph").invoke(layoutResult);
      Class<?> type = paragraph.getClass();
      int lines = (int) type.getMethod("getLineCount").invoke(paragraph);
      Method left = type.getMethod("getLineLeft", int.class);
      Method right = type.getMethod("getLineRight", int.class);
      float[] widths = new float[lines];
      for (int i = 0; i < lines; i++) {
        widths[i] = (float) right.invoke(paragraph, i) - (float) left.invoke(paragraph, i);
      }
      return widerThan(widths, boxWidth);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return true;
    }
  }

  /** Whether any of the lines, [lineWidths] wide, is wider than [boxWidth] by a pixel or more. */
  static boolean widerThan(float[] lineWidths, int boxWidth) {
    for (float width : lineWidths) {
      if (width >= boxWidth + 1f) return true;
    }
    return false;
  }

  /**
   * Marks non-ancestor text nodes in [window] whose text areas overlap by at least 25% of the
   * smaller box with the {@code textOverlap} flag.
   */
  static void markTextOverlaps(Node window) {
    List<Node> texts = new ArrayList<>();
    java.util.Map<Node, Node> parents = new java.util.IdentityHashMap<>();
    collectTextNodes(window, null, texts, parents);
    for (int i = 0; i < texts.size(); i++) {
      Node a = texts.get(i);
      Rect ra = a.textBounds != null ? a.textBounds : a.bounds;
      long areaA = (long) ra.width() * ra.height();
      if (areaA <= 0) continue;
      for (int j = i + 1; j < texts.size(); j++) {
        Node b = texts.get(j);
        if (a.text.equals(b.text)) continue;
        if (isAncestor(a, b, parents) || isAncestor(b, a, parents)) continue;
        Rect rb = b.textBounds != null ? b.textBounds : b.bounds;
        long areaB = (long) rb.width() * rb.height();
        if (areaB <= 0) continue;
        int w = Math.min(ra.right, rb.right) - Math.max(ra.left, rb.left);
        int h = Math.min(ra.bottom, rb.bottom) - Math.max(ra.top, rb.top);
        if (w <= 0 || h <= 0) continue;
        long overlap = (long) w * h;
        long smaller = Math.min(areaA, areaB);
        if (overlap * 4 >= smaller) {
          addFlag(a, "textOverlap");
          addFlag(b, "textOverlap");
        }
      }
    }
  }

  private static void collectTextNodes(
      Node node, Node parent, List<Node> texts, java.util.Map<Node, Node> parents) {
    if (parent != null) parents.put(node, parent);
    if (node.text != null
        && !node.text.isEmpty()
        && node.bounds.width() > 0
        && node.bounds.height() > 0) {
      texts.add(node);
    }
    for (Node child : node.children) collectTextNodes(child, node, texts, parents);
  }

  private static boolean isAncestor(Node maybeAncestor, Node node, java.util.Map<Node, Node> parents) {
    for (Node p = parents.get(node); p != null; p = parents.get(p)) {
      if (p == maybeAncestor) return true;
    }
    return false;
  }

  /** [view]'s id as {@code pkg:id/name}; null without one, or for one made at run time. */
  private static String viewId(View view) {
    int id = view.getId();
    // Resource ids have a package in their top byte; View.generateViewId() ones do not.
    if (id == View.NO_ID || (id >>> 24) == 0) return null;
    try {
      return view.getResources().getResourceName(id);
    } catch (RuntimeException e) {
      // Resources.NotFoundException: named in a catch, it would be loaded to verify this class,
      // which plain JVM tests read without Android's.
      return null;
    }
  }

  private static Node describe(AccessibilityNodeInfo info, String fallbackClass) {
    Node node = new Node();
    CharSequence cls = info.getClassName();
    node.cls = cls != null ? cls.toString() : fallbackClass;
    node.text = string(info.getText());
    node.desc = string(info.getContentDescription());
    node.id = info.getViewIdResourceName();
    node.viewId = node.id;
    node.focusable = info.isFocusable();
    node.packageName = string(info.getPackageName());
    if (Build.VERSION.SDK_INT >= 26) node.hint = string(info.getHintText());
    if (Build.VERSION.SDK_INT >= 30) node.state = string(info.getStateDescription());
    info.getBoundsInScreen(node.bounds);
    if (info.isClickable()) node.flags.add("clickable");
    if (info.isLongClickable()) node.flags.add("longClickable");
    if (info.isCheckable()) node.flags.add(info.isChecked() ? "checked" : "unchecked");
    if (info.isScrollable()) node.flags.add("scrollable");
    if (info.isEditable()) node.flags.add("editable");
    if (info.isFocused()) node.flags.add("focused");
    if (info.isSelected()) node.flags.add("selected");
    if (info.isPassword()) node.flags.add("password");
    if (!info.isEnabled()) node.flags.add("disabled");
    return node;
  }

  private static String string(CharSequence value) {
    return value == null || value.length() == 0 ? null : value.toString();
  }

  // ---------------------------------------------------------------------------------------------
  // Selectors

  /**
   * Nodes matching a selector, in tree order. Keys (all optional, all must match): {@code text} /
   * {@code desc} exact, {@code textContains} / {@code descContains} case-insensitive, {@code
   * resourceId} whole or as the part after {@code :id/} (a Compose {@code testTag} when the app
   * sets {@code testTagsAsResourceId}), {@code cls} as a class-name suffix, and {@code clickable}.
   */
  static List<Node> find(List<Node> windows, JSONObject selector) throws JSONException {
    List<Node> matches = new ArrayList<>();
    for (Node window : windows) collect(window, selector, matches);
    return matches;
  }

  private static void collect(Node node, JSONObject selector, List<Node> into)
      throws JSONException {
    if (matches(node, selector)) into.add(node);
    for (Node child : node.children) collect(child, selector, into);
  }

  private static final java.util.Set<String> SELECTOR_KEYS =
      java.util.Set.of(
          "text", "desc", "textContains", "descContains", "resourceId", "cls", "clickable");

  private static boolean matches(Node node, JSONObject selector) throws JSONException {
    if (selector.length() == 0) return false;
    java.util.Iterator<String> keys = selector.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if (!SELECTOR_KEYS.contains(key)) {
        throw new IllegalArgumentException(
            "unknown selector key: " + key + " (expected one of " + SELECTOR_KEYS + ")");
      }
    }
    if (selector.has("text") && !selector.getString("text").equals(node.text)) return false;
    if (selector.has("desc") && !selector.getString("desc").equals(node.desc)) return false;
    if (selector.has("textContains") && !contains(node.text, selector.getString("textContains"))) {
      return false;
    }
    if (selector.has("descContains") && !contains(node.desc, selector.getString("descContains"))) {
      return false;
    }
    if (selector.has("resourceId")) {
      String want = selector.getString("resourceId");
      if (node.id == null) return false;
      if (!node.id.equals(want) && !node.id.endsWith(":id/" + want)) return false;
    }
    if (selector.has("cls")
        && (node.cls == null || !node.cls.endsWith(selector.getString("cls")))) {
      return false;
    }
    if (selector.has("clickable") && selector.getBoolean("clickable") != node.has("clickable")) {
      return false;
    }
    return true;
  }

  private static boolean contains(String haystack, String needle) {
    return haystack != null
        && haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
  }

  /** Every node with something to say: text, a description, an id, or an action. */
  /**
   * The node drawn at device pixel ([x], [y]): in the top-most window that has a node there, the
   * deepest one whose bounds hold the point, a later sibling (drawn over an earlier one) first.
   * Null when no node covers it. [windows] is top-most last, as {@link #snapshot} returns them.
   */
  static Node nodeAt(List<Node> windows, int x, int y) {
    for (int i = windows.size() - 1; i >= 0; i--) {
      Node found = deepestAt(windows.get(i), x, y);
      if (found != null) return found;
    }
    return null;
  }

  private static Node deepestAt(Node node, int x, int y) {
    Rect b = node.bounds;
    if (x < b.left || x >= b.right || y < b.top || y >= b.bottom) return null;
    List<Node> onTopFirst = new ArrayList<>(node.children);
    // Stable: siblings of one rank keep their order, the later first.
    java.util.Collections.reverse(onTopFirst);
    onTopFirst.sort((a, c) -> Integer.compare(c.drawRank, a.drawRank));
    for (Node child : onTopFirst) {
      Node found = deepestAt(child, x, y);
      if (found != null) return found;
    }
    return node;
  }

  /**
   * What a touch at [target]'s centre would reach before it, if anything: the top-most clickable
   * node there, as a touch goes to the top-most clickable view under it, when that is not [target],
   * inside it or around it. A loading overlay (Hotwire's progress view over its WebView) covers the
   * page's nodes until it is hidden, though they are already in the tree. Two nodes of one
   * provider (a page's elements, Compose's) are its own business: null. [windows] is top-most last.
   */
  static Node coveredBy(List<Node> windows, Node target) {
    if (target.bounds.isEmpty()) return null;
    int x = target.bounds.centerX();
    int y = target.bounds.centerY();
    Node hit = null;
    for (int i = windows.size() - 1; i >= 0 && hit == null; i--) {
      hit = topClickableAt(windows.get(i), x, y);
    }
    if (hit == null || hit == target || encloses(hit, target) || encloses(target, hit)) return null;
    if (hit.virtual && target.virtual) return null;
    return hit;
  }

  /** The top-most clickable node under ([x], [y]) in [node], a later sibling first; else null. */
  private static Node topClickableAt(Node node, int x, int y) {
    Rect b = node.bounds;
    if (x < b.left || x >= b.right || y < b.top || y >= b.bottom) return null;
    List<Node> onTopFirst = new ArrayList<>(node.children);
    java.util.Collections.reverse(onTopFirst);
    onTopFirst.sort((a, c) -> Integer.compare(c.drawRank, a.drawRank));
    for (Node child : onTopFirst) {
      Node found = topClickableAt(child, x, y);
      if (found != null) return found;
    }
    return node.has("clickable") ? node : null;
  }

  /** Whether [inner] is [outer] or one of its descendants. */
  private static boolean encloses(Node outer, Node inner) {
    if (outer == inner) return true;
    for (Node child : outer.children) if (encloses(child, inner)) return true;
    return false;
  }

  private static Method childrenDrawingOrderEnabled;

  /**
   * Each child's place in [group]'s drawing order, as {@code ViewGroup.buildOrderedChildList} draws
   * them: the custom child drawing order when the group enables one, then a stable sort by Z
   * (elevation plus translationZ), so an elevated child is drawn over later ones.
   */
  static int[] drawRanks(ViewGroup group) {
    int count = group.getChildCount();
    List<Integer> order = new ArrayList<>(count);
    boolean custom = customDrawingOrder(group);
    for (int i = 0; i < count; i++) {
      int index = i;
      if (custom) {
        int ordered = group.getChildDrawingOrder(i);
        if (ordered >= 0 && ordered < count) index = ordered;
      }
      float z = group.getChildAt(index).getZ();
      int at = order.size();
      while (at > 0 && group.getChildAt(order.get(at - 1)).getZ() > z) at--;
      order.add(at, index);
    }
    int[] ranks = new int[count];
    for (int i = 0; i < count; i++) ranks[i] = i;
    // A custom order that repeats an index leaves the other a rank of its own index.
    for (int position = 0; position < order.size(); position++)
      ranks[order.get(position)] = position;
    return ranks;
  }

  /** {@code ViewGroup.isChildrenDrawingOrderEnabled()}, which is protected. */
  private static boolean customDrawingOrder(ViewGroup group) {
    try {
      if (childrenDrawingOrderEnabled == null) {
        Method m = ViewGroup.class.getDeclaredMethod("isChildrenDrawingOrderEnabled");
        m.setAccessible(true);
        childrenDrawingOrderEnabled = m;
      }
      return (Boolean) childrenDrawingOrderEnabled.invoke(group);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return false;
    }
  }

  static JSONArray flatten(List<Node> windows) {
    JSONArray array = new JSONArray();
    Set<Node> seen = new HashSet<>();
    for (Node window : windows) flattenInto(window, array, seen);
    return array;
  }

  private static void flattenInto(Node node, JSONArray into, Set<Node> seen) {
    boolean interesting =
        node.text != null
            || node.desc != null
            || node.id != null
            || node.has("clickable")
            || node.has("scrollable")
            || node.has("editable");
    if (interesting && seen.add(node)) into.put(node.toJson(false));
    for (Node child : node.children) flattenInto(child, into, seen);
  }
}

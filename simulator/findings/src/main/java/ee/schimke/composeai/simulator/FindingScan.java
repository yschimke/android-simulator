package ee.schimke.composeai.simulator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The {@link Findings} rules that judge one screen: its accessibility tree's geometry, and the
 * pixels under its text. Plain data in, hits out, so the rules run (and are tested) without a
 * device; {@link FindingWatch} builds the input from a {@link Hierarchy} snapshot and a screenshot.
 */
public final class FindingScan {

  private FindingScan() {}

  /** One accessibility node: bounds in screen pixels. */
  public static final class Node {
    String cls;
    String text;
    String desc;

    /** Its resource id, or a Compose test tag with {@code testTagsAsResourceId}. */
    String id;

    public int left;
    public int top;
    public int right;
    public int bottom;
    final Set<String> flags = new HashSet<>();
    final List<Node> children = new ArrayList<>();
    Node parent;

    /** Which of the scanned windows it is in, bottom-most 0. */
    int window;

    /** Its text's size in pixels, and whether bold; 0 where not known. */
    float textSizePx;

    boolean bold;

    /**
     * Where its text is drawn (left, top, right, bottom) when known: a TextView's, by its layout.
     */
    int[] textBox;

    public Node(String cls, int left, int top, int right, int bottom) {
      this.cls = cls;
      this.left = left;
      this.top = top;
      this.right = right;
      this.bottom = bottom;
    }

    public Node text(String text) {
      this.text = text;
      return this;
    }

    public Node desc(String desc) {
      this.desc = desc;
      return this;
    }

    public Node id(String id) {
      this.id = id;
      return this;
    }

    Node textSize(float px, boolean bold) {
      this.textSizePx = px;
      this.bold = bold;
      return this;
    }

    Node textBox(int left, int top, int right, int bottom) {
      this.textBox = new int[] {left, top, right, bottom};
      return this;
    }

    /** Where its text is: its text box, else its bounds. */
    int[] textArea() {
      return textBox != null ? textBox : new int[] {left, top, right, bottom};
    }

    public Node flag(String flag) {
      flags.add(flag);
      return this;
    }

    public Node add(Node child) {
      child.parent = this;
      children.add(child);
      return this;
    }

    int width() {
      return right - left;
    }

    int height() {
      return bottom - top;
    }

    boolean has(String flag) {
      return flags.contains(flag);
    }

    /** Its own text or description, else the first of its descendants'. */
    String label() {
      if (text != null) return text;
      if (desc != null) return desc;
      for (Node child : children) {
        String label = child.label();
        if (label != null) return label;
      }
      return null;
    }

    boolean descendantOf(Node other) {
      for (Node p = parent; p != null; p = p.parent) if (p == other) return true;
      return false;
    }

    JSONArray bounds() {
      return new JSONArray().put(left).put(top).put(right).put(bottom);
    }
  }

  /** The screen the nodes are on. Insets are in pixels; zero when there is no such bar. */
  public static final class Screen {
    final int width;
    final int height;
    final float density;
    public boolean round;
    public int statusBar;
    public int navigationBar;
    public int ime;

    /**
     * The display cutout's bounding rects the window reaches into, in screen pixels ({@code left,
     * top, right, bottom} each): empty with no cutout, or a window kept clear of it.
     */
    public final List<int[]> cutouts = new ArrayList<>();

    /**
     * A window's own cutout rects, by its index in the scan, where it reaches into a different part
     * of the cutout from {@link #cutouts}: a dialog, which a device keeps clear of it.
     */
    final java.util.Map<Integer, List<int[]>> windowCutouts = new java.util.HashMap<>();

    /** The cutout rects window [window] reaches into. */
    List<int[]> cutoutsOf(int window) {
      return windowCutouts.getOrDefault(window, cutouts);
    }

    public Screen(int width, int height, float density) {
      this.width = width;
      this.height = height;
      this.density = density;
    }

    float dp(int px) {
      return px / density;
    }
  }

  /** A rule broken: the rule's id, what it is about (for de-duplication), and why. */
  public static final class Hit {
    public final String id;
    public final String subject;
    public final String summary;
    public final String confidence;
    public final JSONObject evidence;

    Hit(String id, String subject, String summary, String confidence, JSONObject evidence) {
      this.id = id;
      this.subject = subject;
      this.summary = summary;
      this.confidence = confidence;
      this.evidence = evidence;
    }

    @Override
    public String toString() {
      return id + ": " + summary;
    }
  }

  /** Pixels under a text node, row-major ARGB, for {@code a11y.contrast}. */
  public interface Pixels {
    /** The pixels inside [node]'s bounds, or null when they cannot be read. */
    int[] under(Node node);
  }

  static final float MIN_TOUCH_DP = 48f;
  static final float EXPANDED_DP = 840f;
  static final float STRETCHED_TEXT_DP = 720f;
  static final float STRETCHED_BUTTON_DP = 600f;

  /**
   * Every hit on [windows] (top-most last) of a rule [on] accepts. [pixels] may be null (no
   * contrast check). The pixel rules judge only the top-most window: under a dialog the screen is
   * dimmed or covered, and its pixels are not the nodes'.
   */
  public static List<Hit> scan(List<Node> windows, Screen screen, Predicate<String> on, Pixels pixels) {
    List<Node> all = new ArrayList<>();
    for (int i = 0; i < windows.size(); i++) {
      windows.get(i).window = i;
      collect(windows.get(i), all);
    }
    List<Node> top = new ArrayList<>();
    for (Node n : all) if (n.window == windows.size() - 1) top.add(n);
    List<Hit> hits = new ArrayList<>();
    if (on.test("a11y.touch-target")) touchTargets(all, screen, hits);
    if (on.test("a11y.missing-label")) missingLabels(all, screen, hits);
    if (on.test("text.overlap")) overlaps(all, screen, hits);
    if (on.test("text.overflow")) textOverflows(all, screen, hits);
    if (on.test("wear.round-clip") && screen.round) roundClip(top, screen, pixels, hits);
    if (on.test("e2e.under-system-bar")) systemBars(all, screen, hits);
    if (on.test("e2e.under-cutout")) cutouts(all, screen, hits);
    if (on.test("e2e.ime-covers-field")) ime(all, screen, hits);
    if (on.test("adaptive.stretched")) stretched(all, screen, hits);
    if (on.test("a11y.contrast") && pixels != null) contrast(top, screen, pixels, hits);
    return hits;
  }

  private static void collect(Node node, List<Node> into) {
    into.add(node);
    for (Node child : node.children) {
      child.parent = node;
      child.window = node.window;
      collect(child, into);
    }
  }

  /**
   * Wholly inside the screen, off its edges, and not empty. On a round screen, a node cut by the
   * square's edge is scrolling past it, or a full-screen view whose pixels say more than its
   * bounds.
   */
  private static boolean wholeOnScreen(Node n, Screen s) {
    return n.width() > 0
        && n.height() > 0
        && n.left > 0
        && n.top > 0
        && n.right < s.width
        && n.bottom < s.height;
  }

  /**
   * Within the screen, edges included, and not empty. Bounds are clipped to what shows, so a node
   * flush with an edge may be whole or cut short there: judge its size only along an axis whose
   * edges it does not touch ({@link #touchesSides}, {@link #touchesTopOrBottom}).
   */
  private static boolean withinScreen(Node n, Screen s) {
    return n.width() > 0
        && n.height() > 0
        && n.left >= 0
        && n.top >= 0
        && n.right <= s.width
        && n.bottom <= s.height;
  }

  private static boolean touchesSides(Node n, Screen s) {
    return n.left <= 0 || n.right >= s.width;
  }

  private static boolean touchesTopOrBottom(Node n, Screen s) {
    return n.top <= 0 || n.bottom >= s.height;
  }

  private static boolean visible(Node n, Screen s) {
    return n.width() > 0
        && n.height() > 0
        && n.right > 0
        && n.bottom > 0
        && n.left < s.width
        && n.top < s.height;
  }

  private static JSONObject evidence(Node n) {
    FindingJson json = new FindingJson().put("cls", n.cls).put("bounds", n.bounds());
    if (n.text != null) json.put("text", n.text);
    if (n.desc != null) json.put("desc", n.desc);
    if (n.id != null) json.put("resourceId", n.id);
    return json.object();
  }

  private static String name(Node n) {
    String label = n.label();
    if (label != null) return '"' + shorten(label) + '"';
    return simpleClass(n.cls) + idSuffix(n);
  }

  /** [label]'s first line, at most 40 characters. */
  static String shorten(String label) {
    int newline = label.indexOf('\n');
    String line = newline < 0 ? label : label.substring(0, newline);
    boolean more = newline >= 0 || line.length() > 40;
    if (line.length() > 40) line = line.substring(0, 39);
    return more ? line + "..." : line;
  }

  /** " (id)" for a node with a resource id or test tag, the part after {@code :id/}. */
  private static String idSuffix(Node n) {
    if (n.id == null) return "";
    int slash = n.id.indexOf(":id/");
    return " (" + (slash < 0 ? n.id : n.id.substring(slash + 4)) + ")";
  }

  private static String simpleClass(String cls) {
    if (cls == null) return "an element";
    int dot = cls.lastIndexOf('.');
    return dot < 0 ? cls : cls.substring(dot + 1);
  }

  private static String subject(Node n) {
    String label = n.label();
    return (n.cls == null ? "" : n.cls)
        + "|"
        + (label != null ? label : n.id != null ? n.id : n.bounds().toString());
  }

  private static String dp(float value) {
    return String.format(java.util.Locale.ROOT, "%.0f dp", value);
  }

  private static void touchTargets(List<Node> all, Screen s, List<Hit> hits) {
    for (Node n : all) {
      if (!n.has("clickable") || n.has("disabled") || !withinScreen(n, s)) continue;
      float w = s.dp(n.width());
      float h = s.dp(n.height());
      // Half a dp of rounding: 48 dp at 2.625x is 126 px, 47.9997 dp. A size cut by an edge it
      // touches may be the part still on screen of something scrolling past: not judged.
      boolean narrow = !touchesSides(n, s) && w < MIN_TOUCH_DP - 0.5f;
      boolean short_ = !touchesTopOrBottom(n, s) && h < MIN_TOUCH_DP - 0.5f;
      if (!narrow && !short_) continue;
      hits.add(
          new Hit(
              "a11y.touch-target",
              subject(n),
              name(n) + " is " + dp(w) + " x " + dp(h) + ", under 48 x 48 dp",
              "high",
              evidence(n)));
    }
  }

  private static void missingLabels(List<Node> all, Screen s, List<Hit> hits) {
    for (Node n : all) {
      if (!n.has("clickable") || n.has("editable") || !visible(n, s)) continue;
      if (n.label() != null) continue;
      hits.add(
          new Hit(
              "a11y.missing-label",
              (n.cls == null ? "" : n.cls) + "|" + (n.id != null ? n.id : n.bounds().toString()),
              "a clickable "
                  + simpleClass(n.cls)
                  + idSuffix(n)
                  + " has no text or content description"
                  + (n.has("checked") || n.has("unchecked")
                      ? ": a toggle's label beside it must be merged into it (toggleable on the"
                          + " row)"
                      : ""),
              "high",
              evidence(n)));
    }
  }

  private static void overlaps(List<Node> all, Screen s, List<Hit> hits) {
    List<Node> texts = new ArrayList<>();
    for (Node n : all) if (n.text != null && visible(n, s)) texts.add(n);
    for (int i = 0; i < texts.size(); i++) {
      for (int j = i + 1; j < texts.size(); j++) {
        Node a = texts.get(i);
        Node b = texts.get(j);
        // A dialog's text over the activity's is the dialog covering it, not an overlap.
        if (a.window != b.window) continue;
        if (a.descendantOf(b) || b.descendantOf(a) || a.text.equals(b.text)) continue;
        // Where the text is, not the view: two full-screen TextViews may draw at opposite ends.
        int[] ta = a.textArea();
        int[] tb = b.textArea();
        int w = Math.min(ta[2], tb[2]) - Math.max(ta[0], tb[0]);
        int h = Math.min(ta[3], tb[3]) - Math.max(ta[1], tb[1]);
        if (w <= 0 || h <= 0) continue;
        long overlap = (long) w * h;
        long smaller =
            Math.min(
                (long) (ta[2] - ta[0]) * (ta[3] - ta[1]), (long) (tb[2] - tb[0]) * (tb[3] - tb[1]));
        if (smaller <= 0 || overlap * 4 < smaller) continue;
        JSONObject evidence =
            new FindingJson()
                .put("first", evidence(a))
                .put("second", evidence(b))
                .put("overlap", Math.round(100.0 * overlap / smaller) + "%")
                .object();
        hits.add(
            new Hit(
                "text.overlap",
                a.text + "\u0000" + b.text,
                '"' + a.text + "\" and \"" + b.text + "\" overlap",
                "medium",
                evidence));
      }
    }
  }

  private static void textOverflows(List<Node> all, Screen s, List<Hit> hits) {
    for (Node n : all) {
      if (n.text == null || !visible(n, s)) continue;
      boolean ellipsized = n.has("ellipsized");
      boolean clipped = n.has("clipped");
      boolean overflow = n.has("textOverflow") || ellipsized || clipped;
      if (!overflow) continue;
      List<String> reasons = new ArrayList<>();
      if (ellipsized) reasons.add("ellipsized");
      if (clipped) reasons.add("clipped");
      if (n.has("overflowWidth")) reasons.add("overflows width");
      if (n.has("overflowHeight")) reasons.add("overflows height");
      if (reasons.isEmpty()) reasons.add("overflows its bounds");
      JSONObject ev = evidence(n);
      try {
        ev.put("reasons", new JSONArray(reasons));
      } catch (org.json.JSONException e) {
        throw new IllegalStateException(e);
      }
      hits.add(
          new Hit(
              "text.overflow",
              subject(n),
              name(n) + " " + String.join(", ", reasons),
              "high",
              ev));
    }
  }

  /**
   * Whether a point is outside the round screen's circle, by more than a pixel. The circle is the
   * screen's inscribed one.
   */
  private static boolean outside(Screen s, double x, double y) {
    double r = Math.min(s.width, s.height) / 2.0;
    double dx = x - s.width / 2.0;
    double dy = y - s.height / 2.0;
    return Math.sqrt(dx * dx + dy * dy) > r + 1;
  }

  private static void roundClip(List<Node> all, Screen s, Pixels pixels, List<Hit> hits) {
    for (Node n : all) {
      boolean content = n.text != null || (n.has("clickable") && n.label() != null);
      if (!content) continue;
      // A node as big as the square (a full-screen TextView) says nothing by its bounds: its text,
      // drawn past the circle on the square picture the screen is cut from, does.
      if (n.text != null && pixels != null && !wholeOnScreen(n, s)) {
        int outside = textOutsideCircle(n, s, pixels);
        if (outside > 0) {
          JSONObject evidence = evidence(n);
          try {
            evidence.put("pixelsOutside", outside);
          } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
          }
          hits.add(
              new Hit(
                  "wear.round-clip",
                  subject(n),
                  "text of "
                      + name(n)
                      + " is drawn outside the round screen and cut off (a layout that cannot"
                      + " scroll)",
                  "medium",
                  evidence));
        }
        continue;
      }
      // A node cut by the square's edge is scrolling past it: the list shrinks it as it goes.
      if (!wholeOnScreen(n, s)) continue;
      double cx = (n.left + n.right) / 2.0;
      double cy = (n.top + n.bottom) / 2.0;
      // The middle of each edge: a stadium-shaped button's corners are round already, but the
      // middle of its side, or a line of text's end, is where the circle cuts what shows.
      boolean clipped =
          outside(s, n.left, cy)
              || outside(s, n.right, cy)
              || outside(s, cx, n.top)
              || outside(s, cx, n.bottom);
      if (!clipped) continue;
      hits.add(
          new Hit(
              "wear.round-clip",
              subject(n),
              name(n) + " reaches outside the round screen and is cut off",
              "medium",
              evidence(n)));
    }
  }

  /** Text pixels has [n] drawn this far outside the circle (2 px in); 0 below a glyph's worth. */
  static final int MIN_PIXELS_OUTSIDE = 12;

  /**
   * The part of [n] its text is drawn in, for reading its pixels: a TextView's laid-out text (2 px
   * around it, for the glyphs' edges), else the whole node. A button's outline or icon, outside its
   * text, is not the text.
   */
  static Node textRegion(Node n) {
    if (n.textBox == null) return n;
    Node region =
        new Node(
            n.cls,
            Math.max(n.left, n.textBox[0] - 2),
            Math.max(n.top, n.textBox[1] - 2),
            Math.min(n.right, n.textBox[2] + 2),
            Math.min(n.bottom, n.textBox[3] + 2));
    if (region.width() < 4 || region.height() < 4) return n;
    region.text = n.text;
    return region;
  }

  private static int textOutsideCircle(Node n, Screen s, Pixels pixels) {
    int[] under = pixels.under(n);
    if (under == null) return 0;
    int x0 = Math.max(0, n.left);
    int y0 = Math.max(0, n.top);
    int w = Math.min(s.width, n.right) - x0;
    int h = Math.min(s.height, n.bottom) - y0;
    if (w <= 0 || h <= 0 || under.length != w * h) return 0;
    // The background: the commonest colour inside the circle.
    Map<Integer, Integer> counts = new HashMap<>();
    double r = Math.min(s.width, s.height) / 2.0;
    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) {
        if (!inside(s, x0 + x, y0 + y, r - 2)) continue;
        counts.merge(binKey(under[y * w + x]), 1, Integer::sum);
      }
    }
    int backgroundKey = 0;
    int best = -1;
    for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
      if (e.getValue() > best) {
        best = e.getValue();
        backgroundKey = e.getKey();
      }
    }
    if (best < 0) return 0;
    double bg = luminance(backgroundKey);
    int outside = 0;
    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) {
        if (inside(s, x0 + x, y0 + y, r + 2)) continue;
        int c = under[y * w + x];
        if (binKey(c) == backgroundKey) continue;
        double l =
            0.2126 * linear((c >> 16) & 0xff)
                + 0.7152 * linear((c >> 8) & 0xff)
                + 0.0722 * linear(c & 0xff);
        if (ratio(l, bg) >= 3) outside++;
      }
    }
    return outside >= MIN_PIXELS_OUTSIDE ? outside : 0;
  }

  private static boolean inside(Screen s, int x, int y, double radius) {
    double dx = x + 0.5 - s.width / 2.0;
    double dy = y + 0.5 - s.height / 2.0;
    return dx * dx + dy * dy <= radius * radius;
  }

  private static double luminance(int binKey) {
    // A bin's middle: 5 bits a channel.
    return 0.2126 * linear(((binKey >> 10) & 0x1f) << 3 | 4)
        + 0.7152 * linear(((binKey >> 5) & 0x1f) << 3 | 4)
        + 0.0722 * linear((binKey & 0x1f) << 3 | 4);
  }

  private static void systemBars(List<Node> all, Screen s, List<Hit> hits) {
    if (s.statusBar <= 0 && s.navigationBar <= 0) return;
    for (Node n : all) {
      boolean content = n.text != null || n.has("clickable");
      if (!content || !visible(n, s)) continue;
      int underStatus = Math.max(0, Math.min(n.bottom, s.statusBar) - Math.max(n.top, 0));
      int navTop = s.height - s.navigationBar;
      int underNav =
          s.navigationBar <= 0
              ? 0
              : Math.max(0, Math.min(n.bottom, s.height) - Math.max(n.top, navTop));
      String bar = null;
      if (s.statusBar > 0 && hiddenBy(underStatus, n.height(), s.statusBar)) {
        bar = "status bar";
      } else if (s.navigationBar > 0 && hiddenBy(underNav, n.height(), s.navigationBar)) {
        bar = "navigation bar";
      }
      if (bar == null) continue;
      hits.add(
          new Hit(
              "e2e.under-system-bar",
              subject(n),
              name(n) + " draws under the " + bar,
              "medium",
              evidence(n)));
    }
  }

  /**
   * Text or a control the display cutout hides part of: overlapping a cutout's bounding rect by at
   * least {@link #CUTOUT_OVERLAP_DP} each way, not just touching it. A punch hole over a button's
   * corner counts; a notch in a status bar the node stays below does not. Landscape cutouts, at the
   * side of the screen where no bar covers them, are the case the status bar rule cannot see.
   */
  private static void cutouts(List<Node> all, Screen s, List<Hit> hits) {
    if (s.cutouts.isEmpty() && s.windowCutouts.isEmpty()) return;
    int min = Math.max(1, Math.round(CUTOUT_OVERLAP_DP * s.density));
    for (Node n : all) {
      boolean content = n.text != null || n.has("clickable");
      if (!content || !visible(n, s)) continue;
      for (int[] c : s.cutoutsOf(n.window)) {
        int w = Math.min(n.right, c[2]) - Math.max(n.left, c[0]);
        int h = Math.min(n.bottom, c[3]) - Math.max(n.top, c[1]);
        if (w < min || h < min) continue;
        JSONObject evidence = evidence(n);
        try {
          evidence.put("cutout", new JSONArray().put(c[0]).put(c[1]).put(c[2]).put(c[3]));
        } catch (org.json.JSONException e) {
          // The node's own evidence is enough.
        }
        hits.add(
            new Hit(
                "e2e.under-cutout",
                subject(n),
                name(n) + " is under the display cutout",
                "medium",
                evidence));
        break;
      }
    }
  }

  /** How far, each way, a node must reach into a cutout to be hidden by it. */
  static final float CUTOUT_OVERLAP_DP = 4f;

  /**
   * Whether a bar [barHeight] tall hides a node [height] tall [under] of which is beneath it. More
   * than half of the node, or of the bar for a node no more than twice its height: an edge brushing
   * the bar is not hidden by it. A taller node's bounds do not say where its text is (a full-screen
   * TextView's lines may be well clear of the bars), and the screenshot under a bar is the bar's.
   */
  static boolean hiddenBy(int under, int height, int barHeight) {
    if (under * 2 > height) return true;
    return height <= 2 * barHeight && under * 2 > barHeight;
  }

  private static void ime(List<Node> all, Screen s, List<Hit> hits) {
    if (s.ime <= 0) return;
    int imeTop = s.height - s.ime;
    for (Node n : all) {
      if (!n.has("editable") || !n.has("focused")) continue;
      if (n.bottom <= imeTop) continue;
      hits.add(
          new Hit(
              "e2e.ime-covers-field",
              subject(n),
              "the keyboard covers the focused field " + name(n),
              "high",
              evidence(n)));
    }
  }

  private static void stretched(List<Node> all, Screen s, List<Hit> hits) {
    if (s.dp(s.width) < EXPANDED_DP) return;
    for (Node n : all) {
      if (!visible(n, s)) continue;
      float w = s.dp(n.width());
      boolean button = n.has("clickable") && n.cls != null && n.cls.endsWith("Button");
      boolean paragraph = n.text != null && n.text.length() >= 60 && !n.has("clickable");
      if (button && w > STRETCHED_BUTTON_DP) {
        hits.add(
            new Hit(
                "adaptive.stretched",
                subject(n),
                "button "
                    + name(n)
                    + " is "
                    + dp(w)
                    + " wide on a "
                    + dp(s.dp(s.width))
                    + " window",
                "medium",
                evidence(n)));
      } else if (paragraph && w > STRETCHED_TEXT_DP) {
        hits.add(
            new Hit(
                "adaptive.stretched",
                subject(n),
                "text "
                    + name(n)
                    + " runs "
                    + dp(w)
                    + " wide on a "
                    + dp(s.dp(s.width))
                    + " window",
                "medium",
                evidence(n)));
      }
    }
  }

  /**
   * Large text, which needs only 3:1: 18 pt (24 dp as drawn) or 14 pt bold (18.7 dp). Only from a
   * known text size: a node's height includes its padding (a 48 dp button's 14 sp label is not
   * large), so text of an unknown size (Compose's) is held to 4.5:1.
   */
  static boolean large(Node n, Screen s) {
    if (n.textSizePx <= 0) return false;
    float dp = n.textSizePx / s.density;
    return dp >= 24f - 0.5f || (n.bold && dp >= 18.66f - 0.5f);
  }

  private static void contrast(List<Node> all, Screen s, Pixels pixels, List<Hit> hits) {
    for (Node n : all) {
      if (n.text == null || n.has("disabled") || !withinScreen(n, s)) continue;
      if (n.width() < 4 || n.height() < 4) continue;
      int[] under = pixels.under(textRegion(n));
      if (under == null || under.length == 0) continue;
      double ratio = textContrast(under);
      // No text pixels to judge: drawn elsewhere in a wide node, covered, or not drawn yet.
      if (ratio < 0) continue;
      double needed = large(n, s) ? 3.0 : 4.5;
      if (ratio >= needed) continue;
      JSONObject evidence = evidence(n);
      try {
        evidence.put("ratio", Math.round(ratio * 100) / 100.0).put("needed", needed);
      } catch (org.json.JSONException e) {
        throw new IllegalStateException(e);
      }
      hits.add(
          new Hit(
              "a11y.contrast",
              subject(n),
              String.format(
                  java.util.Locale.ROOT,
                  "%s has a contrast of %.2f:1, under %.1f:1",
                  name(n),
                  ratio,
                  needed),
              "medium",
              evidence));
    }
  }

  /**
   * The contrast of text drawn on [argb]. The commonest colour is the background; the text is what
   * contrasts with it most, read robustly: the 95th percentile of the other pixels' contrast with
   * it. Glyph cores reach the text's colour while their anti-aliased edges blend toward the
   * background, so the strongest pixels are the text's, and the percentile drops a few stray ones.
   * A short word in a full-width text node, or a button's label among its fill and insets, is a
   * sliver of the node's area and is still read. -1 when too little but the background shows to
   * judge.
   */
  static double textContrast(int[] argb) {
    Map<Integer, int[]> bins = new HashMap<>();
    for (int c : argb) {
      // 5 bits a channel: dithering and compression noise share a bin with their colour.
      int key = binKey(c);
      int[] bin = bins.get(key);
      if (bin == null) bins.put(key, bin = new int[4]);
      bin[0]++;
      bin[1] += (c >> 16) & 0xff;
      bin[2] += (c >> 8) & 0xff;
      bin[3] += c & 0xff;
    }
    int[] background = null;
    int backgroundKey = 0;
    for (Map.Entry<Integer, int[]> e : bins.entrySet()) {
      if (background == null || e.getValue()[0] > background[0]) {
        background = e.getValue();
        backgroundKey = e.getKey();
      }
    }
    if (background == null) return -1;
    int text = argb.length - background[0];
    if (text < Math.max(4, argb.length / 1000)) return -1;
    double bg = luminance(background);
    double[] contrasts = new double[text];
    int i = 0;
    for (int c : argb) {
      if (binKey(c) == backgroundKey) continue;
      contrasts[i++] =
          ratio(
              0.2126 * linear((c >> 16) & 0xff)
                  + 0.7152 * linear((c >> 8) & 0xff)
                  + 0.0722 * linear(c & 0xff),
              bg);
    }
    java.util.Arrays.sort(contrasts);
    return contrasts[(int) Math.floor(0.95 * (contrasts.length - 1))];
  }

  private static int binKey(int c) {
    return ((c >> 19) & 0x1f) << 10 | ((c >> 11) & 0x1f) << 5 | ((c >> 3) & 0x1f);
  }

  static double ratio(double a, double b) {
    return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
  }

  private static double luminance(int[] bin) {
    return 0.2126 * linear(bin[1] / (double) bin[0])
        + 0.7152 * linear(bin[2] / (double) bin[0])
        + 0.0722 * linear(bin[3] / (double) bin[0]);
  }

  private static double linear(double channel) {
    double c = channel / 255.0;
    return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
  }
}

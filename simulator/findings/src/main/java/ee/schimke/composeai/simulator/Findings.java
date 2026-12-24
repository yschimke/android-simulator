package ee.schimke.composeai.simulator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Runtime findings: problems the simulator notices in the running app, each naming the rule it
 * broke and, where one exists, the Android skill ({@code android skills add <id>}) whose section
 * fixes it. See docs/design/SIMULATOR_SKILL_FINDINGS.md.
 *
 * <p>Opt-in. With no selection every rule is off and nothing is checked: {@code --findings <sel>}
 * ({@value #PROPERTY}) turns rules on and {@code --findings-ignore <sel>} ({@value
 * #IGNORE_PROPERTY}) turns them off again; the {@code findings} command changes both while the app
 * runs. A selector is {@code all}, a group ({@code a11y}, {@code wear}, or {@code a11y.*}), or a
 * rule id ({@code a11y.touch-target}); comma-separated.
 *
 * <p>Each finding is reported once per rule and subject (the node's label, the stack's app frame)
 * as a {@code finding} event, and kept for the {@code findings} command.
 */
public final class Findings {

  static final String PROPERTY = "composeai.simulator.findings";
  static final String IGNORE_PROPERTY = "composeai.simulator.findingsIgnore";

  /** Kept findings; older ones are dropped past this, their ids still counted. */
  private static final int MAX_KEPT = 500;

  enum Severity {
    INFO,
    WARN,
    ERROR;

    String json() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  /** One rule: what it checks, how bad breaking it is, and what fixes it. */
  public static final class Rule {
    public final String id;
    final Severity severity;
    final String rule;

    /** An Android skill id ({@code android skills list}), or null when none covers it. */
    final String skill;

    /** The skill's section that fixes it, or null. */
    final String section;

    /** Guidance for a rule no skill covers, or null. */
    final String doc;

    /** Runs on hierarchy snapshots (as opposed to the app's events or its main thread). */
    final boolean snapshot;

    Rule(
        String id,
        Severity severity,
        boolean snapshot,
        String rule,
        String skill,
        String section,
        String doc) {
      this.id = id;
      this.severity = severity;
      this.snapshot = snapshot;
      this.rule = rule;
      this.skill = skill;
      this.section = section;
      this.doc = doc;
    }

    String group() {
      int dot = id.indexOf('.');
      return dot < 0 ? id : id.substring(0, dot);
    }

    JSONObject toJson() {
      FindingJson json =
          new FindingJson()
              .put("id", id)
              .put("severity", severity.json())
              .put("rule", rule)
              .put("kind", snapshot ? "snapshot" : "passive");
      if (skill != null) {
        json.put(
            "skill",
            new FindingJson()
                .put("id", skill)
                .put("section", section)
                .put("install", "android skills add " + skill)
                .object());
      }
      if (doc != null) json.put("doc", doc);
      return json.object();
    }
  }

  private static final String A11Y_DOC =
      "https://developer.android.com/guide/topics/ui/accessibility/apps";

  /** Every rule, in the order `findings rules` lists them. */
  public static final List<Rule> RULES =
      List.of(
          new Rule(
              "crash.uncaught",
              Severity.ERROR,
              false,
              "The app does not throw an uncaught exception.",
              null,
              null,
              "https://developer.android.com/topic/performance/vitals/crash"),
          new Rule(
              "app.error",
              Severity.WARN,
              false,
              "An activity, service or broadcast the app starts can run (an `error` event).",
              null,
              null,
              "https://developer.android.com/guide/components/intents-filters"),
          new Rule(
              "app.fgs-not-started",
              Severity.ERROR,
              false,
              "A service started with startForegroundService() calls startForeground() in time.",
              "glance-appwidget-updates-and-memory",
              "ForegroundServiceStartNotAllowedException and WorkManager",
              "https://developer.android.com/develop/background-work/services/fgs"),
          new Rule(
              "state.unparcelable",
              Severity.ERROR,
              false,
              "The saved instance state parcels, so the app survives process death.",
              "adaptive",
              "Step 6. Preserve UI state across configuration changes",
              null),
          new Rule(
              "perm.ignored",
              Severity.WARN,
              false,
              "Every runtime permission request is one the platform would show (not ignored).",
              "android-permissions-security",
              "Runtime permission flows",
              null),
          new Rule(
              "anr.main-stall",
              Severity.WARN,
              false,
              "App code does not hold the main thread for 2 s or more (an ANR waits 5 s).",
              "anr-audit-and-fix",
              "Path B: Trace-driven diagnosis and remediation",
              null),
          new Rule(
              "anr.main-thread-blocking",
              Severity.WARN,
              false,
              "App code does not do disk or network I/O, sleep, or wait on a lock on the main"
                  + " thread.",
              "anr-audit-and-fix",
              "Path A: Static codebase ANR risk audit",
              null),
          new Rule(
              "compose.recomposition-loop",
              Severity.INFO,
              false,
              "Compose does not keep recomposing while nothing on screen changes (a backwards"
                  + " write or state written during composition).",
              "jetpack-compose-performance",
              "1. State, snapshots, and stability (backwards writes)",
              null),
          new Rule(
              "back.predictive-disabled",
              Severity.INFO,
              false,
              "Activities opt in to predictive back (android:enableOnBackInvokedCallback).",
              "navigation-event",
              "Activity setup",
              null),
          new Rule(
              "a11y.touch-target",
              Severity.WARN,
              true,
              "Clickable elements are at least 48 x 48 dp.",
              null,
              null,
              A11Y_DOC),
          new Rule(
              "a11y.missing-label",
              Severity.WARN,
              true,
              "Clickable elements have text or a content description.",
              null,
              null,
              A11Y_DOC),
          new Rule(
              "a11y.contrast",
              Severity.WARN,
              true,
              "Text contrasts with its background by at least 4.5:1 (3:1 for large text).",
              null,
              null,
              "https://developer.android.com/guide/topics/ui/accessibility/apps#contrast"),
          new Rule(
              "a11y.unreachable",
              Severity.WARN,
              false,
              "Interactive controls are reachable by screen-reader, keyboard or switch traversal.",
              null,
              null,
              A11Y_DOC),
          new Rule(
              "a11y.focus-trap",
              Severity.WARN,
              false,
              "Keyboard and D-pad focus does not get trapped on a control.",
              null,
              null,
              A11Y_DOC),
          new Rule(
              "a11y.invisible-focus",
              Severity.WARN,
              false,
              "The keyboard-focused control is visible on screen.",
              null,
              null,
              A11Y_DOC),
          new Rule(
              "text.overlap",
              Severity.WARN,
              true,
              "Text elements do not overlap each other (often from a large font scale).",
              null,
              null,
              "https://developer.android.com/develop/ui/compose/text/fonts#font-scaling"),
          new Rule(
              "text.overflow",
              Severity.WARN,
              true,
              "Text fits inside its container without truncation, clipping or visual overflow.",
              null,
              null,
              "https://developer.android.com/guide/topics/resources/localization"),
          new Rule(
              "wear.round-clip",
              Severity.WARN,
              true,
              "On a round screen, text and controls stay inside the circle.",
              "wear-compose-m3",
              "Capability 3: 1. AppScaffold and ScreenScaffold; 3. TransformingLazyColumn"
                  + " (contentPadding, minimumVerticalContentPadding)",
              null),
          new Rule(
              "e2e.under-system-bar",
              Severity.WARN,
              true,
              "Text and controls do not draw under the status bar or navigation bar.",
              "edge-to-edge",
              "Step 3: apply insets; Checklist",
              null),
          new Rule(
              "e2e.under-cutout",
              Severity.WARN,
              true,
              "Text and controls do not draw under the display cutout.",
              "edge-to-edge",
              "Display cutouts (WindowInsets.displayCutout / safeDrawing)",
              null),
          new Rule(
              "e2e.ime-covers-field",
              Severity.ERROR,
              true,
              "The keyboard does not cover the focused text field.",
              "edge-to-edge",
              "IME",
              null),
          new Rule(
              "adaptive.stretched",
              Severity.INFO,
              true,
              "On an expanded window (840 dp or wider), text and buttons are not stretched to"
                  + " the full width.",
              "adaptive",
              "Step 2. Make the navigation bar adaptive; Step 4. Make vertical lists adaptive",
              null));

  private static final Map<String, Rule> BY_ID = new LinkedHashMap<>();

  static {
    for (Rule rule : RULES) BY_ID.put(rule.id, rule);
  }

  static Rule rule(String id) {
    Rule rule = BY_ID.get(id);
    if (rule == null) throw new IllegalArgumentException("no finding rule " + id);
    return rule;
  }

  /** The rule ids [selectors] name: {@code all}, a group, a group with {@code .*}, or an id. */
  public static Set<String> select(String selectors) {
    Set<String> ids = new LinkedHashSet<>();
    if (selectors == null) return ids;
    for (String raw : selectors.split(",")) {
      String s = raw.trim();
      if (s.isEmpty()) continue;
      if (s.equals("all") || s.equals("*")) {
        ids.addAll(BY_ID.keySet());
        continue;
      }
      String group = s.endsWith(".*") ? s.substring(0, s.length() - 2) : s;
      boolean matched = false;
      for (Rule rule : RULES) {
        if (rule.id.equals(s) || rule.group().equals(group)) {
          ids.add(rule.id);
          matched = true;
        }
      }
      if (!matched) {
        Set<String> groups = new TreeSet<>();
        for (Rule rule : RULES) groups.add(rule.group());
        throw new IllegalArgumentException(
            "no finding rule or group "
                + s
                + "; the groups are "
                + String.join(", ", groups)
                + " and the rules "
                + String.join(", ", BY_ID.keySet()));
      }
    }
    return ids;
  }

  private static volatile Findings current;

  /** The session's findings, or null before one starts. */
  static Findings current() {
    return current;
  }

  /** Reports [id] through the session's findings; a no-op without one or with [id] off. */
  static void report(
      String id, String subject, String summary, String confidence, JSONObject evidence) {
    Findings findings = current;
    if (findings != null) findings.add(id, subject, summary, confidence, evidence);
  }

  private final Consumer<JSONObject> events;
  private final Set<String> enabled = new LinkedHashSet<>();
  private final Set<String> ignored = new LinkedHashSet<>();
  private final Set<String> seen = new HashSet<>();
  private final List<JSONObject> kept = new ArrayList<>();
  private final Map<String, Integer> counts = new LinkedHashMap<>();
  private Supplier<String> context = () -> null;
  private int sequence;

  public Findings(Consumer<JSONObject> events, String enable, String ignore) {
    this.events = events;
    enabled.addAll(select(enable));
    ignored.addAll(select(ignore));
  }

  /** The {@link #PROPERTY} and {@link #IGNORE_PROPERTY} selections, installed as current. */
  static Findings install(BiConsumer<String, JSONObject> events) {
    Findings findings;
    try {
      findings =
          new Findings(
              line -> events.accept("finding", line),
              System.getProperty(PROPERTY),
              System.getProperty(IGNORE_PROPERTY));
    } catch (IllegalArgumentException e) {
      // A misspelt --findings selects nothing rather than ending the session; say so loudly.
      System.err.println("simulator: --findings: " + e.getMessage());
      events.accept(
          "error",
          new FindingJson().put("kind", "findings").put("message", e.getMessage()).object());
      findings = new Findings(line -> events.accept("finding", line), null, null);
    }
    current = findings;
    return findings;
  }

  /** What each finding says it happened in: the top activity, say. */
  public void context(Supplier<String> context) {
    this.context = context;
  }

  public synchronized boolean on(String id) {
    return enabled.contains(id) && !ignored.contains(id);
  }

  /** Whether any rule is on. */
  synchronized boolean any() {
    for (String id : enabled) if (!ignored.contains(id)) return true;
    return false;
  }

  /** Whether any hierarchy-snapshot rule is on. */
  public synchronized boolean anySnapshot() {
    for (Rule rule : RULES) if (rule.snapshot && on(rule.id)) return true;
    return false;
  }

  /**
   * Records a finding of rule [id] about [subject], once per rule and subject, and reports it.
   * Returns whether it was new. [confidence] is {@code high}, {@code medium} or {@code low}.
   */
  public boolean add(String id, String subject, String summary, String confidence, JSONObject evidence) {
    Rule rule = rule(id);
    JSONObject finding;
    synchronized (this) {
      if (!on(id)) return false;
      if (!seen.add(id + "\u0000" + subject)) return false;
      counts.merge(id, 1, Integer::sum);
      FindingJson json =
          new FindingJson()
              .put("seq", ++sequence)
              .put("id", id)
              .put("severity", rule.severity.json())
              .put("confidence", confidence)
              .put("summary", summary)
              .put("subject", subject)
              .put("rule", rule.rule);
      if (rule.skill != null) {
        json.put(
            "skill",
            new FindingJson()
                .put("id", rule.skill)
                .put("section", rule.section)
                .put("install", "android skills add " + rule.skill)
                .object());
      }
      if (rule.doc != null) json.put("doc", rule.doc);
      if (evidence != null) json.put("evidence", evidence);
      String where = null;
      try {
        where = context.get();
      } catch (RuntimeException e) {
        // A context that cannot be read leaves the finding without one.
      }
      if (where != null) json.put("activity", where);
      finding = json.object();
      kept.add(finding);
      if (kept.size() > MAX_KEPT) kept.remove(0);
    }
    events.accept(finding);
    return true;
  }

  /**
   * The {@code findings} command. {@code enable} / {@code ignore} (selectors, as a string or an
   * array) turn rules on and off, {@code reset} first turns every rule off and forgets what was
   * ignored, {@code clear} forgets what was found (so it is reported again), {@code rules} lists
   * every rule. Returns the rules on, the findings after {@code since} (a {@code seq}; all
   * without), {@code next} to pass as the next {@code since}, and a count per rule.
   */
  public synchronized JSONObject command(JSONObject c) throws JSONException {
    if (c.optBoolean("reset", false)) {
      enabled.clear();
      ignored.clear();
    }
    Set<String> enable = select(selectors(c.opt("enable")));
    Set<String> ignore = select(selectors(c.opt("ignore")));
    enabled.addAll(enable);
    ignored.removeAll(enable);
    ignored.addAll(ignore);
    if (c.optBoolean("clear", false)) {
      seen.clear();
      kept.clear();
      counts.clear();
    }
    long since = c.optLong("since", 0);
    JSONArray found = new JSONArray();
    for (JSONObject finding : kept) if (finding.optLong("seq") > since) found.put(finding);
    JSONArray on = new JSONArray();
    for (Rule rule : RULES) if (on(rule.id)) on.put(rule.id);
    FindingJson result =
        new FindingJson()
            .put("enabled", on)
            .put("ignored", new JSONArray(new ArrayList<>(ignored)))
            .put("findings", found)
            .put("next", sequence)
            .put("counts", new JSONObject(new LinkedHashMap<String, Object>(counts)));
    if (c.optBoolean("rules", false)) {
      JSONArray rules = new JSONArray();
      for (Rule rule : RULES) rules.put(rule.toJson().put("enabled", on(rule.id)));
      result.put("rules", rules);
    }
    return result.object();
  }

  /** The selectors in a command's {@code enable} / {@code ignore}: a string, or an array. */
  private static String selectors(Object value) throws JSONException {
    if (value == null || value == JSONObject.NULL) return null;
    if (value instanceof JSONArray) {
      JSONArray array = (JSONArray) value;
      List<String> parts = new ArrayList<>();
      for (int i = 0; i < array.length(); i++) parts.add(array.getString(i));
      return String.join(",", parts);
    }
    return value.toString();
  }

  /** The rules ids that are on, for tests and `info`. */
  public synchronized List<String> enabledIds() {
    List<String> ids = new ArrayList<>();
    for (Rule rule : RULES) if (on(rule.id)) ids.add(rule.id);
    return Collections.unmodifiableList(ids);
  }
}

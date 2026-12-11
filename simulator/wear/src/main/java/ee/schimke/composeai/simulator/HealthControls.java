package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The built-in {@code whs} control panel: the watch's heart rate and daily totals, as the {@code
 * health} command sets them. Changing a value goes the same way as that command: data providers,
 * {@code SensorManager} heart-rate and step-counter listeners, and Health Services' passive,
 * measure and exercise clients all see it. Active while the app holds a Health Services
 * registration ({@link WearHealthServices#inUse()}).
 */
final class HealthControls implements ControlPanel {

  private static final ControlPanelSpec PANEL = BuiltInControlPanels.HEALTH_SERVICES;

  @Override
  public String id() {
    return PANEL.id;
  }

  @Override
  public String title() {
    return PANEL.title;
  }

  @Override
  public int order() {
    return PANEL.order;
  }

  @Override
  public boolean isFeatured() {
    return PANEL.featured;
  }

  @Override
  public List<ControlSpec> controls() {
    return PANEL.controls;
  }

  /** The panel's own document, captured at build time (`HealthServicesPanel`). */
  @Override
  public byte[] document() {
    return ControlPanel.bundledDocument(HealthControls.class, PANEL.id);
  }

  @Override
  public JSONObject values() {
    WatchState state = WatchState.current();
    JSONObject out = new JSONObject();
    if (state == null) return out;
    try {
      out.put("heartRate", Math.round(state.heartRate()))
          .put("steps", state.steps())
          .put("distanceMeters", (double) state.distanceMeters())
          .put("calories", (double) state.calories())
          .put("floors", (double) state.floors());
      WearHealthServices whs = WearHealthServices.current();
      if (whs != null) exerciseStatus(whs.describe().optJSONObject("exercise"), out);
      return out;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The exercise status lines, from Health Services' own report of the exercise ({@code whs}
   * {@code status}'s {@code exercise}): what the app's ExerciseClient is told.
   */
  static void exerciseStatus(JSONObject exercise, JSONObject out) throws JSONException {
    String state = exercise == null ? "" : exercise.optString("state", "");
    if (exercise == null || state.isEmpty() || state.equals("UNKNOWN")) {
      out.put("exercise", "No exercise")
          .put("laps", "—")
          .put("activeTime", "—")
          .put("exerciseTotals", "—");
      return;
    }
    out.put("exercise", words(state) + " · " + words(exercise.optString("exerciseType", "")))
        .put("laps", String.valueOf(exercise.optInt("lapCount")))
        .put("activeTime", duration(exercise.optLong("activeDurationMs")))
        .put(
            "exerciseTotals",
            String.format(
                java.util.Locale.ROOT,
                "%.2f km · %d steps · %d kcal",
                exercise.optDouble("distanceMeters", 0) / 1000.0,
                exercise.optLong("steps"),
                Math.round(exercise.optDouble("calories", 0))));
  }

  /** {@code USER_PAUSED} as {@code User paused}. */
  private static String words(String name) {
    String lower = name.replace('_', ' ').toLowerCase(java.util.Locale.ROOT);
    return lower.isEmpty() ? lower : Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
  }

  /** {@code 754000} ms as {@code 12:34}, or {@code 1:02:03} past an hour. */
  private static String duration(long millis) {
    long seconds = millis / 1000;
    long h = seconds / 3600, m = (seconds / 60) % 60, sec = seconds % 60;
    return h > 0
        ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, sec)
        : String.format(java.util.Locale.ROOT, "%d:%02d", m, sec);
  }

  @Override
  public boolean isActive() {
    WearHealthServices whs = WearHealthServices.current();
    return whs != null && whs.inUse();
  }

  @Override
  public void setValues(JSONObject values) throws Exception {
    WatchState state = WatchState.current();
    SystemData data = state == null ? null : state.systemData();
    if (data == null) throw new IllegalStateException("this device has no health data");
    WearHealthServices whs = WearHealthServices.current();
    JSONObject health = new JSONObject();
    java.util.Iterator<String> keys = values.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      String op = EXERCISE_OPS.get(key);
      if (op != null) {
        // The exercise's buttons, as `whs` drives them: what the watch's exercise app would do.
        if (whs != null) whs.command(new JSONObject().put("op", op));
      } else {
        health.put(key, values.get(key));
      }
    }
    // The other control keys are the `health` command's own.
    if (health.length() > 0) data.command(health);
  }

  /** The exercise buttons' `whs` ops. */
  private static final java.util.Map<String, String> EXERCISE_OPS =
      java.util.Map.of("pause", "autoPause", "resume", "autoResume", "lap", "lap", "end", "endExercise");
}

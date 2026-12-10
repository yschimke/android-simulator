package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;
import java.awt.Dimension;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.util.Locale;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowDisplay;
import org.robolectric.simulator.SimulatorPanelRegistry;

/**
 * The emulator-style display controls: resizing the display, device presets, rotation, fold
 * posture, font scale and raw qualifiers. Each is a configuration change as a device makes one —
 * the display and resources change, then the top activity either gets {@code
 * onConfigurationChanged} (when its manifest {@code configChanges} covers the change) or is
 * recreated — and the fold the app's {@code WindowInfoTracker} sees ({@link Foldables}) and the
 * Swing window follow.
 *
 * <p>Runs on the main thread, inside the sandbox.
 */
final class DeviceDisplay {

  private final Application app;
  private final Navigator navigator;
  private final Foldables folds = Foldables.INSTANCE;
  /** Surface.ROTATION_*: quarter turns from the natural orientation. */
  private int rotation;
  private String preset = launchPreset();

  /** The launch's density, which a preset without its own returns to (after {@code desktop}). */
  private final String launchDensity;

  /**
   * A foldable's hinge, in degrees: 0 shut, 180 open flat; NaN on a device with no hinge (any but
   * the {@code foldable} presets).
   */
  private float hingeAngle = Float.NaN;

  /** The hinge turning now ({@link #fold}), or null. */
  private HingeTurn turning;

  /** The display of the running session, which an activity's orientation request turns. */
  private static volatile DeviceDisplay current;

  /**
   * The rotation the display had before it turned for an activity locked to the other orientation,
   * to return to when an unlocked one is on top again; null when the display is as the user left
   * it.
   */
  private Integer rotatedFrom;

  /**
   * Whether the display is the app's half of a split screen ({@link #splitTo}): an orientation lock
   * does not turn it, as a device ignores one in multi-window mode.
   */
  private boolean split;

  DeviceDisplay(Application app, Navigator navigator) {
    this.app = app;
    this.navigator = navigator;
    this.launchDensity =
        DisplayGeometry.densityQualifier(app.getResources().getDisplayMetrics().densityDpi);
    if (DisplayGeometry.foldable(preset)) {
      hingeAngle = DisplayGeometry.FOLDABLE_SHUT.equals(preset) ? 0f : 180f;
    }
    current = this;
    // A cutout chosen at launch (--cutout): Display.getCutout() reports it from the start, as the
    // insets already do.
    if (DisplayCutouts.active()) {
      Display display =
          app.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
      if (display != null) displayCutout(Shadow.extract(display));
    }
    RequestedOrientation.followResumes(app);
    // The home screen reports to an Application of its own: back on it, the display turns back.
    RequestedOrientation.followResumes(navigator.systemApplication());
  }

  /**
   * [activity] resumed, or asked for an orientation ({@code setRequestedOrientation}): once the
   * main thread is idle, the display turns to match if it is on top, as a device's window manager
   * turns it for the top activity's fixed orientation. Posted: a turn that recreates the activity
   * must not run inside its own lifecycle call.
   */
  static void requestedOrientationChanged(Activity activity) {
    DeviceDisplay display = current;
    if (display == null || activity == null) return;
    new android.os.Handler(android.os.Looper.getMainLooper())
        .post(() -> display.followRequestedOrientation(activity));
  }

  private void followRequestedOrientation(Activity activity) {
    Navigator.Entry top = navigator.top();
    if (top == null || top.activity() != activity || activity.isFinishing()) return;
    if (split || activity.isInMultiWindowMode()) return;
    Configuration config = app.getResources().getConfiguration();
    boolean landscape = config.screenWidthDp > config.screenHeightDp;
    String turn =
        OrientationTurn.turnFor(
            activity.getRequestedOrientation(), landscape, FormFactor.current(), preset, rotatedFrom);
    if (turn == null) return;
    if (turn.equals(OrientationTurn.RETURN)) {
      int back = rotatedFrom;
      rotatedFrom = null;
      rotate(back * 90);
      return;
    }
    if (rotatedFrom == null) rotatedFrom = rotation;
    rotate(turn);
  }


  /** The launch's preset by its own name ({@code --device}), or null for none. */
  private static String launchPreset() {
    String device = System.getProperty(DisplayGeometry.DEVICE_PROPERTY);
    return device == null || device.isBlank() ? null : DisplayGeometry.preset(device).name;
  }

  /** The control-channel commands this class owns, or null when [name] is not one of them. */
  JSONObject command(String name, JSONObject c) throws JSONException {
    // The user changed the display: an unlocked activity keeps what they chose.
    if (turnsDisplay(name, c)) userChanged();
    switch (name) {
      case "resize":
        {
          int width = c.getInt("widthDp");
          int height = c.getInt("heightDp");
          noHinge();
          // A window dragged to a new size has no fold, unless the command gives it one.
          if (c.has("posture")) {
            setPosture(c);
          } else {
            folds.set(Foldables.NONE, null, 0f);
          }
          resize(width, height, density(c));
          return describe();
        }
      case "device":
        return device(c.getString("value"), density(c));
      case "rotate":
        return rotate(c.opt("value"));
      case "posture":
        setPosture(c);
        return describe();
      case "fold":
        return fold(c);
      case "deviceState":
        return deviceState(c);
      case "uimode":
        return uimode(c);
      case "fontScale":
        {
          RuntimeEnvironment.setFontScale((float) c.getDouble("value"));
          configurationChanged();
          return describe();
        }
      case "display":
        // The cutout first: a size or density with it (`wm size` / `wm density`, Device's, which
        // then answers) sizes the new cutout for the new display. Bare, this describes it.
        if (c.has("cutout")) cutout(DisplayCutouts.Shape.of(c.getString("cutout")));
        if (c.has("size") || c.has("density")) return null;
        return describe();
      default:
        return null;
    }
  }

  /**
   * Whether [name] with [c] changes the display's size or rotation, rather than reading it ({@code
   * deviceState get}) or changing something else (font scale, night mode, the fold's posture).
   */
  private static boolean turnsDisplay(String name, JSONObject c) {
    switch (name) {
      case "resize":
      case "device":
      case "rotate":
      case "fold":
        return true;
      case "deviceState":
        String op = c.optString("op", "get");
        return !op.equals("get") && !op.equals("list");
      default:
        return false;
    }
  }

  /**
   * The user set the display (a command, {@code wm size}, {@code settings put system
   * user_rotation}): an unlocked activity keeps what they chose rather than the rotation before an
   * automatic turn.
   */
  void userChanged() {
    rotatedFrom = null;
  }

  static boolean changesUi(String name) {
    switch (name) {
      case "resize":
      case "device":
      case "rotate":
      case "posture":
      case "fold":
      case "deviceState":
      case "fontScale":
      case "uimode":
        return true;
      default:
        return false;
    }
  }

  /** {@code cmd uimode night}'s mode as last set: {@code yes}, {@code no} or {@code auto}. */
  private String nightMode;

  /**
   * {@code cmd uimode night [yes|no|auto]}: sets night mode as a configuration change ({@code auto}
   * is day here: no clock or location decides), and answers as the device does, {@code Night mode:
   * yes}, which is what Android Studio's Device Settings reads its Dark Theme switch from.
   */
  private JSONObject uimode(JSONObject c) throws JSONException {
    if (c.has("night")) {
      String mode = c.getString("night");
      if (!mode.equals("yes") && !mode.equals("no") && !mode.equals("auto")) {
        throw new IllegalArgumentException("night mode is yes, no or auto, not " + mode);
      }
      nightMode = mode;
      boolean night = mode.equals("yes");
      if (night != night(app.getResources().getConfiguration())) {
        qualifiers(night ? "+night" : "+notnight");
      }
    }
    String mode =
        nightMode != null ? nightMode : night(app.getResources().getConfiguration()) ? "yes" : "no";
    return new Protocol.Json()
        .put("night", mode)
        .put("output", "Night mode: " + mode)
        .object();
  }

  /** The display's rotation in quarter turns, as {@code Surface.ROTATION_*}. */
  int rotation() {
    return rotation;
  }

  /**
   * Applies resource qualifiers (Robolectric syntax; a leading {@code +} merges) as a change. One
   * that changes the display's size is a new display, as {@code wm size} is: upright, with no
   * preset and no fold.
   */
  JSONObject qualifiers(String value) {
    Configuration before = app.getResources().getConfiguration();
    int width = before.screenWidthDp;
    int height = before.screenHeightDp;
    String effective = withLocaleDirection(value);
    RuntimeEnvironment.setQualifiers(effective);
    Configuration after = app.getResources().getConfiguration();
    if (after.screenWidthDp != width || after.screenHeightDp != height) {
      noHinge();
      rotation = 0;
      // A new display: the rotation from before an automatic turn no longer applies.
      rotatedFrom = null;
      folds.set(Foldables.NONE, null, 0f);
    } else if (!Float.isNaN(hingeAngle)) {
      // Same screens, maybe a new density: the hinge's state again, so its pixels follow.
      hingeEvent(false);
    }
    configurationChanged();
    return describe();
  }

  /**
   * When a qualifier sets a locale without explicitly choosing {@code ldrtl}/{@code ldltr}, pair
   * RTL locales (including {@code ar-rXB}) with {@code ldrtl} and LTR locales with {@code ldltr}
   * so switching between {@code ar-XB} and {@code en-XA}/{@code de-DE} updates layout direction.
   */
  static String withLocaleDirection(String value) {
    if (value == null || value.contains("ldrtl") || value.contains("ldltr")) return value;
    String stripped = value.startsWith("+") ? value.substring(1) : value;
    String[] parts = stripped.split("-");
    if (parts.length == 0) return value;
    String first = parts[0].toLowerCase(Locale.ROOT);
    if (first.length() != 2 && first.length() != 3) return value;
    for (int i = 0; i < first.length(); i++) {
      if (first.charAt(i) < 'a' || first.charAt(i) > 'z') return value;
    }
    // Reject known non-locale 2-3 letter qualifiers (e.g. car, v34, mcc, mnc, any).
    if (first.equals("car") || first.equals("any") || first.equals("vr")) return value;
    boolean rtl =
        first.equals("ar")
            || first.equals("fa")
            || first.equals("he")
            || first.equals("iw")
            || first.equals("ur")
            || first.equals("yi")
            || first.equals("ji")
            || first.equals("ps")
            || first.equals("sd")
            || first.equals("ug");
    return value + (rtl ? "-ldrtl" : "-ldltr");
  }

  private JSONObject device(String name, String density) {
    DisplayGeometry.Preset p = DisplayGeometry.preset(name);
    // Presets are given in their natural orientation; a device starts upright.
    rotation = 0;
    // A new display: the rotation from before an automatic turn no longer applies.
    rotatedFrom = null;
    // The preset's own fold: a zero-width one, whatever hinge or axis was set before.
    // A foldable's fold runs top to bottom upright, whatever an earlier posture turned it to.
    boolean upright = !Foldables.NONE.equals(p.posture) || DisplayGeometry.foldable(p.name);
    folds.set(p.posture, upright ? "vertical" : null, 0f);
    String d = density != null ? density : p.density != null ? p.density : launchDensity;
    stopTurning();
    resize(p.widthDp, p.heightDp, d);
    preset = p.name;
    if (DisplayGeometry.foldable(p.name)) {
      hingeAngle = DisplayGeometry.FOLDABLE_SHUT.equals(p.name) ? 0f : 180f;
      DeviceSensors.setHingeAngle(hingeAngle);
      hingeEvent(false);
    } else {
      hingeGone();
    }
    return describe();
  }

  /**
   * Turns the display to [value]: {@code 0}/{@code 90}/{@code 180}/{@code 270} degrees, {@code
   * portrait} / {@code landscape}, or a quarter turn clockwise when absent. The width and height
   * swap when the turn crosses between portrait and landscape, and the fold turns with them.
   */
  JSONObject rotate(Object value) {
    int target;
    if (value == null || JSONObject.NULL.equals(value)) {
      target = (rotation + 1) % 4;
    } else if (value instanceof Number) {
      target = Math.floorMod(((Number) value).intValue() / 90, 4);
    } else {
      String v = value.toString().toLowerCase(Locale.ROOT);
      Configuration now = app.getResources().getConfiguration();
      boolean landscape = now.screenWidthDp > now.screenHeightDp;
      switch (v) {
        case "portrait":
          target = landscape ? (rotation + 3) % 4 : rotation;
          break;
        case "landscape":
          target = landscape ? rotation : (rotation + 1) % 4;
          break;
        default:
          target = Math.floorMod(Integer.parseInt(v) / 90, 4);
      }
    }
    Configuration config = app.getResources().getConfiguration();
    int width = config.screenWidthDp;
    int height = config.screenHeightDp;
    if ((target - rotation) % 2 != 0) {
      int swap = width;
      width = height;
      height = swap;
      folds.rotated();
    }
    rotation = target;
    resize(width, height, null);
    return describe();
  }

  private void setPosture(JSONObject c) throws JSONException {
    Float hinge = c.has("hingeDp") ? (float) c.getDouble("hingeDp") : null;
    String posture = c.has("posture") ? c.getString("posture") : c.getString("value");
    folds.set(posture, c.has("orientation") ? c.getString("orientation") : null, hinge);
    // An open foldable's hinge follows a posture set by name; a shut one stays on its cover screen.
    if (!Float.isNaN(hingeAngle) && hingeAngle >= DisplayGeometry.SHUT_BELOW) {
      stopTurning();
      String now = folds.posture();
      if (now.equals("flat")) hingeAngle = 180f;
      else if (!now.equals(Foldables.NONE)) hingeAngle = 90f;
      DeviceSensors.setHingeAngle(hingeAngle);
      hingeEvent(false);
    }
  }

  /**
   * {@code cmd device_state print-states|print-state|state <id|reset>} and {@code dumpsys
   * device_state}: Android's foldable device state manager, backed by {@link #fold}.
   */
  private JSONObject deviceState(JSONObject c) throws JSONException {
    String op = c.optString("op", "get");
    switch (op) {
      case "list":
        {
          org.json.JSONArray states = new org.json.JSONArray();
          states.put(new Protocol.Json().put("identifier", 0).put("name", "CLOSED").object());
          states.put(new Protocol.Json().put("identifier", 1).put("name", "HALF_OPENED").object());
          states.put(new Protocol.Json().put("identifier", 2).put("name", "OPENED").object());
          String output =
              "Supported states: [\n"
                  + "  DeviceState{identifier=0, name='CLOSED'},\n"
                  + "  DeviceState{identifier=1, name='HALF_OPENED'},\n"
                  + "  DeviceState{identifier=2, name='OPENED'},\n"
                  + "]";
          return new Protocol.Json().put("states", states).put("output", output).object();
        }
      case "set":
        {
          String raw = String.valueOf(c.get("state")).trim().toLowerCase(Locale.ROOT);
          String target;
          switch (raw) {
            case "0":
            case "closed":
            case "shut":
              target = "close";
              break;
            case "1":
            case "half-opened":
            case "half_opened":
            case "half":
              target = "half";
              break;
            case "2":
            case "opened":
            case "open":
            case "flat":
            case "reset":
              target = "open";
              break;
            default:
              throw new IllegalArgumentException(
                  "device_state must be 0 (CLOSED), 1 (HALF_OPENED), 2 (OPENED) or reset, not "
                      + raw);
          }
          if (Float.isNaN(hingeAngle)) {
            device(DisplayGeometry.FOLDABLE_OPEN, null);
          }
          fold(new JSONObject().put("value", target).put("durationMs", 0));
          return describeDeviceState();
        }
      case "get":
        return describeDeviceState();
      default:
        throw new IllegalArgumentException("deviceState op must be list, get or set, not " + op);
    }
  }

  private JSONObject describeDeviceState() {
    int id;
    float angle;
    if (!Float.isNaN(hingeAngle)) {
      angle = hingeAngle;
      String p = DisplayGeometry.postureAt(hingeAngle);
      id = p.equals("shut") ? 0 : (p.equals("half-opened") ? 1 : 2);
    } else {
      id = folds.deviceStateId();
      angle = folds.hingeAngle();
    }
    String name = id == 0 ? "CLOSED" : (id == 1 ? "HALF_OPENED" : "OPENED");
    return new Protocol.Json()
        .put("identifier", id)
        .put("name", name)
        .put("posture", folds.posture())
        .put("hingeAngle", angle)
        .put("output", "DeviceState{identifier=" + id + ", name='" + name + "'}")
        .object();
  }

  // ---------------------------------------------------------------------------------------------
  // The hinge

  /**
   * {@code fold}: turns a foldable's hinge to {@code angle} (0 shut to 180 flat) or to a named
   * {@code value} ({@code open}, {@code half}, {@code close}), over {@code durationMs} (800 for a
   * named one, else at once), as a hand opens or closes it. On the way the device does what a
   * foldable does: below {@link DisplayGeometry#SHUT_BELOW} degrees the app moves to the cover
   * screen (the {@code foldable-folded} display, with no fold), above it back to the inner one,
   * where the fold is half-opened up to {@link DisplayGeometry#FLAT_FROM} degrees and flat from
   * there. Each such change is a configuration change, as on a device. Replies at once; a {@code
   * fold} event follows each step that changes the posture, and the end.
   */
  private JSONObject fold(JSONObject c) throws JSONException {
    if (Float.isNaN(hingeAngle)) {
      throw new IllegalStateException(
          "only a foldable has a hinge: start with --device foldable, or send device foldable");
    }
    float target;
    long duration;
    if (c.has("angle")) {
      target = (float) Math.max(0, Math.min(180, c.getDouble("angle")));
      duration = c.optLong("durationMs", 0);
    } else {
      target = DisplayGeometry.hingeTarget(c.getString("value"));
      duration = c.optLong("durationMs", DEFAULT_FOLD_MS);
    }
    stopTurning();
    if (duration <= 0 || target == hingeAngle) {
      turnTo(target);
      hingeEvent(false);
    } else {
      turning = new HingeTurn(hingeAngle, target, Math.min(duration, MAX_FOLD_MS));
      hingeEvent(true);
      turning.step();
    }
    return describe();
  }

  /** A hinge turning from one angle to another over a time, a step a frame on the main thread. */
  private final class HingeTurn implements Runnable {
    final float from;
    final float to;
    final long durationMs;
    final long start = android.os.SystemClock.uptimeMillis();
    final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());

    HingeTurn(float from, float to, long durationMs) {
      this.from = from;
      this.to = to;
      this.durationMs = durationMs;
    }

    void step() {
      run();
    }

    @Override
    public void run() {
      if (turning != this) return;
      float t = (android.os.SystemClock.uptimeMillis() - start) / (float) durationMs;
      if (t >= 1f) {
        turning = null;
        turnTo(to);
        hingeEvent(false);
        return;
      }
      turnTo(from + (to - from) * DisplayGeometry.ease(t));
      handler.postDelayed(this, FOLD_STEP_MS);
    }

    void cancel() {
      handler.removeCallbacks(this);
    }
  }

  private void stopTurning() {
    if (turning == null) return;
    turning.cancel();
    turning = null;
  }

  /** A display change that ends the foldable: no preset, no hinge. */
  private void noHinge() {
    stopTurning();
    preset = null;
    hingeGone();
  }

  /** The device has no hinge any more: a {@code fold} event with {@code state} {@code none}. */
  private void hingeGone() {
    if (Float.isNaN(hingeAngle)) return;
    hingeAngle = Float.NaN;
    Protocol protocol = navigator.protocol();
    if (protocol != null) protocol.event("fold", new Protocol.Json().put("state", "none").object());
  }

  /**
   * The hinge at [angle]: where that crosses into another posture, the display changes as a
   * foldable's does (to or from the cover screen, the fold half-opened or flat).
   */
  private void turnTo(float angle) {
    String before = DisplayGeometry.postureAt(hingeAngle);
    hingeAngle = angle;
    DeviceSensors.setHingeAngle(angle);
    String after = DisplayGeometry.postureAt(angle);
    if (before.equals(after)) return;
    boolean landscape = rotation % 2 == 1;
    if (after.equals("shut")) {
      // Onto the cover screen: its own size, in the same orientation, with no fold.
      DisplayGeometry.Preset shut = DisplayGeometry.preset(DisplayGeometry.FOLDABLE_SHUT);
      // No fold on the cover screen; its axis is kept for when the inner screen opens again.
      folds.set(Foldables.NONE, null, null);
      preset = shut.name;
      resize(
          landscape ? shut.heightDp : shut.widthDp,
          landscape ? shut.widthDp : shut.heightDp,
          null);
      if (!before.equals("shut")) event("posture", after);
      return;
    }
    if (before.equals("shut")) {
      // Onto the inner screen first, so the fold is never reported across the cover screen.
      DisplayGeometry.Preset open = DisplayGeometry.preset(DisplayGeometry.FOLDABLE_OPEN);
      preset = open.name;
      resize(
          landscape ? open.heightDp : open.widthDp,
          landscape ? open.widthDp : open.heightDp,
          null);
    }
    // Opened from shut, the fold runs as the device is held: top to bottom upright, across when
    // turned; within the inner screen it keeps the axis it has (a posture may have set it).
    folds.set(after, before.equals("shut") ? (landscape ? "horizontal" : "vertical") : null, null);
    event("posture", after);
  }

  /** A {@code fold} event: the hinge's angle and posture, and where it is turning to. */
  private void hingeEvent(boolean starting) {
    event(starting ? "turning" : "set", null);
  }

  private void event(String state, String posture) {
    if (Float.isNaN(hingeAngle)) return;
    Protocol protocol = navigator.protocol();
    if (protocol == null) return;
    JSONObject body = hinge();
    try {
      body.put("state", state);
      if (posture != null) body.put("changed", posture);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    protocol.event("fold", body);
  }

  /**
   * The hinge as {@code describe} and the {@code fold} event give it: its angle, the posture that
   * gives, which screen the app is on, both screens' sizes in their natural (portrait)
   * orientation, and while it turns, where to and how long the turn takes.
   */
  private JSONObject hinge() {
    DisplayGeometry.Preset open = DisplayGeometry.preset(DisplayGeometry.FOLDABLE_OPEN);
    DisplayGeometry.Preset shut = DisplayGeometry.preset(DisplayGeometry.FOLDABLE_SHUT);
    String posture = DisplayGeometry.postureAt(hingeAngle);
    Protocol.Json json =
        new Protocol.Json()
            .put("angle", Math.round(hingeAngle * 10) / 10.0)
            .put("posture", posture)
            .put("screen", posture.equals("shut") ? "outer" : "inner")
            .put("innerDp", new org.json.JSONArray().put(open.widthDp).put(open.heightDp))
            .put("outerDp", new org.json.JSONArray().put(shut.widthDp).put(shut.heightDp))
            .put("density", app.getResources().getDisplayMetrics().density);
    if (turning != null) {
      json.put("from", turning.from)
          .put("to", turning.to)
          .put("durationMs", turning.durationMs)
          .put("elapsedMs", android.os.SystemClock.uptimeMillis() - turning.start);
    }
    return json.object();
  }

  /**
   * {@code wm size} / {@code wm density}: [widthPx] x [heightPx] at [dpi], as on a device, so a
   * density change keeps the pixel size. An override has no preset and no fold.
   */
  void overrideSize(int widthPx, int heightPx, int dpi) {
    noHinge();
    rotation = 0;
    // A new display: the rotation from before an automatic turn no longer applies.
    rotatedFrom = null;
    folds.set(Foldables.NONE, null, null);
    resize(widthPx * 160 / dpi, heightPx * 160 / dpi, dpi + "dpi");
  }

  /** {@code wm size reset}: back to the launch's display, its preset and fold included. */
  void reset(String launchQualifiers) {
    rotation = 0;
    // A new display: the rotation from before an automatic turn no longer applies.
    rotatedFrom = null;
    String launchPreset = System.getProperty(DisplayGeometry.DEVICE_PROPERTY);
    if (launchPreset != null) {
      device(launchPreset, null);
      return;
    }
    noHinge();
    folds.set(Foldables.NONE, null, null);
    RuntimeEnvironment.setQualifiers(launchQualifiers);
    configurationChanged();
  }

  /** The display's size, preset and fold, which a split screen gives back when it ends. */
  static final class Saved {
    final int widthDp;
    final int heightDp;
    final String preset;
    final Foldables.Saved fold;
    final float hingeAngle;

    Saved(int widthDp, int heightDp, String preset, Foldables.Saved fold, float hingeAngle) {
      this.widthDp = widthDp;
      this.heightDp = heightDp;
      this.preset = preset;
      this.fold = fold;
      this.hingeAngle = hingeAngle;
    }
  }

  /** Whether the display's fold runs top to bottom; null when it has none. */
  Boolean foldVertical() {
    return folds.folded() ? folds.vertical() : null;
  }

  Saved save() {
    Configuration config = app.getResources().getConfiguration();
    stopTurning();
    return new Saved(
        config.screenWidthDp, config.screenHeightDp, preset, folds.save(), hingeAngle);
  }

  /**
   * The app's window is [widthDp] x [heightDp], its part of a split screen. No fold runs through
   * it: a foldable splits along its fold, which is the edge between the two windows.
   */
  void splitTo(int widthDp, int heightDp) {
    split = true;
    noHinge();
    folds.set(Foldables.NONE, null, null);
    resize(widthDp, heightDp, null);
  }

  /** The whole display again, as it was before a split ([saved]). */
  void restore(Saved saved) {
    split = false;
    preset = saved.preset;
    hingeAngle = saved.hingeAngle;
    folds.restore(saved.fold);
    resize(saved.widthDp, saved.heightDp, null);
    hingeEvent(false);
  }

  /**
   * Resizes the display to [widthDp] x [heightDp], keeping the density unless [density] names one
   * ({@code hdpi}, {@code 420dpi}, ...). The smallest width, screen size and aspect buckets and
   * the orientation follow from the size, as they do on a device; Robolectric's {@code +} merge
   * would keep the old ones.
   */
  void resize(int widthDp, int heightDp, String density) {
    if (widthDp <= 0 || heightDp <= 0) {
      throw new IllegalArgumentException("a display is at least 1dp each way");
    }
    StringBuilder q = new StringBuilder("+");
    q.append(DisplayGeometry.sizeQualifiers(widthDp, heightDp));
    if (density != null) q.append('-').append(density);
    RuntimeEnvironment.setQualifiers(q.toString());
    configurationChanged();
  }

  /**
   * Delivers the configuration Robolectric now holds to the top activity, the way the system does
   * after a display change, then reports the new fold bounds and resizes the window.
   */
  void configurationChanged() {
    Display display =
        app.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
    if (display != null) {
      ShadowDisplay shadow = Shadow.extract(display);
      shadow.setRotation(rotation);
      if (DisplayCutouts.everActive()) displayCutout(shadow);
    }
    Navigator.Entry top = navigator.top();
    if (top != null) {
      navigator.defaultDisplayChanged(
          top, app.getResources().getConfiguration(), app.getResources().getDisplayMetrics());
      // An activity that does not handle the change is recreated, and Robolectric's recreate stops
      // short of attaching the new window.
      top = navigator.top();
      Activity activity = top.activity();
      if (activity.getWindow() != null
          && !activity.getWindow().getDecorView().isAttachedToWindow()) {
        top.controller.visible();
      }
    }
    folds.publish();
    followWindow();
  }

  /**
   * Gives the default display [shape]'s cutout, as enabling an emulator cutout overlay does:
   * {@code Display.getCutout()}, every window's insets (laid out again) and the status bar's
   * height follow, and an event says so.
   */
  void cutout(DisplayCutouts.Shape shape) {
    if (shape == DisplayCutouts.current()) return;
    DisplayCutouts.set(shape);
    Display display =
        app.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
    if (display != null) displayCutout(Shadow.extract(display));
    DisplayCutouts.relayout();
    org.robolectric.shadows.ShadowLooper.shadowMainLooper().idle();
    Protocol protocol = navigator.protocol();
    if (protocol != null) {
      protocol.event("cutout", DisplayCutouts.describe());
    }
  }

  /** {@code Display.getCutout()}: the cutout for the display's size and rotation now, or none. */
  private static void displayCutout(ShadowDisplay shadow) {
    try {
      shadow.setDisplayCutout(DisplayCutouts.cutout());
    } catch (RuntimeException | LinkageError e) {
      // An Android before cutouts: the insets still carry it where they can.
    }
  }

  /**
   * Sizes the Swing window to the display, at its zoom, which Robolectric's window never does
   * itself.
   */
  private void followWindow() {
    if (GraphicsEnvironment.isHeadless()) return;
    DisplayMetrics metrics = app.getResources().getDisplayMetrics();
    Dimension size = new Dimension(metrics.widthPixels, metrics.heightPixels);
    SwingUtilities.invokeLater(
        () -> {
          JPanel panel = SimulatorPanelRegistry.getActivePanel();
          if (panel == null) return;
          WindowZoom zoom = WindowZoom.of(panel);
          if (zoom != null) {
            zoom.deviceSize(size.width, size.height);
            return;
          }
          panel.setPreferredSize(size);
          Window window = SwingUtilities.getWindowAncestor(panel);
          if (window != null) window.pack();
        });
  }

  JSONObject describe() {
    Configuration config = app.getResources().getConfiguration();
    DisplayMetrics metrics = app.getResources().getDisplayMetrics();
    return new Protocol.Json()
        .put("preset", preset)
        .put("widthDp", config.screenWidthDp)
        .put("heightDp", config.screenHeightDp)
        .put("smallestWidthDp", config.smallestScreenWidthDp)
        .put("width", metrics.widthPixels)
        .put("height", metrics.heightPixels)
        .put("density", metrics.density)
        .put("orientation", landscape(config) ? "landscape" : "portrait")
        .put("rotation", rotation * 90)
        .put("fontScale", config.fontScale)
        .put("night", night(config))
        .put("locale", config.getLocales().get(0).toLanguageTag())
        .put("fold", folds.describe())
        .put("cutout", DisplayCutouts.describe())
        .put("hinge", Float.isNaN(hingeAngle) ? null : hinge())
        .put("qualifiers", RuntimeEnvironment.getQualifiers())
        .object();
  }

  private static boolean landscape(Configuration config) {
    return config.orientation == Configuration.ORIENTATION_LANDSCAPE;
  }

  private static boolean night(Configuration config) {
    return (config.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
  }

  /** How long a named fold takes when the command gives no {@code durationMs}. */
  private static final long DEFAULT_FOLD_MS = 800;

  private static final long MAX_FOLD_MS = 60_000;

  /** A hinge step's interval: about one a frame. */
  private static final long FOLD_STEP_MS = 16;

  private static String density(JSONObject c) {
    if (!c.has("density")) return null;
    Object d = c.opt("density");
    if (d instanceof Number) return ((Number) d).intValue() + "dpi";
    return d.toString();
  }
}

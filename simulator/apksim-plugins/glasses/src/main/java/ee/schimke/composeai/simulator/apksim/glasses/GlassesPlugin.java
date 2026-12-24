package ee.schimke.composeai.simulator.apksim.glasses;

import android.app.Activity;
import android.view.InputDevice;
import android.view.KeyEvent;
import dev.apksim.plugin.AddedDisplay;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.AppDisplay;
import dev.apksim.plugin.CommandHandler;
import dev.apksim.plugin.DisplaySpec;
import dev.apksim.plugin.PluginContext;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * AI glasses connected to the phone: a virtual device with a display of its own, as Glasses Core
 * makes them, on which an app of Jetpack Projected starts activities; {@link GlassesCore}'s
 * services; and the `glasses` command.
 *
 * <p>With the option {@code screen=device} the device is the glasses' own screen, for an app of
 * Jetpack Compose Glimmer launched on its own: only the services and the touchpad are of use there.
 */
public final class GlassesPlugin implements ApksimPlugin, CommandHandler {
  /**
   * As the AI glasses emulator's Glasses Core creates them. Jetpack Projected knows the device by
   * the prefix ProjectionDevice and the display by its whole name.
   */
  private static final DisplaySpec DISPLAY =
      new DisplaySpec(
          "ProjectionDevice-Glasses Simulator",
          "ProjectionDisplay",
          450,
          394,
          160,
          Set.of("xr_projected", "android.hardware.display.category.XR_PROJECTED"));

  private static final Set<String> QUERIES = Set.of("info", "nodes", "shot");
  private static final String USAGE =
      "error: usage: glasses [info | connect | disconnect | nodes | shot FILE.png | tap | swipe"
          + " forward|backward|up|down | key up|down|left|right|center | back | camera | battery"
          + " LEVEL [charging] | active on|off | visuals on|off | audio on|off]";

  private PluginContext context;
  private GlassesCore core;

  /**
   * The glasses' display beside the phone's; null while they are away, and with {@code
   * screen=device}.
   */
  private AddedDisplay display;

  /** The device's own display when that is the glasses'. */
  private AppDisplay only;

  private Touchpad touchpad;

  @Override
  public String id() {
    return "glasses";
  }

  @Override
  public void onInstall(PluginContext context) {
    this.context = context;
    if ("device".equals(context.options().get("screen"))) only = context.deviceDisplay();
    else {
      try {
        display = context.addDisplay(DISPLAY);
      } catch (UnsupportedOperationException e) {
        System.err.println("[glasses] none connected: " + e.getMessage());
        return;
      }
    }
    core = new GlassesCore(context);
    touchpad = new Touchpad(this::screen);
    context.addCommand("glasses", this);
  }

  @Override
  public void onReset() {
    core = null;
    display = null;
    only = null;
  }

  private AppDisplay screen() {
    return only != null ? only : display;
  }

  @Override
  public boolean changesApp(String[] args) {
    return args.length > 1 && !QUERIES.contains(args[1]);
  }

  @Override
  public String handle(String[] a) throws Exception {
    String what = a.length > 1 ? a[1] : "";
    if (what.equals("connect") || what.equals("disconnect")) {
      if (only != null) return "error: the glasses are this device";
      return what.equals("connect") ? connect() : disconnect();
    }
    if (screen() == null) return "error: no glasses are connected: glasses connect";
    switch (what) {
      case "" -> {
        return "glasses: "
            + (only != null ? "this device" : "display " + display.id())
            + ", "
            + core.summary()
            + (only != null ? "" : ", activities: " + activities());
      }
      case "info" -> {
        return info();
      }
      case "nodes" -> {
        if (only != null) return "error: the glasses are this device: nodes";
        String nodes = display.nodes();
        return nodes.isEmpty() ? "nothing is on the glasses" : nodes;
      }
      case "shot" -> {
        if (a.length != 3) return USAGE;
        if (only != null) return "error: the glasses are this device: shot FILE";
        return display.screenshot(Path.of(a[2])) ? "ok" : "error: nothing is on the glasses";
      }
      case "tap" -> touchpad.tap();
      case "swipe" -> {
        if (!touchpad.swipe(a.length == 3 ? a[2] : "")) return USAGE;
      }
      case "key" -> {
        return key(a.length == 3 ? a[2] : "");
      }
      case "back" -> {
        return screen().back() ? "ok" : "error: nothing is on the glasses";
      }
      case "camera" -> {
        String heard = core.camera();
        return heard == null
            ? "error: the app listens to no input events and set no input receiver"
            : "ok, " + heard;
      }
      case "battery" -> {
        int level = a.length > 2 && a[2].matches("\\d{1,3}") ? Integer.parseInt(a[2]) : -1;
        if (level < 0 || level > 100 || a.length > 4 || a.length == 4 && !a[3].equals("charging"))
          return USAGE;
        core.battery(level, a.length == 4);
      }
      case "active", "visuals", "audio" -> {
        String value = a.length == 3 ? a[2] : "";
        if (!value.equals("on") && !value.equals("off")) return USAGE;
        boolean on = value.equals("on");
        if (what.equals("active")) core.active(on);
        else if (what.equals("visuals")) core.visuals(on);
        else core.audio(on);
      }
      default -> {
        return USAGE;
      }
    }
    return "ok";
  }

  private String connect() {
    if (display != null) return "ok, connected already";
    core.connected(true);
    display = context.addDisplay(DISPLAY);
    return "ok, display " + display.id();
  }

  private String disconnect() {
    if (display == null) return "error: no glasses are connected";
    core.connected(false);
    AddedDisplay gone = display;
    display = null;
    gone.remove();
    return "ok";
  }

  private String activities() {
    List<String> names =
        display.activities().stream().map(a -> a.getClass().getSimpleName()).toList();
    return names.isEmpty() ? "none" : String.join(", ", names);
  }

  private String info() throws Exception {
    JSONObject o = new JSONObject();
    o.put("display", screen().id()).put("device", only != null ? "" : DISPLAY.deviceName());
    o.put("width", DISPLAY.width()).put("height", DISPLAY.height());
    JSONArray activities = new JSONArray();
    if (only == null)
      for (Activity each : display.activities()) activities.put(each.getClass().getName());
    o.put("activities", activities);
    core.describe(o);
    return o.toString();
  }

  /** A press of the glasses' D-pad, {@code projection-dpad-N}. */
  private String key(String which) {
    int code =
        switch (which) {
          case "up" -> KeyEvent.KEYCODE_DPAD_UP;
          case "down" -> KeyEvent.KEYCODE_DPAD_DOWN;
          case "left" -> KeyEvent.KEYCODE_DPAD_LEFT;
          case "right" -> KeyEvent.KEYCODE_DPAD_RIGHT;
          case "center" -> KeyEvent.KEYCODE_DPAD_CENTER;
          default -> 0;
        };
    if (code == 0) return USAGE;
    AppDisplay to = screen();
    InputDevice pad =
        to.inputDevice(
            "projection-dpad-" + to.id(),
            InputDevice.SOURCE_DPAD | InputDevice.SOURCE_KEYBOARD,
            InputDevice.SOURCE_DPAD,
            Map.of());
    return to.key(code, pad) ? "ok" : "error: nothing is on the glasses";
  }
}

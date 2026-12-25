package ee.schimke.composeai.simulator.apksim.play.cast;

import android.app.Application;
import android.content.ComponentName;
import android.os.IBinder;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleLoader;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

/**
 * Google Cast: made-up receivers on the network, which the app's {@code MediaRouter} lists, sessions with them, and a
 * player that keeps time but fetches and shows nothing. Everything here runs on the main thread.
 */
public final class Cast {
  private static final String USAGE = "usage: cast | cast add NAME | cast remove NAME | cast connect [NAME] | cast disconnect | cast suspend | cast resume"
      + " | cast launch ok|CODE | cast load ok|fail | cast play|pause|stop|next|error | cast seek SECONDS | cast volume 0-100 | cast mute on|off"
      + " | cast message NAMESPACE TEXT";
  private static final int HEARD = 20;

  private static final List<CastReceiver> receivers = new ArrayList<>();
  private static final List<String> heard = new ArrayList<>();
  private static CastRoutes routes;  // from test to test too
  private static int launchError;  // 0 for none
  private static boolean loadFails;
  private static int made;

  private Cast() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    receivers.clear();
    heard.clear();
    launchError = 0;
    loadFails = false;
    made = 0;
    CastModule.reset();
    if (routes == null) routes = new CastRoutes();
    routes.serve(app);
    add("Living Room TV");
    changed();
    service(app, CastRoutes.ACTION, "com.google.android.gms.cast.media.CastMediaRouteProviderService", routes::binder);
    service(app, "com.google.android.gms.cast.service.BIND_CAST_DEVICE_CONTROLLER_SERVICE", "com.google.android.gms.cast.service.CastService",
        () -> new CastController(app, null));
    ModuleLoader.offer(app, "com.google.android.gms.cast.framework.dynamite");
    context.addCommand("cast", Cast::command);
  }

  /** The app and its clients are gone, or go: nothing more is sent to them. */
  public static void reset() {
    for (CastReceiver r : receivers) r.off();
    CastModule.reset();
  }

  private static void service(Application app, String action, String name, Supplier<IBinder> binder) {
    ComponentName component = new ComponentName(GmsPackages.GMS, name);
    GmsPackages.install(app, component, action);
    PlayServices.context().addBoundService(component, i -> i != null && action.equals(i.getAction()), i -> binder.get());
  }

  private static CastReceiver add(String name) {
    CastReceiver r = new CastReceiver(String.format("apksim%026d", ++made), name, made);
    receivers.add(r);
    return r;
  }

  static List<CastReceiver> receivers() {
    return receivers;
  }

  /** Null when it is not there any more. */
  static CastReceiver receiver(String id) {
    for (CastReceiver r : receivers) {
      if (r.id.equals(id)) return r;
    }
    return null;
  }

  private static CastReceiver named(String name) {
    for (CastReceiver r : receivers) {
      if (r.name.equalsIgnoreCase(name)) return r;
    }
    return null;
  }

  /** What the routes say of the receivers is no longer so. */
  static void changed() {
    routes.publish();
  }

  static int launchError() {
    return launchError;
  }

  static boolean loadFails() {
    return loadFails;
  }

  /** A message of the app's own to its receiver app, for the command to tell. */
  static void heard(String namespace, String text) {
    if (heard.size() == HEARD) heard.remove(0);
    heard.add(namespace + " " + text);
  }

  private static String command(String[] a) {
    if (a.length == 1) return state();
    String rest = String.join(" ", Arrays.asList(a).subList(2, a.length));
    String verb = a.length == 2 ? a[1] : a[1] + " _";
    CastSession session = CastModule.session();
    CastReceiver on = session == null ? null : receiver(session.device());
    switch (verb) {
      case "add _" -> {
        if (named(rest) != null) return "error: there is a " + rest;
        add(rest);
        changed();
        return "ok";
      }
      case "remove _" -> {
        CastReceiver r = named(rest);
        if (r == null) return "error: no receiver " + rest;
        receivers.remove(r);
        r.gone();
        changed();
        return "ok";
      }
      case "connect", "connect _" -> {
        CastReceiver r = a.length > 2 ? named(rest) : receivers.isEmpty() ? null : receivers.get(0);
        if (r == null) return "error: no receiver " + rest;
        return CastModule.connect(r) ? "ok" : "error: the app does not look for receivers, or not for one like this";
      }
      case "launch _" -> {
        if (!rest.equals("ok") && !rest.matches("[1-9][0-9]{0,4}")) return USAGE;
        launchError = rest.equals("ok") ? 0 : Integer.parseInt(rest);
        return "ok";
      }
      case "load _" -> {
        if (!rest.equals("ok") && !rest.equals("fail")) return USAGE;
        loadFails = rest.equals("fail");
        return "ok";
      }
      case "disconnect", "suspend", "resume", "play", "pause", "stop", "next", "error", "seek _", "volume _", "mute _", "message _" -> {}
      default -> {
        return USAGE;
      }
    }
    if (on == null) return "error: no session";
    switch (verb) {
      case "disconnect" -> CastModule.disconnect();
      case "suspend" -> {
        if (!on.suspend(true)) return "error: the session is not connected";
      }
      case "resume" -> {
        if (!on.suspend(false)) return "error: the session is not suspended";
      }
      case "volume _" -> {
        if (!rest.matches("[0-9]{1,2}|100")) return USAGE;
        on.volume(Integer.parseInt(rest) / 100.0, on.muted());
      }
      case "mute _" -> {
        if (!rest.equals("on") && !rest.equals("off")) return USAGE;
        on.volume(on.volume(), rest.equals("on"));
      }
      case "message _" -> {
        if (a.length < 4) return USAGE;
        if (!on.say(a[2], String.join(" ", Arrays.asList(a).subList(3, a.length)))) return "error: the app does not listen to " + a[2];
      }
      case "seek _" -> {
        if (!rest.matches("[0-9]{1,7}(\\.[0-9]+)?")) return USAGE;
        if (!on.player().remote("seek", Double.parseDouble(rest))) return "error: nothing is loaded";
      }
      default -> {
        if (!on.player().remote(verb, 0)) return "error: nothing is loaded";
      }
    }
    return "ok";
  }

  private static String state() {
    List<String> names = new ArrayList<>();
    for (CastReceiver r : receivers) names.add(r.name);
    StringBuilder out = new StringBuilder("receivers=" + names + " session=");
    CastSession session = CastModule.session();
    CastReceiver on = session == null ? null : receiver(session.device());
    out.append(session == null ? "none" : session.state());
    if (on != null) {
      out.append(" on=\"").append(on.name).append("\" app=").append(on.app() == null ? "none" : on.app()).append(" volume=").append(Math.round(on.volume() * 100));
      if (on.muted()) out.append(" muted");
      out.append(" media=").append(on.player());
    }
    if (launchError != 0) out.append(" launch=").append(launchError);
    if (loadFails) out.append(" load=fail");
    return out.append(" messages=").append(heard).toString();
  }
}

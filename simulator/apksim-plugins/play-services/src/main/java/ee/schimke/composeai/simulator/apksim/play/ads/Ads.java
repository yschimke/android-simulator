package ee.schimke.composeai.simulator.apksim.play.ads;

import android.app.Application;
import android.content.ComponentName;
import android.os.Parcel;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleLoader;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Google Mobile Ads. The client asks Play services for its ads module, and when that one is newer than the one in the app
 * it loads everything from there: {@link ModuleLoader} says so. The ads are plain test ads, and nothing goes to the
 * network.
 */
public final class Ads {
  static final String DOMAIN = "com.google.android.gms.ads";
  private static final String USAGE = "usage: ads | ads load ok|no-fill|network|invalid|internal"
      + " | ads show ask|watch|skip|click|fail | ads click";

  /** Why no ad is loaded: the client's codes, with what Play services says. */
  enum Failure {
    INTERNAL(0, "Internal error."), INVALID(1, "Invalid request."), NETWORK(2, "Network error."), NO_FILL(3, "No fill.");

    final int code;
    final String message;

    Failure(int code, String message) {
      this.code = code;
      this.message = message;
    }
  }

  private static volatile Failure failure;  // null for none
  private static volatile String show;
  private static volatile boolean initialized;  // from test to test too, as the client's own
  private static final Map<String, Integer> loaded = new TreeMap<>();
  /** An ad in the app's own screen. */
  interface Clickable {
    /** False when it is not on the screen. */
    boolean click();
  }

  private static WeakReference<Clickable> shown = new WeakReference<>(null);

  private Ads() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    failure = null;
    show = null;
    synchronized (loaded) {
      loaded.clear();
    }
    GmsPackages.install(app, new ComponentName(GmsPackages.GMS, "com.google.android.gms.ads.apksim.NoService"), "ee.schimke.composeai.simulator.ads.NONE");
    ModuleLoader.offer(app, "com.google.android.gms.ads.dynamite");
    PlayServices.command("ads", Ads::command);
  }

  static void initialized() {
    initialized = true;
  }

  /** What the command says of every load, null for nothing. */
  static Failure failure() {
    return failure;
  }

  /** Counts a load of {@code kind}, and says why it fails, or null. */
  static Failure load(String kind) {
    Failure f = failure;
    if (f == null) {
      synchronized (loaded) {
        loaded.merge(kind, 1, Integer::sum);
      }
    }
    return f;
  }

  static void shown(Clickable ad) {
    shown = new WeakReference<>(ad);
  }

  /** How a full-screen ad goes: {@code ask} shows it and waits. */
  static String show() {
    String set = show;
    return set != null ? set : PlayServices.context().testRun() ? "watch" : "ask";
  }

  /** An AdError or LoadAdError, with the null marker before it. */
  static void writeError(Parcel p, int code, String message) {
    p.writeInt(1);
    int error = SafeParcels.beginSafeParcel(p);
    SafeParcels.writeIntField(p, 1, code);
    SafeParcels.writeStringField(p, 2, message);
    SafeParcels.writeStringField(p, 3, DOMAIN);
    SafeParcels.finishSafeParcel(p, error);
  }

  private static String command(String[] a) {
    if (a.length == 1) {
      Failure f = failure;
      synchronized (loaded) {
        return "initialized=" + initialized + " load=" + (f == null ? "ok" : name(f)) + " show=" + show() + " loaded=" + loaded;
      }
    }
    if (a.length == 2 && a[1].equals("click")) {
      Clickable ad = shown.get();
      return ad != null && ad.click() ? "ok" : "error: no banner or native ad is shown";
    }
    if (a.length != 3) return USAGE;
    switch (a[1]) {
      case "load" -> {
        if (a[2].equals("ok")) {
          failure = null;
          return "ok";
        }
        for (Failure f : Failure.values()) {
          if (!name(f).equals(a[2])) continue;
          failure = f;
          return "ok";
        }
      }
      case "show" -> {
        if (List.of("ask", "watch", "skip", "click", "fail").contains(a[2])) {
          show = a[2];
          return "ok";
        }
      }
      default -> {}
    }
    return USAGE;
  }

  private static String name(Failure f) {
    return f.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
  }
}

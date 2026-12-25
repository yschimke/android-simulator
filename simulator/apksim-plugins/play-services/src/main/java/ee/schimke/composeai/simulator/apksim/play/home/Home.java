package ee.schimke.composeai.simulator.apksim.play.home;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.os.Binder;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleLoader;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.Screens;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Google Home's APIs: Matter devices to add, share and list ({@code play-services-home}), and the credentials of Thread
 * networks ({@code play-services-threadnetwork}). No radio is used: the {@code matter} and {@code thread} commands say
 * what is there.
 */
public final class Home {
  private static final String MATTER = "usage: matter | matter next [vendor=ID] [product=ID] [type=ID] [room=ROOM] NAME | matter next none"
      + " | matter add [vendor=ID] [product=ID] [type=ID] [room=ROOM] NAME | matter remove NAME | matter screen ask|ok|cancel|error [CODE]"
      + " | matter service INSTANCE ADDRESS PORT [KEY=VALUE...] | matter clear (an ID is decimal, or hex after 0x; ROOM has _ for a space)";

  /** How a screen goes: a question to the user, or its end without one. */
  record How(String name, int error) {
    static final How OK = new How("ok", 0);
    static final How CANCEL = new How("cancel", 0);
    private static final int INTERNAL_ERROR = 8;

    /** {@code words} from {@code from} on, null for what is no such thing. */
    static How of(String[] words, int from) {
      int n = words.length - from;
      if (n == 1 && List.of("ask", "ok", "cancel").contains(words[from])) return new How(words[from], 0);
      if (n < 1 || n > 2 || !words[from].equals("error") || n == 2 && !words[from + 1].matches("[1-9][0-9]{0,4}")) return null;
      return new How("error", n == 1 ? INTERNAL_ERROR : Integer.parseInt(words[from + 1]));
    }

    /** As it starts: a test run has nobody to ask. */
    static How usual() {
      return PlayServices.context().testRun() ? OK : new How("ask", 0);
    }

    /** Gives {@code then} OK, CANCEL or an error, from a dialog when it is a question. */
    void go(Activity over, String title, String message, String yes, Consumer<How> then) {
      if (!name.equals("ask")) {
        then.accept(this);
        return;
      }
      Sheet.<How>show(over, (sheet, done) -> sheet.setTitle(title).setMessage(message)
          .setPositiveButton(yes, (d, w) -> done.accept(OK))
          .setNegativeButton("Cancel", (d, w) -> done.accept(CANCEL)),
          chosen -> then.accept(chosen == null ? CANCEL : chosen));
    }

    @Override
    public String toString() {
      return error == 0 ? name : name + " " + error;
    }
  }

  private static volatile Application app;
  private static How screen;
  private static MatterDevice next;  // null for one the request describes
  private static final List<MatterDevice> devices = new ArrayList<>();
  private static final List<String> shared = new ArrayList<>();
  private static final List<MatterServices.Found> services = new ArrayList<>();

  private Home() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    Home.app = app;
    clear();
    ThreadNetworks.clear();
    service(app, "com.google.android.gms.home.service.START", "com.google.android.gms.home.service.HomeService", () -> new MatterService(app));
    service(app, "com.google.android.gms.threadnetwork.service.START", "com.google.android.gms.threadnetwork.service.ThreadNetworkService", ThreadService::new);
    ModuleLoader.offer(app, GoogleCertificates.MODULE);
    context.addCommand("matter", Home::matter);
    context.addCommand("thread", ThreadNetworks::command);
    context.addActivityResultHandler(Screens::start);
  }

  public static void reset() {
    Screens.reset();
    MatterServices.stop();
  }

  private static void service(Application app, String action, String name, Supplier<Binder> binder) {
    ComponentName component = new ComponentName(GmsPackages.GMS, name);
    GmsPackages.install(app, component, action);
    PlayServices.context().addBoundService(component, i -> i != null && action.equals(i.getAction()), i -> binder.get());
  }

  static PendingIntent screen(Screens.Screen screen) {
    return Screens.pending(app, screen);
  }

  private static synchronized void clear() {
    screen = How.usual();
    next = null;
    devices.clear();
    shared.clear();
    services.clear();
  }

  static synchronized How screen() {
    return screen;
  }

  static synchronized MatterDevice next() {
    return next;
  }

  /** {@code device} is in the home now, and is not found a second time. */
  static synchronized void added(MatterDevice device) {
    devices.removeIf(d -> d.name().equals(device.name()));
    devices.add(device);
    next = null;
  }

  static synchronized void shared(String name) {
    shared.add(name);
  }

  static synchronized List<MatterDevice> devices() {
    return List.copyOf(devices);
  }

  static synchronized MatterServices.Found service(String instance, String type) {
    for (MatterServices.Found f : services) {
      if (f.instance().equalsIgnoreCase(instance)) return f.of(type);
    }
    return null;
  }

  private static synchronized String matter(String[] a) {
    if (a.length == 1) {
      return "screen=" + screen + " next=" + (next == null ? "none" : next) + " devices=" + devices + " shared=" + shared + " services=" + services;
    }
    switch (a[1]) {
      case "next", "add" -> {
        if (a.length == 3 && a[1].equals("next") && a[2].equals("none")) {
          next = null;
          return "ok";
        }
        MatterDevice device = MatterDevice.of(a, 2);
        if (device == null) return MATTER;
        if (a[1].equals("next")) next = device;
        else if (devices.stream().anyMatch(d -> d.name().equals(device.name()))) return "error: there is a " + device.name();
        else devices.add(device);
      }
      case "remove" -> {
        String name = String.join(" ", List.of(a).subList(2, a.length));
        if (name.isEmpty()) return MATTER;
        if (!devices.removeIf(d -> d.name().equals(name))) return "error: no device " + name;
      }
      case "screen" -> {
        How how = How.of(a, 2);
        if (how == null) return MATTER;
        screen = how;
      }
      case "service" -> {
        MatterServices.Found found = MatterServices.Found.of(a, 2);
        if (found == null) return MATTER;
        services.removeIf(f -> f.instance().equalsIgnoreCase(found.instance()));
        services.add(found);
      }
      case "clear" -> {
        if (a.length > 2) return MATTER;
        clear();
      }
      default -> {
        return MATTER;
      }
    }
    return "ok";
  }
}

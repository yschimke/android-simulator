package ee.schimke.composeai.simulator.apksim.play.cast;

import static ee.schimke.composeai.simulator.apksim.play.cast.CastModule.ask;
import static ee.schimke.composeai.simulator.apksim.play.cast.CastModule.bundle;

import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** ISessionManager: the app's session with a receiver, which begins and ends with the route to it. */
final class CastSessions extends ModuleBinder {
  private static final String ROUTER = "com.google.android.gms.cast.framework.internal.IMediaRouter";
  private static final String SESSION_LISTENER = "com.google.android.gms.cast.framework.ISessionManagerListener";
  private static final String STATE_LISTENER = "com.google.android.gms.cast.framework.ICastStateListener";
  private static final String PROVIDER = "com.google.android.gms.cast.framework.ISessionProvider";
  private static final int REQUEST_DISCOVERY = 4;
  private static final int IGNORE_DEFAULT_ROUTE = 1;
  private static final int STOPPED = 2;  // MediaRouter.UNSELECT_REASON_STOPPED

  private final IBinder router;
  private final ClassLoader loader;
  private final Map<Object, IBinder> listeners = new LinkedHashMap<>();  // by the app's own object
  private final Map<Object, IBinder> stateListeners = new LinkedHashMap<>();
  private final Map<String, Bundle> routes = new LinkedHashMap<>();  // those to receivers, by the router's ids
  private Map<String, IBinder> providers = Map.of();
  private CastSession current;
  private boolean routeGone;  // the router knows of the end
  private int told;  // the last cast state

  CastSessions(IBinder router, ClassLoader loader) {
    super("com.google.android.gms.cast.framework.ISessionManager");
    this.router = router;
    this.loader = loader;
  }

  // The app's MediaRouter.

  Bundle selector() {
    Bundle b = new Bundle();
    b.putStringArrayList("controlCategories", new ArrayList<>(providers.keySet()));
    return b;
  }

  /** Looks for receivers that run {@code receiver}, null for none, and those of the app's own session providers. */
  void look(String receiver, Map<String, IBinder> providers) {
    send(router, ROUTER, 11, p -> {});  // clears the callbacks
    this.providers = providers;
    routes.clear();
    if (providers.isEmpty()) return;
    Bundle selector = selector();
    send(router, ROUTER, 1, p -> {
      bundle(p, selector);
      p.writeStrongBinder(new RouteCallback());
    });
    send(router, ROUTER, 2, p -> {
      bundle(p, selector);
      p.writeInt(REQUEST_DISCOVERY);
    });
    told = state();
  }

  private void select(String route) {
    send(router, ROUTER, 5, p -> p.writeString(route));
  }

  private void selectDefault() {
    send(router, ROUTER, 6, p -> {});
  }

  boolean choose(String receiver) {
    for (String route : routes.keySet()) {
      if (!route.endsWith(":" + receiver)) continue;
      select(route);
      return true;
    }
    return false;
  }

  /** IMediaRouterCallback. */
  private final class RouteCallback extends ModuleBinder {
    RouteCallback() {
      super("com.google.android.gms.cast.framework.internal.IMediaRouterCallback");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 1 -> routes.put(data.readString(), extras(data));
        case 2 -> {
          String route = data.readString();
          Bundle extras = extras(data);
          if (current != null && route.equals(current.route())) current.update(extras);
        }
        case 3 -> routes.remove(data.readString());
        case 4 -> selected(data.readString(), extras(data));
        case 6 -> {
          String route = data.readString();
          extras(data);
          unselected(route, data.readInt());
        }
        case 7 -> answer(reply, 220_400_000);  // the next step are routes connected beside the selected one
        case 8 -> {
          data.readString();  // the route asked for, which may have led to this one
          String route = data.readString();
          selected(route, extras(data));
        }
        default -> {
          return false;
        }
      }
      changed();
      return true;
    }

    private Bundle extras(Parcel data) {
      return data.readInt() == 0 ? null : data.readBundle(loader);
    }
  }

  private void selected(String route, Bundle extras) {
    if (current != null) {
      if (route.equals(current.route())) return;
      finish(current, false);
    }
    boolean ours = extras != null && extras.containsKey("com.google.android.gms.cast.EXTRA_CAST_DEVICE");
    IBinder provider = null;  // of a route that is no receiver, the first the app has of its own
    for (Map.Entry<String, IBinder> e : providers.entrySet()) {
      if (provider == null && ours == e.getKey().startsWith("com.google.android.gms.cast.CATEGORY_CAST")) provider = e.getValue();
    }
    if (provider == null) return;
    // The app makes its Session, and with it this.
    if (!(unwrap(ask(provider, PROVIDER, 1, p -> p.writeString(null), Parcel::readStrongBinder, null)) instanceof CastSession session)) return;
    current = session;
    session.start(route, extras);
  }

  private void unselected(String route, int reason) {
    CastSession s = current;
    if (s == null || !route.equals(s.route())) return;
    finish(s, reason == STOPPED && s.stopsReceiver());
  }

  /** Ends {@code s} without a word to the router, which knows. */
  private void finish(CastSession s, boolean stop) {
    routeGone = true;
    s.end(stop);
    routeGone = false;
    if (current == s) current = null;
  }

  // The sessions, and who hears of them.

  CastSession current() {
    return current;
  }

  /** The app went, and its receivers; its router and listeners, which it keeps in statics, may be back. */
  void reset() {
    CastSession s = current;
    current = null;
    if (s != null) {
      s.forget();
      selectDefault();
    }
    told = state();
  }

  void end(boolean byApp, boolean stop) {
    if (current != null) current.end(stop);
  }

  /** {@code s} has ended, or did not start: the listeners hear of that by {@code code}, and the route goes. */
  void over(CastSession s, int code, int error) {
    boolean was = current == s;
    if (was) current = null;
    tell(code, s, p -> p.writeInt(error));
    if (was && !routeGone) selectDefault();
  }

  /** Tells the app's listeners of {@code s}. */
  void tell(int code, CastSession s, Consumer<Parcel> more) {
    for (IBinder listener : List.copyOf(listeners.values())) {
      send(listener, SESSION_LISTENER, code, p -> {
        p.writeStrongBinder(s.wrapped());
        more.accept(p);
      });
    }
    changed();
  }

  private int state() {
    if (current != null && current.connected()) return 4;
    if (current != null && current.connecting()) return 3;
    boolean any = !providers.isEmpty() && ask(router, ROUTER, 4, p -> {
      bundle(p, selector());
      p.writeInt(IGNORE_DEFAULT_ROUTE);
    }, p -> p.readInt() != 0, false);
    return any ? 2 : 1;
  }

  private void changed() {
    int now = state();
    if (now == told) return;
    told = now;
    for (IBinder listener : List.copyOf(stateListeners.values())) send(listener, STATE_LISTENER, 2, p -> p.writeInt(now));
  }

  /** The app's own listener in {@code listener}, which the client wraps anew each time. */
  private static Object own(IBinder listener, String descriptor) {
    return unwrap(ask(listener, descriptor, 1, p -> {}, Parcel::readStrongBinder, null));
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1 -> answer(reply, current == null ? wrap(null) : current.wrapped());
      case 2 -> {
        IBinder listener = data.readStrongBinder();
        listeners.put(own(listener, SESSION_LISTENER), listener);
      }
      case 3 -> listeners.remove(own(data.readStrongBinder(), SESSION_LISTENER));
      case 4 -> {
        IBinder listener = data.readStrongBinder();
        stateListeners.put(own(listener, STATE_LISTENER), listener);
      }
      case 5 -> stateListeners.remove(own(data.readStrongBinder(), STATE_LISTENER));
      case 6 -> {
        boolean byApp = data.readInt() != 0;
        end(byApp, data.readInt() != 0);
      }
      case 7 -> answer(reply, wrap(this));
      case 8 -> answer(reply, state());
      case 9 -> {
        Bundle wanted = data.readInt() == 0 ? null : data.readBundle(loader);
        String route = wanted == null ? null : wanted.getString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY");
        if (route != null) select(route);
      }
      default -> {
        return false;
      }
    }
    return true;
  }
}

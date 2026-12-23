package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.location.Location;
import android.os.Build;
import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.IntentSenderHandler;
import ee.schimke.composeai.simulator.plugin.PersistentStore;
import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.plugin.SystemUiHandler;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * In-sandbox host for active {@link SimulatorPlugin} instances: owns their lifecycle callbacks,
 * control-channel command dispatch, and bridges to core simulator services.
 */
final class SimulatorPluginHost {

  private static volatile SimulatorPluginHost active;

  private final PluginEnvironment environment;
  private final List<SimulatorPlugin> plugins;
  private volatile Application beforeProvidersApp;
  private volatile Application beforeApplicationCreateApp;
  private volatile boolean sessionStarted;
  /** Nanoseconds each plugin's start-up hooks took, by index into {@link #plugins}. */
  private final long[] startupNanos;

  SimulatorPluginHost(PluginEnvironment environment, List<SimulatorPlugin> plugins) {
    this.environment = Objects.requireNonNull(environment, "environment");
    this.plugins = Collections.unmodifiableList(new ArrayList<>(plugins));
    this.startupNanos = new long[this.plugins.size()];
  }

  /** Discovers and initializes the active plugins inside the sandbox class loader. */
  static synchronized SimulatorPluginHost initialize(SystemImageProfile profile, int apiLevel) {
    PluginEnvironment env = SimulatorPlugins.environment(profile, apiLevel);
    List<SimulatorPlugin> discovered =
        SimulatorPlugins.discover(SimulatorPluginHost.class.getClassLoader(), env);
    SimulatorPluginHost host = new SimulatorPluginHost(env, discovered);
    active = host;
    return host;
  }

  /** Returns the active plugin host, initializing it from the current profile and SDK if needed. */
  static synchronized SimulatorPluginHost current() {
    SimulatorPluginHost cur = active;
    if (cur != null) return cur;
    return initialize(SystemImageProfile.current(), Build.VERSION.SDK_INT);
  }

  /** Installs a host with explicit plugins for unit tests. */
  static synchronized SimulatorPluginHost forTest(
      PluginEnvironment environment, List<SimulatorPlugin> plugins) {
    SimulatorPluginHost host = new SimulatorPluginHost(environment, plugins);
    active = host;
    return host;
  }

  static synchronized void resetForTest() {
    active = null;
  }

  List<SimulatorPlugin> plugins() {
    return plugins;
  }

  /** Runs {@link SimulatorPlugin#onBeforeProviders} once for {@code app}. */
  synchronized void onBeforeProviders(Application app) {
    if (beforeProvidersApp == app && app != null) return;
    beforeProvidersApp = app;
    PluginStartupContext context = new StartupContext(app, environment);
    for (int i = 0; i < plugins.size(); i++) {
      long start = System.nanoTime();
      plugins.get(i).onBeforeProviders(context);
      startupNanos[i] += System.nanoTime() - start;
    }
  }

  /** Runs {@link SimulatorPlugin#onBeforeApplicationCreate} once for {@code app}. */
  synchronized void onBeforeApplicationCreate(Application app) {
    if (beforeApplicationCreateApp == app && app != null) return;
    beforeApplicationCreateApp = app;
    PluginStartupContext context = new StartupContext(app, environment);
    for (int i = 0; i < plugins.size(); i++) {
      long start = System.nanoTime();
      plugins.get(i).onBeforeApplicationCreate(context);
      startupNanos[i] += System.nanoTime() - start;
    }
  }

  /** Runs {@link SimulatorPlugin#onSessionStart} for all active plugins. */
  synchronized void onSessionStart(Application app, Navigator navigator, Protocol protocol) {
    sessionStarted = true;
    PluginSessionContext context = new SessionContext(app, environment, navigator, protocol);
    for (int i = 0; i < plugins.size(); i++) {
      long start = System.nanoTime();
      plugins.get(i).onSessionStart(context);
      startupNanos[i] += System.nanoTime() - start;
    }
  }

  boolean isSessionStarted() {
    return sessionStarted;
  }

  /**
   * Whether the plugin that handles {@code (commandName, payload)} reports it as changing UI state,
   * or null when no plugin handles it. Only that plugin is asked: one whose {@code changesUi}
   * answers for every name must not hold every other command (a read such as {@code info} or {@code
   * hierarchy}) for a settle.
   */
  Boolean changesUi(String commandName, JSONObject payload) {
    for (SimulatorPlugin plugin : plugins) {
      if (plugin.handlesCommand(commandName, payload)) {
        return plugin.changesUi(commandName, payload);
      }
    }
    return null;
  }

  /**
   * Dispatches {@code (commandName, payload)} to the first active plugin that claims it, or returns
   * {@code null} if no plugin handles it.
   */
  JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    for (SimulatorPlugin plugin : plugins) {
      if (plugin.handlesCommand(commandName, payload)) {
        return plugin.handleCommand(commandName, payload);
      }
    }
    return null;
  }

  void onCycle() {
    for (SimulatorPlugin plugin : plugins) {
      plugin.onCycle();
    }
  }

  long nextTimerInMs(long wallNowMs, long elapsedNowMs) {
    long soonest = Long.MAX_VALUE;
    for (SimulatorPlugin plugin : plugins) {
      long in = plugin.nextTimerInMs(wallNowMs, elapsedNowMs);
      if (in >= 0 && in < soonest) soonest = in;
    }
    return soonest;
  }

  void onClearData(String packageName) {
    for (SimulatorPlugin plugin : plugins) {
      plugin.onClearData(packageName);
    }
  }

  void onShutdown() {
    for (SimulatorPlugin plugin : plugins) {
      plugin.onShutdown();
    }
  }

  /** JSON summary returned by the {@code plugins} control-channel command. */
  JSONObject describe() {
    JSONArray list = new JSONArray();
    long totalNanos = 0;
    for (int i = 0; i < plugins.size(); i++) {
      SimulatorPlugin plugin = plugins.get(i);
      totalNanos += startupNanos[i];
      List<String> commands = new ArrayList<>(plugin.commandNames());
      Collections.sort(commands);
      JSONArray cmdArray = new JSONArray();
      Protocol.Json usage = new Protocol.Json();
      boolean described = false;
      for (String cmd : commands) {
        cmdArray.put(cmd);
        String line = plugin.commandUsage(cmd);
        if (line != null) {
          usage.put(cmd, line);
          described = true;
        }
      }
      Protocol.Json entry =
          new Protocol.Json()
              .put("id", plugin.id())
              .put("order", plugin.order())
              .put("commands", cmdArray)
              .put("startupMs", millis(startupNanos[i]));
      if (described) entry.put("usage", usage.object());
      list.put(entry.object());
    }
    return new Protocol.Json()
        .put("plugins", list)
        .put("startupMs", millis(totalNanos))
        .object();
  }

  /** [nanos] as milliseconds to a tenth. */
  private static double millis(long nanos) {
    return Math.round(nanos / 100_000.0) / 10.0;
  }

  private static class StartupContext implements PluginStartupContext {
    private final Application app;
    private final PluginEnvironment env;

    StartupContext(Application app, PluginEnvironment env) {
      this.app = app;
      this.env = env;
    }

    @Override
    public Application application() {
      return app;
    }

    @Override
    public PluginEnvironment environment() {
      return env;
    }

    @Override
    public List<JSONObject> takeLaunchState(String section) {
      return LaunchState.take(section);
    }

    @Override
    public void addBroadcastInterceptor(Predicate<Intent> interceptor) {
      SimulatorHooks.addBroadcastInterceptor(interceptor);
    }

    @Override
    public void addStartServiceInterceptor(Function<Intent, ComponentName> interceptor) {
      SimulatorHooks.addStartServiceInterceptor(interceptor);
    }

    @Override
    public void addBindIntentCanonicalizer(UnaryOperator<Intent> canonicalizer) {
      SimulatorHooks.addBindIntentCanonicalizer(canonicalizer);
    }

    @Override
    public void registerPlayServicesApi(Predicate<Object> clientPredicate) {
      PlayServices.registerSimulatedApi(clientPredicate);
    }

    @Override
    public void registerPersistentStore(String name, PersistentStore store) {
      Objects.requireNonNull(store, "store");
      PlayServicesData.register(
          name,
          new PlayServicesData.Store() {
            @Override
            public JSONObject save(PlayServicesData.Move move) throws JSONException {
              return store.save(toDataMove(move));
            }

            @Override
            public void load(JSONObject saved) throws JSONException {
              store.load(saved);
            }
          });
    }

    @Override
    public void permitCleartext(String host, int port) {
      ee.schimke.composeai.simulator.net.CleartextGate.permit(host, port);
    }

    @Override
    public void refuseHosts(java.util.Collection<String> hosts) {
      ee.schimke.composeai.simulator.net.NetworkGate.refuseHosts(hosts);
    }

    @Override
    public long currentTimeMillis() {
      return SimulatorClock.nowMillis();
    }

    private static PersistentStore.DataMove toDataMove(PlayServicesData.Move move) {
      switch (move) {
        case DEVICE:
          return PersistentStore.DataMove.DEVICE;
        case CLOUD:
          return PersistentStore.DataMove.CLOUD;
        case DEVICE_TRANSFER:
          return PersistentStore.DataMove.DEVICE_TRANSFER;
        case REINSTALL:
          return PersistentStore.DataMove.REINSTALL;
        default:
          throw new IllegalArgumentException("unknown move: " + move);
      }
    }
  }

  private static final class SessionContext extends StartupContext implements PluginSessionContext {
    private final Navigator navigator;
    private final Protocol protocol;

    SessionContext(
        Application app, PluginEnvironment env, Navigator navigator, Protocol protocol) {
      super(app, env);
      this.navigator = navigator;
      this.protocol = protocol;
    }

    @Override
    public void emitEvent(String eventName, JSONObject body) {
      if (protocol != null) protocol.event(eventName, body);
    }

    @Override
    public void addSystemUiHandler(SystemUiHandler handler) {
      if (navigator != null && handler != null) {
        navigator.addSystemUi(handler::handle);
      }
    }

    @Override
    public void addIntentSenderHandler(IntentSenderHandler handler) {
      if (navigator != null && handler != null) {
        navigator.addIntentSenderHandler(handler::handle);
      }
    }

    @Override
    public void deliverActivityResult(
        Activity requester, int requestCode, int resultCode, Intent data) {
      if (navigator != null) {
        navigator.deliverResult(requester, requestCode, resultCode, data);
      }
    }

    @Override
    public boolean startSystemScreen(
        Activity screen, Intent request, Activity requester, int requestCode) {
      if (navigator == null) return false;
      // The screen runs with a copy: starting it makes its intent explicit, and the caller's
      // result is matched to the intent as the app started it.
      navigator.startForeign(screen, request, new Intent(request), requester, requestCode);
      return true;
    }

    @Override
    public void addLocationObserver(Consumer<Location> observer) {
      SimulatorHooks.addLocationObserver(observer);
    }

    @Override
    public void addControlPanel(ControlPanel panel) {
      SimulatorControls.register(Objects.requireNonNull(panel, "panel"));
    }

    @Override
    public void addLocationUsage(BooleanSupplier inUse) {
      SimulatorControls.addLocationUsage(inUse);
    }
  }
}

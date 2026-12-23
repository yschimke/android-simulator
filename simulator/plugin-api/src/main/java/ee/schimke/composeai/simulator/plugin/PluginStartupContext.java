package ee.schimke.composeai.simulator.plugin;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.json.JSONObject;

/**
 * Services available to a {@link SimulatorPlugin} during early application startup ({@link
 * SimulatorPlugin#onBeforeProviders} and {@link SimulatorPlugin#onBeforeApplicationCreate}), inside
 * the Android sandbox.
 */
public interface PluginStartupContext {

  /** The simulated Android {@link Application}. */
  Application application();

  /** The simulated device's image profile, API level, capabilities, and launch properties. */
  PluginEnvironment environment();

  /**
   * Consumes and returns the entries for {@code section} from any {@code --state} launch fixtures,
   * in document order, so the plugin can apply them before {@code Application.onCreate()}. Returns
   * an empty list when no entries were provided.
   */
  List<JSONObject> takeLaunchState(String section);

  /** Registers an interceptor for outgoing broadcasts sent by the app. */
  void addBroadcastInterceptor(Predicate<Intent> interceptor);

  /**
   * Registers an interceptor for {@code startService(Intent)} calls; return a non-null {@link
   * ComponentName} to claim the call or {@code null} to let normal service resolution proceed.
   */
  void addStartServiceInterceptor(Function<Intent, ComponentName> interceptor);

  /** Registers a canonicalizer applied to {@code bindService(Intent)} intents before resolution. */
  void addBindIntentCanonicalizer(UnaryOperator<Intent> canonicalizer);

  /**
   * Registers a predicate identifying client instances simulated by this plugin so {@code
   * GoogleApiAvailability.checkApiAvailability(...)} reports them as available.
   */
  void registerPlayServicesApi(Predicate<Object> clientPredicate);

  /**
   * Registers a {@link PersistentStore} under a unique {@code name} so plugin state outside the
   * app's data directory survives restarts, backups, and transfers.
   */
  void registerPersistentStore(String name, PersistentStore store);

  /**
   * Lets the app send plain HTTP to {@code host} at {@code port} even where its network security
   * config forbids it: for a server the plugin itself points the app at (a local emulator), never
   * one the app chose.
   */
  default void permitCleartext(String host, int port) {}

  /**
   * Refuses the app's connections to {@code hosts} (a name, {@code *.suffix}, or {@code host/path}
   * for only {@code HttpURLConnection}'s requests under it) for the rest of the run, as if the device could not resolve them: for a real backend the plugin stands in for. Call
   * it from {@link SimulatorPlugin#onBeforeProviders} to be ahead of an SDK's content provider.
   */
  default void refuseHosts(Collection<String> hosts) {}

  /** Current simulated wall-clock time in epoch milliseconds (respects pinned/frozen clocks). */
  long currentTimeMillis();
}

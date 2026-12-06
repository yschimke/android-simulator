package ee.schimke.composeai.simulator.plugin;

import java.util.Collections;
import java.util.Set;
import org.json.JSONObject;

/**
 * Service Provider Interface (SPI) for extending the Android simulator with simulated SDKs,
 * platform services, Robolectric shadows, and control-channel commands.
 *
 * <p>Implementations are discovered via standard {@link java.util.ServiceLoader}: declare the fully
 * qualified implementation class name in {@code
 * META-INF/services/ee.schimke.composeai.simulator.plugin.SimulatorPlugin} and supply the plugin
 * jar via {@code android-simulator --plugin <jar>} (or {@code AppSimulatorLaunch.plugins}), or
 * bundle it directly in a debug/test APK.
 *
 * <p><strong>Classloader lifecycle:</strong> the simulator instantiates each plugin twice:
 *
 * <ol>
 *   <li><strong>Outside the Android sandbox</strong>, before the sandbox class loader is built, to
 *       call {@link #isEnabled(PluginEnvironment)} and {@link
 *       #configureSandbox(SandboxContribution, PluginEnvironment)}. Implementations must not touch
 *       Android runtime APIs in their constructor or in {@code configureSandbox}.
 *   <li><strong>Inside the Android sandbox</strong>, where all Android framework, Robolectric, and
 *       app classes live, to call {@link #onBeforeProviders(PluginStartupContext)}, {@link
 *       #onBeforeApplicationCreate(PluginStartupContext)}, {@link
 *       #onSessionStart(PluginSessionContext)}, {@link #handleCommand(String, JSONObject)}, {@link
 *       #onCycle()}, {@link #onClearData(String)}, and {@link #onShutdown()}.
 * </ol>
 */
public interface SimulatorPlugin {

  /**
   * Stable, unique identifier for this plugin (for example, {@code "gms-auth"}, {@code "firebase"},
   * or {@code "acme-payments"}). Used for deterministic ordering, diagnostics ({@code plugins}
   * command), and {@code --disable-plugin}.
   */
  String id();

  /**
   * Ordering key among plugins: lower values run earlier. Plugins with the same order are sorted
   * lexicographically by {@link #id()}. Defaults to {@code 0}.
   */
  default int order() {
    return 0;
  }

  /**
   * Whether this plugin should activate for the current simulated device. Return {@code false} to
   * skip shadow registration, lifecycle hooks, and command handling (for example, gating a GMS
   * plugin on {@link SimulatorCapability#GMS}). Defaults to {@code true}.
   */
  default boolean isEnabled(PluginEnvironment environment) {
    return true;
  }

  /**
   * Contributes Robolectric shadows and bytecode instrumentation rules before the Android sandbox
   * is created. Runs outside the sandbox; do not invoke Android runtime methods here.
   */
  default void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {}

  /**
   * Runs inside the sandbox during application startup, before backup restore agents and manifest
   * {@code ContentProvider}s are installed. Use for state or service binders that providers or
   * backup agents may read before {@code Application.onCreate()}.
   */
  default void onBeforeProviders(PluginStartupContext context) {}

  /**
   * Runs inside the sandbox immediately after manifest {@code ContentProvider}s have run and
   * immediately before {@code Application.onCreate()}. Use for wiring SDKs initialized by a content
   * provider (such as {@code FirebaseInitProvider}).
   */
  default void onBeforeApplicationCreate(PluginStartupContext context) {}

  /**
   * Runs inside the sandbox when the simulator control session starts (after {@code
   * Application.onCreate()}), with access to system-UI interceptors and control-channel events.
   */
  default void onSessionStart(PluginSessionContext context) {}

  /**
   * Primary control-channel command names handled by this plugin (for example, {@code
   * Set.of("auth")}). Used for introspection, default {@link #handlesCommand(String, JSONObject)}
   * matching, and default {@link #changesUi(String)}.
   */
  default Set<String> commandNames() {
    return Collections.emptySet();
  }

  /**
   * A short usage line for {@code commandName}: its arguments and what it answers, for example
   * {@code "{op?: state|show|hide} the splash screen's state"}. The {@code plugins} command reports
   * it, so an agent (over MCP, say) can drive a plugin's commands without knowing the plugin in
   * advance. Null, the default, when the plugin gives none.
   */
  default String commandUsage(String commandName) {
    return null;
  }

  /**
   * Whether this plugin handles the given control-channel command and payload. Override when a
   * plugin conditionally intercepts a shared command name based on payload fields.
   */
  default boolean handlesCommand(String commandName, JSONObject payload) {
    return commandNames().contains(commandName);
  }

  /**
   * Whether executing {@code commandName} may change the UI so the simulator waits its settle
   * window before replying. Defaults to {@link #commandNames()}{@code .contains(commandName)}.
   */
  default boolean changesUi(String commandName) {
    return commandNames().contains(commandName);
  }

  /**
   * Whether executing {@code commandName} with {@code payload} may change the UI. Override when only
   * some of a command's operations do (a write that reaches the app, not a read). Defaults to
   * {@link #changesUi(String)}.
   */
  default boolean changesUi(String commandName, JSONObject payload) {
    return changesUi(commandName);
  }

  /**
   * Handles a control-channel command accepted by {@link #handlesCommand(String, JSONObject)}.
   *
   * @return JSON result object sent back to the control-channel client
   */
  default JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    throw new IllegalArgumentException("unsupported command: " + commandName);
  }

  /** Called on each simulator main-loop cycle inside the sandbox. */
  default void onCycle() {}

  /**
   * Milliseconds until this plugin's next scheduled timer (such as a subscription renewal/expiry),
   * or {@link Long#MAX_VALUE} when none is pending. Used by {@code clock advance} to step cleanly
   * through plugin timers in chronological order alongside alarms and jobs.
   */
  default long nextTimerInMs(long wallNowMs, long elapsedNowMs) {
    return Long.MAX_VALUE;
  }

  /** Called when the {@code clearData} ({@code pm clear}) command clears {@code packageName}. */
  default void onClearData(String packageName) {}

  /** Called when the simulator control session disconnects. */
  default void onShutdown() {}
}

package ee.schimke.composeai.simulator.plugin;

import android.app.Activity;
import android.content.Intent;
import android.location.Location;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * Services available to a {@link SimulatorPlugin} once the simulator control session is active
 * ({@link SimulatorPlugin#onSessionStart}), inside the Android sandbox.
 */
public interface PluginSessionContext extends PluginStartupContext {

  /** Emits an asynchronous event on the simulator control channel ({@code {"event": name, ...}}). */
  void emitEvent(String eventName, JSONObject body);

  /** Registers a handler for system/SDK UI activity intents started by the app. */
  void addSystemUiHandler(SystemUiHandler handler);

  /** Registers a handler for {@code startIntentSenderForResult} launches. */
  void addIntentSenderHandler(IntentSenderHandler handler);

  /** Delivers an activity result back to {@code requester} for {@code requestCode}. */
  void deliverActivityResult(Activity requester, int requestCode, int resultCode, Intent data);

  /** Registers an observer notified whenever the simulated device receives a location fix. */
  void addLocationObserver(Consumer<Location> observer);

  /**
   * Publishes {@code panel} to sim.coo.ee, the desktop simulator and other control-channel clients
   * as a set of user-facing controls. See {@link ControlPanel}. Registering a second panel with the
   * same {@link ControlPanel#id()} replaces the first.
   */
  void addControlPanel(ControlPanel panel);

  /**
   * Registers a signal that the app is using location right now (for example a fused location
   * request or a geofence), so the built-in {@code location} control panel shows as active.
   */
  void addLocationUsage(BooleanSupplier inUse);
}

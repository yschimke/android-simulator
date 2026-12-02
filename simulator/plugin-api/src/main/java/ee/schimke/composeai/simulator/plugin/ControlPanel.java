package ee.schimke.composeai.simulator.plugin;

import java.util.List;
import org.json.JSONObject;

/**
 * A group of user-facing controls bound to simulated state, such as Wear Health Services' steps
 * and heart rate or the device's location, that sim.coo.ee and the desktop simulator draw beside
 * the device so a person can change the values while the app runs.
 *
 * <p>Register one from {@link SimulatorPlugin#onSessionStart} with {@link
 * PluginSessionContext#addControlPanel(ControlPanel)}. The simulator then:
 *
 * <ul>
 *   <li>lists it, with its {@link #controls()} and current {@link #values()}, in the {@code
 *       controls} control-channel command;
 *   <li>applies {@code {"cmd":"controls","op":"set","panel":id,"values":{...}}} by checking each
 *       value against its {@link ControlSpec} and calling {@link #setValues(JSONObject)};
 *   <li>polls {@link #isActive()} and {@link #values()} each main-loop cycle (throttled) and emits a
 *       {@code controls} event when either changes, so a host can show the panel as soon as the app
 *       starts using the service behind it, and keep its sliders in step with changes made by
 *       other commands, scenarios or the app itself.
 * </ul>
 *
 * <p>Every method runs on the simulator's main thread inside the Android sandbox, and {@link
 * #isActive()} and {@link #values()} run often: keep them cheap and free of side effects.
 */
public interface ControlPanel {

  /**
   * Stable identifier, unique among panels (for example {@code "whs"} or {@code "location"}).
   * Must match {@code [A-Za-z][A-Za-z0-9_-]{0,39}}.
   */
  String id();

  /** Heading a host shows above the controls (for example {@code "Health Services"}). */
  String title();

  /** The controls, in display order. Read once when the panel is registered. */
  List<ControlSpec> controls();

  /**
   * Current value of each non-{@link ControlSpec.Type#ACTION action} control, keyed by {@link
   * ControlSpec#key()}. A missing key means the value is unknown.
   */
  JSONObject values();

  /**
   * Whether the app is using the state these controls drive right now: for example a registered
   * Health Services callback, or a location request. Hosts show active panels without being asked
   * (sim.coo.ee opens them automatically) and may tuck inactive ones away. Defaults to {@code
   * false}.
   */
  default boolean isActive() {
    return false;
  }

  /** Display order among panels: lower first, then by {@link #id()}. Defaults to {@code 0}. */
  default int order() {
    return 0;
  }

  /**
   * This panel's own Remote Compose document ({@code .rc} bytes), or {@code null} (the default) for
   * the one the host writes from {@link #controls()}: an {@code rc:input/*:v1} input per control,
   * played by the desktop's CMP player and sim.coo.ee's TypeScript player.
   *
   * <p>A plugin that wants its own layout, drawing or wording writes the document itself, usually
   * as a {@code @RemoteComposable} captured at build time with rc-players' creation API and shipped
   * as a resource, and keeps to the same contract so the host can drive it:
   *
   * <ul>
   *   <li>each value is a named string named for its control's {@link ControlSpec#key()}, which the
   *       host sets from {@link #values()} (numbers in JSON-number spelling, toggles {@code
   *       true}/{@code false});
   *   <li>an input ({@code RemoteInput}) keyed by a control's key sends its edits back, checked by
   *       that control's {@link ControlSpec} before {@link #setValues} sees them;
   *   <li>a host action named for an {@link ControlSpec.Type#ACTION action} control's key presses it.
   * </ul>
   *
   * <p>Read once, when the panel is registered.
   */
  default byte[] document() {
    return null;
  }

  /**
   * Applies a change from a host. {@code values} holds one or more control keys, each already
   * checked and normalised by {@link ControlSpec#coerce(Object)} (a {@code Double}, {@code Long},
   * {@code Boolean} or {@code String}); an {@link ControlSpec.Type#ACTION action} arrives as {@code
   * true}. Apply them together, as one update to the app.
   */
  void setValues(JSONObject values) throws Exception;
}

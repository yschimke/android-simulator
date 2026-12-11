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

  /**
   * Whether hosts offer this panel by default, whether or not the app is using it: controls that
   * are generally useful on any app, such as the device's location, rather than ones for a single
   * service, which hosts show once the app {@link #isActive() uses} them and otherwise keep behind
   * a "more panels" choice. Defaults to {@code false}.
   */
  default boolean isFeatured() {
    return false;
  }

  /** Display order among panels: lower first, then by {@link #id()}. Defaults to {@code 0}. */
  default int order() {
    return 0;
  }

  /**
   * This panel's own Remote Compose document ({@code .rc} bytes), drawing the whole panel (its
   * header, layout and controls), or {@code null} (the default) for the one the host writes from
   * {@link #controls()}. Played as is by the desktop's CMP player and sim.coo.ee's TypeScript player.
   *
   * <p>A plugin writes it as a {@code @RemoteComposable} with rc-players' creation API (the
   * components in {@code PanelControls}, or any Remote Compose), captures it at build time (capture
   * needs Compose and Skia on the JVM, which the sandbox doesn't have) and ships the bytes as the
   * resource {@code simulator-panels/<id>.rc}, returned by {@link #bundledDocument}. It keeps to
   * this contract, with {@link #controls()} as the panel's keys, types and ranges:
   *
   * <ul>
   *   <li><b>In:</b> the host sets a named value per control from {@link #values()}: a float per
   *       number, a boolean per toggle, text per choice, status and text (and the chosen option's
   *       index as the integer {@code <key>#index}); {@code panel.title} and {@code panel.active}.
   *       An integer too wide for a float to hold exactly is text.
   *   <li><b>Out:</b> a host action named for a control's key, carrying its new value (a float, 1 or
   *       0, the option's text), sets it, and one with no value presses an {@link
   *       ControlSpec.Type#ACTION action}; free text is an {@code rc:input/text} keyed by its
   *       control. The host checks each against its {@link ControlSpec} before {@link #setValues}
   *       sees it.
   * </ul>
   *
   * <p>Read once, when the panel is registered.
   */
  default byte[] document() {
    return null;
  }

  /**
   * The document {@code owner}'s build shipped for panel {@code id}: the resource {@code
   * simulator-panels/<id>.rc} on {@code owner}'s classpath, or {@code null} when there is none (a
   * build that didn't capture it), so the host writes one from the panel's controls instead.
   */
  static byte[] bundledDocument(Class<?> owner, String id) {
    java.io.InputStream in = owner.getResourceAsStream("/simulator-panels/" + id + ".rc");
    if (in == null) return null;
    try (java.io.InputStream stream = in) {
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[8192];
      for (int n; (n = stream.read(buffer)) > 0; ) out.write(buffer, 0, n);
      return out.toByteArray();
    } catch (java.io.IOException e) {
      return null;
    }
  }

  /**
   * Applies a change from a host. {@code values} holds one or more control keys, each already
   * checked and normalised by {@link ControlSpec#coerce(Object)} (a {@code Double}, {@code Long},
   * {@code Boolean} or {@code String}); an {@link ControlSpec.Type#ACTION action} arrives as {@code
   * true}. Apply them together, as one update to the app.
   */
  void setValues(JSONObject values) throws Exception;
}

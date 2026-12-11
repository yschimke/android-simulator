package ee.schimke.composeai.simulator.plugin;

import java.util.Iterator;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A {@link ControlPanel} over a plugin's control-channel command, for the common shape where a
 * plugin's state is set by fields of a JSON command and read back from a {@code describe()}-style
 * JSON reply. Name each control after the command field it sets:
 *
 * <ul>
 *   <li>{@link #values()} is {@link #describe()}'s fields under the controls' keys, plus whatever
 *       {@link #derived(JSONObject)} works out from it: the {@link ControlSpec#status status}
 *       lines' text, and any control whose field reads back under another name;
 *   <li>{@link #setValues(JSONObject)} sends the changed fields as one {@link #command(JSONObject)},
 *       and each pressed {@link ControlSpec#action action} as {@code {"action": key}}, which is how
 *       the simulator's plugin commands name their operations.
 * </ul>
 *
 * Override {@link #isActive()} with the plugin's own signal that the app is using the service.
 */
public abstract class CommandControlPanel implements ControlPanel {
  private final ControlPanelSpec spec;

  protected CommandControlPanel(ControlPanelSpec spec) {
    this.spec = spec;
  }

  /** The plugin's current state, as its command replies with it. */
  protected abstract JSONObject describe() throws Exception;

  /** Runs the plugin's command with {@code payload}. */
  protected abstract void command(JSONObject payload) throws Exception;

  /**
   * Values worked out from the state {@code described}, keyed by their controls' keys: the status
   * lines' text, and a control's value where its command field reads back under another name.
   * These win over {@link #describe()}'s own fields. None by default.
   */
  protected JSONObject derived(JSONObject described) throws JSONException {
    return new JSONObject();
  }

  @Override
  public final String id() {
    return spec.id;
  }

  @Override
  public final String title() {
    return spec.title;
  }

  @Override
  public final int order() {
    return spec.order;
  }

  @Override
  public final boolean isFeatured() {
    return spec.featured;
  }

  @Override
  public final List<ControlSpec> controls() {
    return spec.controls;
  }

  @Override
  public JSONObject values() {
    try {
      JSONObject described = describe();
      JSONObject out = new JSONObject();
      if (described != null) {
        for (ControlSpec control : spec.controls) {
          if (control.type() == ControlSpec.Type.ACTION || control.isReadOnly()) continue;
          Object value = described.opt(control.key());
          if (value instanceof Number || value instanceof Boolean || value instanceof String) {
            out.put(control.key(), value);
          } else if (value == JSONObject.NULL) {
            // Unset (a reset cleared it): null, so hosts clear the input rather than keep the
            // last value they were sent. A key left out keeps it.
            out.put(control.key(), JSONObject.NULL);
          }
        }
        JSONObject status = derived(described);
        Iterator<String> keys = status.keys();
        while (keys.hasNext()) {
          String key = keys.next();
          out.put(key, status.get(key));
        }
      }
      return out;
    } catch (Exception e) {
      return new JSONObject();
    }
  }

  @Override
  public void setValues(JSONObject values) throws Exception {
    JSONObject fields = new JSONObject();
    Iterator<String> keys = values.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      ControlSpec control = spec.control(key);
      if (control != null && control.type() == ControlSpec.Type.ACTION) {
        command(new JSONObject().put("action", key));
      } else {
        fields.put(key, values.get(key));
      }
    }
    if (fields.length() > 0) command(fields);
  }
}

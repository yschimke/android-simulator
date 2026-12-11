package ee.schimke.composeai.simulator;

import android.app.Application;
import android.location.Location;
import android.location.LocationManager;
import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Iterator;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLocationManager;

/**
 * The built-in {@code location} control panel: the device's location fix, as the {@code location}
 * command sets it. Active while the app has a platform {@link LocationManager} request on any
 * provider, or while a plugin's {@link SimulatorControls#addLocationUsage} signal (fused location
 * requests, geofences) reports location in use.
 */
final class LocationControls implements ControlPanel {

  private static final String[] PROVIDERS = {
    LocationManager.GPS_PROVIDER,
    LocationManager.NETWORK_PROVIDER,
    LocationManager.FUSED_PROVIDER,
    LocationManager.PASSIVE_PROVIDER,
  };

  private static final ControlPanelSpec PANEL = BuiltInControlPanels.LOCATION;

  private final Application app;
  private final DeviceState state;

  LocationControls(Application app, DeviceState state) {
    this.app = app;
    this.state = state;
  }

  @Override
  public String id() {
    return PANEL.id;
  }

  @Override
  public String title() {
    return PANEL.title;
  }

  @Override
  public int order() {
    return PANEL.order;
  }

  @Override
  public boolean isFeatured() {
    return PANEL.featured;
  }

  @Override
  public List<ControlSpec> controls() {
    return PANEL.controls;
  }

  private Location last() {
    LocationManager manager = app.getSystemService(LocationManager.class);
    if (manager == null) return null;
    Location fix = manager.getLastKnownLocation(LocationManager.FUSED_PROVIDER);
    return fix != null ? fix : manager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
  }

  @Override
  public JSONObject values() {
    Location fix = last();
    JSONObject out = new JSONObject();
    if (fix == null) return out;
    try {
      out.put("place", SimulatorLocations.presetNameFor(fix.getLatitude(), fix.getLongitude()));
      out.put("lat", fix.getLatitude());
      out.put("lng", fix.getLongitude());
      out.put("accuracy", (double) fix.getAccuracy());
      if (fix.hasAltitude()) out.put("altitude", fix.getAltitude());
      if (fix.hasSpeed()) out.put("speed", (double) fix.getSpeed());
      if (fix.hasBearing()) out.put("bearing", (double) fix.getBearing());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  @Override
  public boolean isActive() {
    if (SimulatorControls.locationInUse()) return true;
    LocationManager manager = app.getSystemService(LocationManager.class);
    if (manager == null) return false;
    ShadowLocationManager shadow = Shadow.extract(manager);
    for (String provider : PROVIDERS) {
      try {
        if (!shadow.getLocationRequests(provider).isEmpty()) return true;
      } catch (RuntimeException e) {
        // An unknown provider on this API level has no requests.
      }
    }
    return false;
  }

  @Override
  public void setValues(JSONObject values) throws Exception {
    // A fix needs both coordinates: start from the current one, so a single slider moves it.
    JSONObject fix = values();
    fix.remove("place");
    if (!fix.has("lat")) {
      fix.put("lat", SimulatorLocations.MOUNTAIN_VIEW.lat)
          .put("lng", SimulatorLocations.MOUNTAIN_VIEW.lng);
    }
    boolean coordsGiven = values.has("lat") || values.has("lng") || values.has("lon");
    if (!coordsGiven && values.has("place") && !values.isNull("place")) {
      String selected = values.optString("place", "").trim();
      if (!selected.isEmpty() && !"Custom".equalsIgnoreCase(selected)) {
        SimulatorLocations.Place preset = SimulatorLocations.findByName(selected);
        if (preset != null) {
          fix.put("lat", preset.lat).put("lng", preset.lng);
        }
      }
    }
    Iterator<String> keys = values.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if ("place".equals(key)) continue;
      fix.put(key, values.get(key));
    }
    state.command("location", fix);
  }
}

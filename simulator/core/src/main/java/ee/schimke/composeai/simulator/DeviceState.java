package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBatteryManager;
import org.robolectric.shadows.ShadowLocationManager;
import org.robolectric.shadows.ShadowPowerManager;

/**
 * The emulator's extended controls that are not the display: battery and power saving, a mock
 * location, and the time zone. Each sets what the framework's managers report and sends the
 * broadcast the system would, so an app that listens hears the change and one that asks later
 * reads it.
 *
 * <p>Runs on the main thread, inside the sandbox.
 */
final class DeviceState {

  private final Application app;
  private final Navigator navigator;
  private int batteryLevel = 100;
  private int plugged = BatteryManager.BATTERY_PLUGGED_AC;
  private boolean powerSave;
  private final BatteryWarnings warnings = new BatteryWarnings();

  DeviceState(Application app, Navigator navigator) {
    this.app = app;
    this.navigator = navigator;
    // As a device has from boot: BatteryManager's properties (Robolectric's are unset, so
    // BATTERY_PROPERTY_CAPACITY reads Integer.MIN_VALUE, as Kvaesitso's clock showed) and the
    // sticky ACTION_BATTERY_CHANGED, at the level the status bar draws.
    try {
      battery(new JSONObject());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The control-channel commands this class owns, or null when [name] is not one of them. */
  JSONObject command(String name, JSONObject c) throws JSONException {
    switch (name) {
      case "battery":
        return battery(c);
      case "location":
        return location(c);
      case "timezone":
        return timezone(c.getString("value"));
      default:
        return null;
    }
  }

  static boolean changesUi(String name) {
    switch (name) {
      case "battery":
      case "location":
      case "timezone":
        return true;
      default:
        return false;
    }
  }

  /**
   * {@code level} (0–100), {@code plugged} ({@code ac}, {@code usb}, {@code wireless}, {@code
   * none}; or {@code charging} as a boolean) and {@code powerSave}; each optional, the rest kept.
   */
  private JSONObject battery(JSONObject c) throws JSONException {
    int oldLevel = batteryLevel;
    boolean wasCharging = plugged != 0;
    if (c.has("level")) batteryLevel = Math.max(0, Math.min(100, c.getInt("level")));
    else if (c.has("percent")) batteryLevel = Math.max(0, Math.min(100, c.getInt("percent")));
    if (c.has("plugged")) plugged = plugged(c.getString("plugged"));
    if (c.has("charging")) {
      plugged = c.getBoolean("charging") ? BatteryManager.BATTERY_PLUGGED_AC : 0;
    }
    boolean charging = plugged != 0;
    BatteryManager batteryManager = app.getSystemService(BatteryManager.class);
    ShadowBatteryManager battery = Shadow.extract(batteryManager);
    battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, batteryLevel);
    battery.setIntProperty(
        BatteryManager.BATTERY_PROPERTY_STATUS,
        charging
            ? (batteryLevel >= 100
                ? BatteryManager.BATTERY_STATUS_FULL
                : BatteryManager.BATTERY_STATUS_CHARGING)
            : BatteryManager.BATTERY_STATUS_DISCHARGING);
    battery.setIsCharging(charging);
    // The sticky broadcast is how most apps read the battery: registerReceiver(null, filter).
    Intent changed =
        new Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_PRESENT, true)
            .putExtra(BatteryManager.EXTRA_LEVEL, batteryLevel)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
            .putExtra(
                BatteryManager.EXTRA_STATUS,
                charging
                    ? BatteryManager.BATTERY_STATUS_CHARGING
                    : BatteryManager.BATTERY_STATUS_DISCHARGING)
            .putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD);
    app.sendStickyBroadcast(changed);
    if (charging != wasCharging) {
      navigator.broadcast(
          new Intent(charging ? Intent.ACTION_POWER_CONNECTED : Intent.ACTION_POWER_DISCONNECTED));
    }
    switch (warnings.update(oldLevel, wasCharging, batteryLevel, charging)) {
      case LOW:
        navigator.broadcast(new Intent(Intent.ACTION_BATTERY_LOW));
        break;
      case OKAY:
        navigator.broadcast(new Intent(Intent.ACTION_BATTERY_OKAY));
        break;
      default:
        break;
    }
    if (c.has("powerSave") && c.getBoolean("powerSave") != powerSave) {
      powerSave = c.getBoolean("powerSave");
      ShadowPowerManager power = Shadow.extract(app.getSystemService(PowerManager.class));
      power.setIsPowerSaveMode(powerSave);
      navigator.broadcast(new Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED));
    }
    boolean effectivePowerSave = app.getSystemService(PowerManager.class).isPowerSaveMode();
    SimulatorHooks.syncBattery(batteryLevel, charging, warnings.low(), effectivePowerSave);
    return new Protocol.Json()
        .put("level", batteryLevel)
        .put("charging", charging)
        .put("plugged", pluggedName(plugged))
        .put("low", warnings.low())
        .put("powerSave", effectivePowerSave)
        .object();
  }

  private static int plugged(String name) {
    switch (name.toLowerCase(Locale.ROOT)) {
      case "ac":
        return BatteryManager.BATTERY_PLUGGED_AC;
      case "usb":
        return BatteryManager.BATTERY_PLUGGED_USB;
      case "wireless":
        return BatteryManager.BATTERY_PLUGGED_WIRELESS;
      case "none":
      case "unplugged":
        return 0;
      default:
        throw new IllegalArgumentException("plugged is ac, usb, wireless or none, not " + name);
    }
  }

  private static String pluggedName(int plugged) {
    switch (plugged) {
      case BatteryManager.BATTERY_PLUGGED_AC:
        return "ac";
      case BatteryManager.BATTERY_PLUGGED_USB:
        return "usb";
      case BatteryManager.BATTERY_PLUGGED_WIRELESS:
        return "wireless";
      default:
        return "none";
    }
  }

  /**
   * Seeds the simulator's startup location fix, matching the Android Emulator's default (Mountain
   * View, CA) or the user-configured {@value SimulatorLocations#PROPERTY} (e.g. {@code London},
   * {@code 51.5074,-0.1278}, or {@code none} to leave location unset).
   *
   * <p>When no explicit property is set and a fix is already present (for instance from {@link
   * PrivacyAudit} canaries), the existing fix is preserved.
   */
  void seedDefaultLocation() {
    String raw = System.getProperty(SimulatorLocations.PROPERTY);
    boolean explicit = raw != null && !raw.trim().isEmpty();
    LocationManager manager = app.getSystemService(LocationManager.class);
    if (!explicit && manager != null) {
      if (manager.getLastKnownLocation(LocationManager.GPS_PROVIDER) != null
          || manager.getLastKnownLocation("fused") != null) {
        return;
      }
    }
    SimulatorLocations.Place place = SimulatorLocations.defaultPlace();
    if (place == null) return;
    try {
      applyLocationFix(place.lat, place.lng, null, place);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * A fix at {@code lat}/{@code lng} or a named {@code place} ({@code accuracy} metres, {@code
   * altitude}, {@code bearing}, {@code speed}, and optional address metadata {@code locality},
   * {@code adminArea}, {@code country}, {@code countryCode}, {@code postalCode}, {@code address}),
   * delivered to the platform's GPS, network and fused providers (and to any registered GMS fused
   * location observer via {@link SimulatorHooks#notifyLocation}): their listeners hear it and
   * {@code getLastKnownLocation} returns it.
   */
  private JSONObject location(JSONObject c) throws JSONException {
    boolean hasLat = c.has("lat") && !c.isNull("lat");
    boolean hasLng = (c.has("lng") && !c.isNull("lng")) || (c.has("lon") && !c.isNull("lon"));
    String placeName = optNonBlank(c, "place", "city", "name", "query");
    String locality = optNonBlank(c, "locality");
    String adminArea = optNonBlank(c, "adminArea");
    String country = optNonBlank(c, "country");
    String countryCode = optNonBlank(c, "countryCode");
    String postalCode = optNonBlank(c, "postalCode");
    String addressLine = optNonBlank(c, "address");
    boolean hasExplicitAddress =
        locality != null
            || adminArea != null
            || country != null
            || countryCode != null
            || postalCode != null
            || addressLine != null;

    double lat;
    double lng;
    SimulatorLocations.Place resolved;

    if (hasLat && hasLng) {
      lat = c.getDouble("lat");
      lng = c.has("lng") && !c.isNull("lng") ? c.getDouble("lng") : c.getDouble("lon");
      SimulatorLocations.validateLatLng(lat, lng);
      boolean namedCustom =
          (placeName != null && !"Custom".equalsIgnoreCase(placeName)) || hasExplicitAddress;
      if (namedCustom) {
        SimulatorLocations.Place nearby =
            SimulatorLocations.nearestPlace(lat, lng, SimulatorLocations.MAX_REVERSE_RADIUS_KM);
        String effectiveLocality =
            locality != null
                ? locality
                : (placeName != null && !"Custom".equalsIgnoreCase(placeName)
                    ? placeName
                    : (nearby != null ? nearby.locality : null));
        String effectiveAdmin =
            adminArea != null ? adminArea : (nearby != null ? nearby.adminArea : null);
        String effectiveCountry =
            country != null ? country : (nearby != null ? nearby.countryName : null);
        String effectiveCode =
            countryCode != null
                ? countryCode.toUpperCase(Locale.ROOT)
                : (country == null && nearby != null ? nearby.countryCode : null);
        String effectivePostal =
            postalCode != null ? postalCode : (nearby != null ? nearby.postalCode : null);
        resolved =
            new SimulatorLocations.Place(
                lat,
                lng,
                effectiveLocality,
                effectiveAdmin,
                effectiveCountry,
                effectiveCode,
                effectivePostal,
                null,
                null,
                effectiveLocality,
                addressLine,
                null);
        SimulatorLocations.register(resolved);
      } else {
        resolved =
            SimulatorLocations.nearestPlace(lat, lng, SimulatorLocations.MAX_REVERSE_RADIUS_KM);
      }
    } else if (hasLat || hasLng) {
      throw new IllegalArgumentException("location requires both lat and lng (or place)");
    } else if (placeName != null) {
      SimulatorLocations.Place base = SimulatorLocations.parseSpec(placeName);
      if (base == null) {
        throw new IllegalArgumentException("location requires lat/lng or a place name");
      }
      lat = base.lat;
      lng = base.lng;
      if (hasExplicitAddress) {
        resolved =
            new SimulatorLocations.Place(
                lat,
                lng,
                locality != null ? locality : base.locality,
                adminArea != null ? adminArea : base.adminArea,
                country != null ? country : base.countryName,
                countryCode != null
                    ? countryCode.toUpperCase(Locale.ROOT)
                    : (country == null ? base.countryCode : null),
                postalCode != null ? postalCode : base.postalCode,
                base.thoroughfare,
                base.subThoroughfare,
                base.featureName,
                addressLine != null ? addressLine : base.addressLine,
                base.aliases);
        SimulatorLocations.register(resolved);
      } else {
        resolved = base;
      }
    } else {
      throw new IllegalArgumentException("location requires lat/lng or place");
    }

    return applyLocationFix(lat, lng, c, resolved);
  }

  private JSONObject applyLocationFix(
      double lat, double lng, JSONObject extras, SimulatorLocations.Place place)
      throws JSONException {
    LocationManager manager = app.getSystemService(LocationManager.class);
    ShadowLocationManager shadow = Shadow.extract(manager);
    shadow.setLocationEnabled(true);
    Location fusedFix = null;
    for (String provider :
        new String[] {
          LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, "fused"
        }) {
      shadow.setProviderEnabled(provider, true);
      Location fix = new Location(provider);
      fix.setLatitude(lat);
      fix.setLongitude(lng);
      fix.setAccuracy((float) (extras != null ? extras.optDouble("accuracy", 5) : 5));
      if (extras != null && extras.has("altitude") && !extras.isNull("altitude")) {
        fix.setAltitude(extras.getDouble("altitude"));
      }
      if (extras != null && extras.has("bearing") && !extras.isNull("bearing")) {
        fix.setBearing((float) extras.getDouble("bearing"));
      }
      if (extras != null && extras.has("speed") && !extras.isNull("speed")) {
        fix.setSpeed((float) extras.getDouble("speed"));
      }
      fix.setTime(SimulatorHooks.currentTimeMillis());
      fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
      shadow.simulateLocation(provider, fix);
      if ("fused".equals(provider)) fusedFix = fix;
    }
    if (fusedFix != null) SimulatorHooks.notifyLocation(fusedFix);
    Location last = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
    Protocol.Json out =
        new Protocol.Json()
            .put("lat", last == null ? null : last.getLatitude())
            .put("lng", last == null ? null : last.getLongitude())
            .put("accuracy", last == null ? null : last.getAccuracy());
    if (place != null) {
      if (place.displayName() != null) out.put("place", place.displayName());
      if (place.locality != null) out.put("locality", place.locality);
      if (place.countryName != null) out.put("country", place.countryName);
      if (place.countryCode != null) out.put("countryCode", place.countryCode);
    }
    return out.object();
  }

  private static String optNonBlank(JSONObject c, String... keys) {
    for (String key : keys) {
      if (c.has(key) && !c.isNull(key)) {
        String value = c.optString(key, "").trim();
        if (!value.isEmpty()) return value;
      }
    }
    return null;
  }

  /** Sets the default time zone ({@code Europe/London}, ...) and tells the app. */
  private JSONObject timezone(String id) {
    TimeZone zone = SimulatorHooks.parseTimezone(id);
    TimeZone.setDefault(zone);
    SimulatorHooks.notifyTimezoneChanged();
    JSONObject delivered = broadcastTimezoneChanged(zone, app, navigator);
    return new Protocol.Json()
        .put("timezone", TimeZone.getDefault().getID())
        .put("offsetMinutes", zone.getOffset(SimulatorHooks.currentTimeMillis()) / 60000)
        .put("broadcast", delivered)
        .object();
  }

  static TimeZone parseTimezone(String id) {
    return SimulatorHooks.parseTimezone(id);
  }

  static JSONObject broadcastTimezoneChanged(TimeZone zone, Application app, Navigator navigator) {
    Intent intent = new Intent(Intent.ACTION_TIMEZONE_CHANGED).putExtra("time-zone", zone.getID());
    if (navigator != null) {
      return navigator.broadcast(intent);
    }
    if (app != null) {
      app.sendBroadcast(intent);
    }
    return null;
  }
}

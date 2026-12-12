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
  private int batteryHealth = BatteryManager.BATTERY_HEALTH_GOOD;
  private int batteryStatusOverride = -1;
  private boolean batteryPresent = true;
  private boolean powerSave;
  private final BatteryWarnings warnings = new BatteryWarnings();

  DeviceState(Application app, Navigator navigator) {
    this.app = app;
    this.navigator = navigator;
    // As a device has from boot: BatteryManager's properties (Robolectric's are unset, so
    // BATTERY_PROPERTY_CAPACITY reads Integer.MIN_VALUE, as Kvaesitso's clock showed) and the
    // sticky ACTION_BATTERY_CHANGED, at the level the status bar draws.
    applyBattery(true);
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
      case "sensor":
        return DeviceSensors.command(app, c);
      default:
        return null;
    }
  }

  static boolean changesUi(String name) {
    switch (name) {
      case "battery":
      case "location":
      case "timezone":
      case "sensor":
        return true;
      default:
        return false;
    }
  }

  /**
   * {@code level} (0–100), {@code plugged} ({@code ac}, {@code usb}, {@code wireless}, {@code
   * none}; or {@code charging} as a boolean), {@code status}, {@code health}, {@code present},
   * {@code unplug}, {@code reset}, and {@code powerSave}; each optional, the rest kept. With no
   * fields, returns the current battery state without broadcasting.
   */
  private JSONObject battery(JSONObject c) throws JSONException {
    int oldLevel = batteryLevel;
    boolean wasCharging = plugged != 0;
    boolean mutated = false;
    if (c.optBoolean("reset", false)) {
      batteryLevel = 100;
      plugged = BatteryManager.BATTERY_PLUGGED_AC;
      batteryHealth = BatteryManager.BATTERY_HEALTH_GOOD;
      batteryStatusOverride = -1;
      batteryPresent = true;
      mutated = true;
    }
    if (c.optBoolean("unplug", false)) {
      plugged = 0;
      mutated = true;
    }
    if (c.has("level")) {
      batteryLevel = Math.max(0, Math.min(100, c.getInt("level")));
      mutated = true;
    } else if (c.has("percent")) {
      batteryLevel = Math.max(0, Math.min(100, c.getInt("percent")));
      mutated = true;
    }
    if (c.has("plugged")) {
      plugged = plugged(c.getString("plugged"));
      mutated = true;
    }
    if (c.has("charging")) {
      plugged = c.getBoolean("charging") ? BatteryManager.BATTERY_PLUGGED_AC : 0;
      mutated = true;
    }
    if (c.has("health")) {
      batteryHealth = parseHealth(c.get("health"));
      mutated = true;
    }
    if (c.has("status")) {
      // null: the status follows the charger and the level again.
      batteryStatusOverride = c.isNull("status") ? -1 : parseStatus(c.get("status"));
      mutated = true;
    }
    if (c.has("present")) {
      batteryPresent = c.getBoolean("present");
      mutated = true;
    }
    if (c.has("powerSave") && c.getBoolean("powerSave") != powerSave) {
      powerSave = c.getBoolean("powerSave");
      ShadowPowerManager power = Shadow.extract(app.getSystemService(PowerManager.class));
      power.setIsPowerSaveMode(powerSave);
      navigator.broadcast(new Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED));
      mutated = true;
    }
    if (mutated) {
      applyBattery(false);
      boolean charging = plugged != 0;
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
    }
    return describeBattery();
  }

  /**
   * The battery as the device's world keeps it ({@code sim-sysui/1}'s {@code battery} part): what
   * the {@code battery} command sets, each field, so another app's {@link #followBattery} makes its
   * battery this one.
   */
  JSONObject batteryPart() {
    return new Protocol.Json()
        .put("level", batteryLevel)
        .put("plugged", pluggedName(plugged))
        .put("health", healthName(batteryHealth))
        .put("status", batteryStatusOverride < 0 ? null : statusName(batteryStatusOverride))
        .put("present", batteryPresent)
        .put("powerSave", powerSave)
        .object();
  }

  /**
   * Makes this app's battery the device's [part] ({@link #batteryPart}), sending what the system
   * would for each change (the sticky {@code ACTION_BATTERY_CHANGED}, power connected, low, power
   * saving).
   */
  void followBattery(JSONObject part) {
    try {
      JSONObject fields = new JSONObject(part.toString());
      // Absent: a part written before the field existed keeps this app's own.
      if (!fields.has("status")) fields.put("status", JSONObject.NULL);
      battery(fields);
    } catch (JSONException e) {
      throw new IllegalArgumentException("battery part: " + e.getMessage(), e);
    }
  }

  private void applyBattery(boolean initial) {
    boolean charging = plugged != 0;
    int status = effectiveBatteryStatus(charging);
    BatteryManager batteryManager = app.getSystemService(BatteryManager.class);
    ShadowBatteryManager battery = Shadow.extract(batteryManager);
    battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, batteryLevel);
    battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS, status);
    battery.setIsCharging(charging);
    // The sticky broadcast is how most apps read the battery: registerReceiver(null, filter).
    Intent changed =
        new Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_PRESENT, batteryPresent)
            .putExtra(BatteryManager.EXTRA_LEVEL, batteryLevel)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
            .putExtra(BatteryManager.EXTRA_STATUS, status)
            .putExtra(BatteryManager.EXTRA_HEALTH, batteryHealth);
    app.sendStickyBroadcast(changed);
    boolean effectivePowerSave = app.getSystemService(PowerManager.class).isPowerSaveMode();
    SimulatorHooks.syncBattery(batteryLevel, charging, warnings.low(), effectivePowerSave);
  }

  private int effectiveBatteryStatus(boolean charging) {
    if (batteryStatusOverride >= 0) return batteryStatusOverride;
    if (!charging) return BatteryManager.BATTERY_STATUS_DISCHARGING;
    return batteryLevel >= 100
        ? BatteryManager.BATTERY_STATUS_FULL
        : BatteryManager.BATTERY_STATUS_CHARGING;
  }

  private JSONObject describeBattery() {
    boolean charging = plugged != 0;
    int status = effectiveBatteryStatus(charging);
    boolean effectivePowerSave = app.getSystemService(PowerManager.class).isPowerSaveMode();
    String output =
        "Current Battery Service state:\n"
            + "  AC powered: "
            + (plugged == BatteryManager.BATTERY_PLUGGED_AC)
            + "\n"
            + "  USB powered: "
            + (plugged == BatteryManager.BATTERY_PLUGGED_USB)
            + "\n"
            + "  Wireless powered: "
            + (plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS)
            + "\n"
            + "  status: "
            + status
            + "\n"
            + "  health: "
            + batteryHealth
            + "\n"
            + "  present: "
            + batteryPresent
            + "\n"
            + "  level: "
            + batteryLevel
            + "\n"
            + "  scale: 100";
    return new Protocol.Json()
        .put("level", batteryLevel)
        .put("charging", charging)
        .put("plugged", pluggedName(plugged))
        .put("status", statusName(status))
        .put("health", healthName(batteryHealth))
        .put("present", batteryPresent)
        .put("low", warnings.low())
        .put("powerSave", effectivePowerSave)
        .put("output", output)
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

  private static int parseStatus(Object raw) {
    if (raw instanceof Number) return ((Number) raw).intValue();
    String s = raw.toString().trim().toLowerCase(Locale.ROOT).replace('_', '-');
    switch (s) {
      case "unknown":
        return BatteryManager.BATTERY_STATUS_UNKNOWN;
      case "charging":
        return BatteryManager.BATTERY_STATUS_CHARGING;
      case "discharging":
        return BatteryManager.BATTERY_STATUS_DISCHARGING;
      case "not-charging":
        return BatteryManager.BATTERY_STATUS_NOT_CHARGING;
      case "full":
        return BatteryManager.BATTERY_STATUS_FULL;
      default:
        try {
          return Integer.parseInt(s);
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("unknown battery status: " + raw);
        }
    }
  }

  private static String statusName(int status) {
    switch (status) {
      case BatteryManager.BATTERY_STATUS_CHARGING:
        return "charging";
      case BatteryManager.BATTERY_STATUS_DISCHARGING:
        return "discharging";
      case BatteryManager.BATTERY_STATUS_NOT_CHARGING:
        return "not-charging";
      case BatteryManager.BATTERY_STATUS_FULL:
        return "full";
      default:
        return "unknown";
    }
  }

  private static int parseHealth(Object raw) {
    if (raw instanceof Number) return ((Number) raw).intValue();
    String s = raw.toString().trim().toLowerCase(Locale.ROOT).replace('_', '-');
    switch (s) {
      case "good":
        return BatteryManager.BATTERY_HEALTH_GOOD;
      case "overheat":
      case "overheated":
        return BatteryManager.BATTERY_HEALTH_OVERHEAT;
      case "dead":
        return BatteryManager.BATTERY_HEALTH_DEAD;
      case "overvoltage":
      case "over-voltage":
        return BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE;
      case "failure":
      case "failed":
        return BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE;
      case "unknown":
        return BatteryManager.BATTERY_HEALTH_UNKNOWN;
      default:
        try {
          return Integer.parseInt(s);
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("unknown battery health: " + raw);
        }
    }
  }

  private static String healthName(int health) {
    switch (health) {
      case BatteryManager.BATTERY_HEALTH_GOOD:
        return "good";
      case BatteryManager.BATTERY_HEALTH_OVERHEAT:
        return "overheat";
      case BatteryManager.BATTERY_HEALTH_DEAD:
        return "dead";
      case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE:
        return "overvoltage";
      case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE:
        return "failure";
      default:
        return "unknown";
    }
  }

  /**
   * Seeds the simulator's startup location fix, matching the Android Emulator's default (Mountain
   * View, CA) or the user-configured {@value SimulatorLocations#PROPERTY} (e.g. {@code London},
   * {@code 51.5074,-0.1278}, or {@code none} to leave location unset).
   *
   * <p>Called during early application setup before plugins apply their {@code --state} baselines,
   * before privacy canaries, and before providers and {@code Application.onCreate()} run, so
   * explicit {@code gmsLocation} baselines and privacy canaries win cleanly and startup reads see
   * the configured location immediately.
   */
  static void seedDefaultLocation(Application app) {
    if (app == null) return;
    SimulatorLocations.Place place = SimulatorLocations.defaultPlace();
    if (place == null) return;
    try {
      applyLocationFix(app, place.lat, place.lng, null, place);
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
    String op = c.optString("op", "");
    if (c.has("route") && !c.isNull("route")) return startRoute(c);
    switch (op) {
      case "stop":
      case "pause":
      case "resume":
      case "status":
        return routeOp(op);
      default:
        break;
    }
    // A fix of its own ends a route, as setting one in the emulator's extended controls does.
    if (!"get".equals(op)
        && (c.has("lat") || optNonBlank(c, "place", "city", "name", "query") != null)) {
      stopRoute();
    }
    return locationFix(c);
  }

  private LocationPlayback playback;

  /**
   * {@code route}: a {@code .gpx}, {@code .kml} or {@code .geojson} file (absolute, or relative to
   * the simulator's working directory) or a preset ({@code run}, {@code cycle}, {@code drive})
   * laid out from the current fix; {@code speed} a multiplier (1), {@code loop}, {@code
   * intervalMs} between fixes (1000), and for a file without times {@code metersPerSecond}.
   */
  private JSONObject startRoute(JSONObject c) throws JSONException {
    String spec = c.getString("route").trim();
    LocationRoute route;
    if (LocationRoute.isPreset(spec)) {
      LocationManager manager = app.getSystemService(LocationManager.class);
      Location last = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
      SimulatorLocations.Place from = last == null ? SimulatorLocations.MOUNTAIN_VIEW : null;
      double lat = last != null ? last.getLatitude() : from.lat;
      double lng = last != null ? last.getLongitude() : from.lng;
      if (c.has("lat") && c.has("lng")) {
        lat = c.getDouble("lat");
        lng = c.getDouble("lng");
      }
      route = LocationRoute.preset(spec, lat, lng);
    } else {
      java.io.File file = new java.io.File(spec);
      if (!file.isAbsolute()) file = new java.io.File(System.getProperty("user.dir"), spec);
      if (!file.isFile()) {
        throw new IllegalArgumentException(
            "location route " + spec + " is neither a file nor one of " + LocationRoute.PRESETS);
      }
      try {
        route = LocationRoute.load(file, c.optDouble("metersPerSecond", 0));
      } catch (java.io.IOException e) {
        throw new IllegalArgumentException("location route " + file + ": " + e.getMessage(), e);
      }
    }
    stopRoute();
    LocationPlayback next =
        new LocationPlayback(
            route,
            c.optDouble("speed", 1.0),
            c.optBoolean("loop", false),
            c.optLong("intervalMs", 1000),
            SystemClock::elapsedRealtime,
            new RouteSink());
    playback = next;
    DeviceClock clock = DeviceClock.current();
    if (clock != null) clock.addTimer(next);
    next.start();
    scheduleRoute();
    return next.describe();
  }

  private JSONObject routeOp(String op) throws JSONException {
    if (playback == null) {
      if ("status".equals(op)) return new Protocol.Json().put("state", "none").object();
      throw new IllegalArgumentException("location " + op + ": no route is playing");
    }
    LocationPlayback current = playback;
    switch (op) {
      case "stop":
        stopRoute();
        break;
      case "pause":
        current.pause();
        break;
      case "resume":
        current.resume();
        scheduleRoute();
        break;
      default:
        break;
    }
    return current.describe();
  }

  private void stopRoute() {
    LocationPlayback current = playback;
    if (current == null) return;
    current.stop();
    playback = null;
    DeviceClock clock = DeviceClock.current();
    if (clock != null) clock.removeTimer(current);
    routeHandler.removeCallbacksAndMessages(null);
  }

  private final android.os.Handler routeHandler =
      new android.os.Handler(android.os.Looper.getMainLooper());

  /** The next fix, on the main looper: in real time, as the simulated clock keeps up. */
  private void scheduleRoute() {
    routeHandler.removeCallbacksAndMessages(null);
    LocationPlayback current = playback;
    if (current == null || !current.running()) return;
    long delay = current.nextDueInMs();
    if (delay == Long.MAX_VALUE) return;
    routeHandler.postDelayed(
        () -> {
          if (playback != current) return;
          current.tick();
          scheduleRoute();
        },
        delay);
  }

  /** Delivers a route's fixes as {@code location} commands would, and reports each. */
  private final class RouteSink implements LocationPlayback.Sink {
    @Override
    public void fix(int index, int lap, long routeMs, LocationRoute.Fix fix, long lateMs) {
      try {
        JSONObject extras =
            new JSONObject()
                .put("accuracy", fix.accuracy)
                .put("bearing", fix.bearing)
                .put("speed", fix.speed);
        if (!Double.isNaN(fix.altitude)) extras.put("altitude", fix.altitude);
        applyLocationFix(app, fix.lat, fix.lng, extras, null, lateMs, false);
        Protocol protocol = navigator == null ? null : navigator.protocol();
        if (protocol != null) {
          Protocol.Json body =
              new Protocol.Json()
                  .put("state", "fix")
                  .put("route", playback == null ? null : playback.route.name)
                  .put("index", index)
                  .put("lat", fix.lat)
                  .put("lng", fix.lng)
                  .put("bearing", fix.bearing)
                  .put("speed", fix.speed)
                  .put("accuracy", fix.accuracy)
                  .put("routeMs", routeMs)
                  .put("time", SimulatorHooks.currentTimeMillis() - lateMs);
          if (!Double.isNaN(fix.altitude)) body.put("altitude", fix.altitude);
          if (lap > 0) body.put("lap", lap);
          protocol.event("location", body.object());
        }
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public void state(String state) {
      Protocol protocol = navigator == null ? null : navigator.protocol();
      LocationPlayback current = playback;
      if (protocol == null || current == null) return;
      protocol.event(
          "location",
          new Protocol.Json().put("state", state).put("route", current.route.name).object());
      if ("finished".equals(state)) {
        DeviceClock clock = DeviceClock.current();
        if (clock != null) clock.removeTimer(current);
      }
    }
  }

  private JSONObject locationFix(JSONObject c) throws JSONException {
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

    if (!hasLat && !hasLng && placeName == null) {
      if ("get".equals(c.optString("op", "")) || c.length() <= 1 || (c.length() == 2 && c.has("cmd") && (c.has("id") || c.has("settleMs")))) {
        return describeLocation(app, null);
      }
      throw new IllegalArgumentException("location requires lat/lng or place");
    }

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
    } else {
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
    }

    return applyLocationFix(app, lat, lng, c, resolved);
  }

  private static JSONObject applyLocationFix(
      Application app, double lat, double lng, JSONObject extras, SimulatorLocations.Place place)
      throws JSONException {
    return applyLocationFix(app, lat, lng, extras, place, 0, true);
  }

  /** As above, the fix stamped {@code lateMs} before now; {@code describe} answers with the fix. */
  private static JSONObject applyLocationFix(
      Application app,
      double lat,
      double lng,
      JSONObject extras,
      SimulatorLocations.Place place,
      long lateMs,
      boolean describe)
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
      fix.setTime(SimulatorHooks.currentTimeMillis() - lateMs);
      fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos() - lateMs * 1_000_000L);
      shadow.simulateLocation(provider, fix);
      if ("fused".equals(provider)) fusedFix = fix;
    }
    if (fusedFix != null) SimulatorHooks.notifyLocation(fusedFix);
    return describe ? describeLocation(app, place) : null;
  }

  private static JSONObject describeLocation(Application app, SimulatorLocations.Place place) {
    LocationManager manager = app.getSystemService(LocationManager.class);
    Location last = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
    if (place == null && last != null) {
      place =
          SimulatorLocations.nearestPlace(
              last.getLatitude(), last.getLongitude(), SimulatorLocations.MAX_REVERSE_RADIUS_KM);
    }
    Protocol.Json out =
        new Protocol.Json()
            .put("lat", last == null ? null : last.getLatitude())
            .put("lng", last == null ? null : last.getLongitude())
            .put("altitude", last == null ? null : last.getAltitude())
            .put("bearing", last == null ? null : (double) last.getBearing())
            .put("speed", last == null ? null : (double) last.getSpeed())
            .put("accuracy", last == null ? null : last.getAccuracy());
    if (place != null) {
      if (place.displayName() != null) out.put("place", place.displayName());
      if (place.locality != null) out.put("locality", place.locality);
      if (place.countryName != null) out.put("country", place.countryName);
      if (place.countryCode != null) out.put("countryCode", place.countryCode);
    }
    String output =
        last == null
            ? "Last Known Locations:\n  gps: null"
            : String.format(
                Locale.US,
                "Last Known Locations:\n  gps: Location[gps %.6f,%.6f hAcc=%.1f alt=%.1f vel=%.1f bear=%.1f]",
                last.getLatitude(),
                last.getLongitude(),
                last.getAccuracy(),
                last.getAltitude(),
                last.getSpeed(),
                last.getBearing());
    out.put("output", output);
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

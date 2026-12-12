package ee.schimke.composeai.simulator;

import android.os.Handler;
import android.os.Looper;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The device's battery, networks and wall clock, kept by its world ({@code DeviceStateService},
 * {@code sim-sysui/1}): every app's simulator reads and draws the same ones, and sends the
 * system's broadcasts for them ({@code ACTION_BATTERY_CHANGED}, {@code CONNECTIVITY_ACTION}, the
 * minute's {@code TIME_TICK}) as the device's.
 *
 * <p>Each app keeps its managers' state where it did ({@link DeviceState}, {@link NetworkSim},
 * {@link DeviceClock}): the framework's managers here are Robolectric's shadows, which no binder
 * reaches. What changes is who decides it. Whatever changes a part in this app (a command, its
 * quick settings, a setting it wrote, its launch state) is sent to the world as that part ({@link
 * #SET}) on the next cycle. The world broadcasts each change ({@link #CHANGED}) in the order it took
 * them, and every app, this one too, makes its own the device's. Two apps that change the battery
 * at once both end with the one the world took last.
 *
 * <p>An app joining the device follows the parts the world has, and sends it the ones it does not.
 */
final class WorldDeviceState {

  /** Anyone → world: the device's state, each part an app set. */
  static final String GET = "deviceState";

  /** App → world: parts this app changed. */
  static final String SET = "deviceStateSet";

  /** World → every app: the parts set, {@code by} whom, and the state's {@code version}. */
  static final String CHANGED = "deviceStateChanged";

  static final String BATTERY = "battery";
  static final String NETWORK = "network";
  static final String CLOCK = "clock";

  private final DeviceState battery;
  private final DeviceClock clock;

  /** Each part as last sent or followed: its JSON, or the clock's definition. */
  private final Map<String, String> known = new HashMap<>();

  /**
   * The world's version of each part this app last followed: a reply and a broadcast travel
   * separately, so the state asked for while joining may come after a later change, and is older.
   */
  private final Map<String, Long> versions = new HashMap<>();

  /** Set once the world's state is followed: until then, nothing is sent. */
  private boolean joined;

  private WorldDeviceState(DeviceState battery, DeviceClock clock) {
    this.battery = battery;
    this.clock = clock;
  }

  /**
   * The device state of this app, its world's when it has one: null without a world, when each
   * app keeps its own. Call on the main thread, once the app is on the bus.
   */
  static WorldDeviceState join(DeviceState battery, DeviceClock clock) {
    if (!WorldServices.enabled()) return null;
    WorldDeviceState state = new WorldDeviceState(battery, clock);
    DeviceBus.onBroadcast(
        CHANGED,
        (from, body) -> {
          if (WorldServices.SYSTEM.equals(from)) state.follow(body);
        });
    Handler main = new Handler(Looper.getMainLooper());
    DeviceBus.request(WorldServices.SYSTEM, GET, new JSONObject())
        .whenComplete(
            (answer, failure) ->
                main.post(
                    () -> {
                      String error =
                          failure != null ? failure.toString() : Protocol.string(answer, "busError");
                      if (error != null) {
                        System.err.println("world: device state not followed: " + error);
                      } else {
                        state.follow(answer);
                      }
                      state.joined = true;
                      state.cycle();
                    }));
    return state;
  }

  /** Sends the world each part that changed here since it was last sent or followed. */
  void cycle() {
    if (!joined) return;
    JSONObject changed = new JSONObject();
    try {
      NetworkSim network = NetworkSim.peek();
      if (changed(BATTERY, battery.batteryPart().toString())) {
        changed.put(BATTERY, battery.batteryPart());
      }
      if (network != null && changed(NETWORK, network.devicePart().toString())) {
        changed.put(NETWORK, network.devicePart());
      }
      if (changed(CLOCK, clock.definition())) changed.put(CLOCK, clock.part());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    if (changed.length() == 0) return;
    DeviceBus.request(WorldServices.SYSTEM, SET, changed)
        .whenComplete(
            (answer, failure) -> {
              String error =
                  failure != null ? failure.toString() : Protocol.string(answer, "busError");
              if (error != null) System.err.println("world: device state not set: " + error);
            });
  }

  private boolean changed(String part, String now) {
    if (now.equals(known.get(part))) return false;
    known.put(part, now);
    return true;
  }

  /**
   * Makes this app's state the device's [parts] (each of {@link #BATTERY}, {@link #NETWORK} and
   * {@link #CLOCK} it has), unless it already is.
   */
  void follow(JSONObject parts) {
    long version = parts.optLong("version");
    for (Iterator<String> names = parts.keys(); names.hasNext(); ) {
      String name = names.next();
      JSONObject part = parts.optJSONObject(name);
      if (part == null) continue;
      Long followed = versions.get(name);
      // Older than what this app already follows: the state it asked for, overtaken.
      if (followed != null && followed >= version) continue;
      versions.put(name, version);
      try {
        switch (name) {
          case BATTERY:
            if (!part.toString().equals(battery.batteryPart().toString())) {
              battery.followBattery(part);
            }
            known.put(BATTERY, battery.batteryPart().toString());
            break;
          case NETWORK:
            NetworkSim network = NetworkSim.peek();
            if (network == null) break;
            if (!part.toString().equals(network.devicePart().toString())) network.follow(part);
            known.put(NETWORK, network.devicePart().toString());
            break;
          case CLOCK:
            if (!sameClock(part)) clock.follow(part);
            known.put(CLOCK, clock.definition());
            break;
          default:
            break;
        }
      } catch (RuntimeException e) {
        System.err.println("world: device state " + name + " not followed: " + e);
      }
    }
  }

  /** Whether this clock already reads as [part] does: its own change, coming back. */
  private boolean sameClock(JSONObject part) {
    JSONObject mine = clock.part();
    try {
      for (String field : new String[] {"rate", "frozen", "timeZone", "is24Hour", "autoTime"}) {
        if (!String.valueOf(mine.opt(field)).equals(String.valueOf(part.opt(field)))) return false;
      }
      if (part.isNull("wallMillis") || mine.isNull("wallMillis")) {
        return part.isNull("wallMillis") && mine.isNull("wallMillis");
      }
      long theirs = part.getLong("wallMillis");
      // A frozen clock is where it was set, to the millisecond; it never catches up.
      if (part.getBoolean("frozen")) return theirs == mine.getLong("wallMillis");
      // A running one crossed JVMs, read at two host times: equal within a second.
      theirs += Math.round((mine.getLong("at") - part.getLong("at")) * part.getDouble("rate"));
      return Math.abs(theirs - mine.getLong("wallMillis")) <= 1_000L;
    } catch (JSONException e) {
      return false;
    }
  }
}

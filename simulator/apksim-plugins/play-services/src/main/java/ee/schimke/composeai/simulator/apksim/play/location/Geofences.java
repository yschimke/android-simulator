package ee.schimke.composeai.simulator.apksim.play.location;

import android.Manifest;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * The app's geofences, judged at each fix the device has, on the main thread. A device takes up to minutes to notice
 * that it crossed one; here the next fix does.
 */
final class Geofences {
  private static final String EXTRA_TRANSITION = "com.google.android.location.intent.extra.transition";
  private static final String EXTRA_FENCES = "com.google.android.location.intent.extra.geofence_list";
  private static final String EXTRA_LOCATION = "com.google.android.location.intent.extra.triggering_location";

  // GeofenceStatusCodes
  private static final int NOT_AVAILABLE = 1000;
  private static final int TOO_MANY_GEOFENCES = 1001;
  private static final int TOO_MANY_PENDING_INTENTS = 1002;
  private static final int INSUFFICIENT_LOCATION_PERMISSION = 1004;

  private static final int MAX_GEOFENCES = 100;
  private static final int MAX_PENDING_INTENTS = 5;

  // Geofence's transitions, and the bits of the same value in a request's initial trigger
  private static final int ENTER = 1;
  private static final int EXIT = 2;
  private static final int DWELL = 4;

  private static final class Fence {
    final String id;
    final byte[] parcel;  // as the app sent it, and as its events give it back
    final double latitude;
    final double longitude;
    final float radius;
    final long expires;  // elapsed realtime, negative for never
    final int transitions;
    final int loiteringDelay;
    final PendingIntent intent;
    final int initialTrigger;
    Boolean inside;  // null until the first fix
    long since;
    boolean dwelt;
    boolean held;  // crossed by the command: where it says, until the device moves

    Fence(SafeParcels.Fields f, PendingIntent intent, int initialTrigger) {
      id = f.string(1);
      parcel = f.marshall();
      expires = f.longer(2, -1);
      latitude = f.doubled(4, 0);
      longitude = f.doubled(5, 0);
      radius = f.floating(6, 0);
      transitions = f.integer(7, 0);
      loiteringDelay = f.integer(9, -1);
      this.intent = intent;
      this.initialTrigger = initialTrigger;
    }

    /** The transitions that being {@code nowInside} makes, as bits. */
    int moved(boolean nowInside, long now) {
      int made = 0;
      if (inside == null) {
        made = (nowInside ? ENTER : EXIT) & initialTrigger;
        since = now;
        dwelt = (initialTrigger & DWELL) == 0;  // else only after it has been left and entered again
      } else if (inside != nowInside) {
        made = nowInside ? ENTER : EXIT;
        since = now;
        dwelt = false;
      }
      inside = nowInside;
      if (inside && !dwelt && now - since >= loiteringDelay) {
        dwelt = true;
        made |= DWELL;
      }
      return made & transitions;
    }
  }

  private record Event(PendingIntent intent, int transition) {}

  private final Map<String, Fence> fences = new LinkedHashMap<>();
  /** Where the device was when the command crossed the {@link Fence#held} ones. */
  private Location heldAt;

  /** Adds a GeofencingRequest's, and gives {@code done} the status code. */
  void add(Application app, SafeParcels.Fields request, PendingIntent intent, IntConsumer done) {
    List<Fence> added = new ArrayList<>();
    int initialTrigger = request.integer(2, 0);
    for (SafeParcels.Fields f : request.objects(1)) added.add(new Fence(f, intent, initialTrigger));
    FusedLocation.onMain(() -> {
      int status = refusal(app, added);
      done.accept(status);
      if (status != GmsBinder.STATUS_SUCCESS) return;
      for (Fence f : added) fences.put(f.id, f);  // one with the id of another takes its place
      Location last = FusedLocation.lastLocation(app);
      if (last != null) moved(app, last);
    });
  }

  private int refusal(Application app, List<Fence> added) {
    if (!permitted(app)) return INSUFFICIENT_LOCATION_PERMISSION;
    if (!FusedLocation.locationEnabled(app)) return NOT_AVAILABLE;
    dropExpired(SystemClock.elapsedRealtime());
    Map<String, Fence> then = new LinkedHashMap<>(fences);
    for (Fence f : added) then.put(f.id, f);
    if (then.size() > MAX_GEOFENCES) return TOO_MANY_GEOFENCES;
    Set<PendingIntent> intents = new HashSet<>();
    for (Fence f : then.values()) intents.add(f.intent);
    return intents.size() > MAX_PENDING_INTENTS ? TOO_MANY_PENDING_INTENTS : GmsBinder.STATUS_SUCCESS;
  }

  private void dropExpired(long now) {
    fences.values().removeIf(f -> f.expires >= 0 && now >= f.expires);
  }

  /** The exact location, and for an app that targets Android 10 the location in the background too. */
  private static boolean permitted(Application app) {
    return FusedLocation.hasFinePermission(app)
        && (app.getApplicationInfo().targetSdkVersion < Build.VERSION_CODES.Q
            || app.checkPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION, Process.myPid(), Process.myUid())
                == PackageManager.PERMISSION_GRANTED);
  }

  /** Removes those with {@code ids}, or when null those of {@code intent}. */
  void remove(List<String> ids, PendingIntent intent, Runnable done) {
    FusedLocation.onMain(() -> {
      if (ids != null) fences.keySet().removeAll(ids);
      else fences.values().removeIf(f -> f.intent.equals(intent));
      done.run();
    });
  }

  void moved(Application app, Location fix) {
    if (fences.isEmpty() || fix == null || !permitted(app)) return;
    long now = SystemClock.elapsedRealtime();
    dropExpired(now);
    Map<Event, ArrayList<byte[]>> events = new LinkedHashMap<>();
    if (heldAt == null || heldAt.getLatitude() != fix.getLatitude() || heldAt.getLongitude() != fix.getLongitude()) letGo();
    float[] distance = new float[1];
    for (Fence f : fences.values()) {
      Location.distanceBetween(f.latitude, f.longitude, fix.getLatitude(), fix.getLongitude(), distance);
      int made = f.moved(f.held ? f.inside : distance[0] <= f.radius, now);
      for (int transition : new int[] {ENTER, EXIT, DWELL}) {
        if ((made & transition) == 0) continue;
        events.computeIfAbsent(new Event(f.intent, transition), e -> new ArrayList<>()).add(f.parcel);
      }
    }
    events.forEach((event, crossed) -> tell(app, event, crossed, fix));
  }

  private void letGo() {
    for (Fence f : fences.values()) f.held = false;
  }

  /** False when the app no longer takes them. */
  private boolean tell(Application app, Event event, ArrayList<byte[]> crossed, Location fix) {
    Intent fill = new Intent();
    fill.putExtra(EXTRA_TRANSITION, event.transition);
    fill.putExtra(EXTRA_FENCES, crossed);
    fill.putExtra(EXTRA_LOCATION, new Location(fix));
    boolean sent = FusedLocation.send(app, event.intent, fill);
    if (!sent) fences.values().removeIf(f -> f.intent.equals(event.intent));
    return sent;
  }

  /** Where a device that has no location would have crossed {@code f}: its middle, or a little north of it. */
  private static Location at(Fence f, boolean inside) {
    double north = inside ? 0 : f.radius * 1.1 / 111_000;  // metres of a degree
    Location l = new Location("fused");
    l.setLatitude(f.latitude + north <= 90 ? f.latitude + north : f.latitude - north);
    l.setLongitude(f.longitude);
    l.setAccuracy(5f);
    l.setTime(System.currentTimeMillis());
    l.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
    return l;
  }

  /** Crosses the one with {@code id} without moving the device. Null, or why not. */
  String cross(Application app, String id, String how) {
    int transition = switch (how) {
      case "enter" -> ENTER;
      case "exit" -> EXIT;
      case "dwell" -> DWELL;
      default -> 0;
    };
    if (transition == 0) return "error: a geofence is crossed with enter, exit or dwell, not " + how;
    long now = SystemClock.elapsedRealtime();
    dropExpired(now);
    Fence f = fences.get(id);
    if (f == null) return "error: the app has no geofence " + id + (fences.isEmpty() ? "" : "; it has " + String.join(", ", fences.keySet()));
    if ((f.transitions & transition) == 0) return "error: the app did not ask to be told of " + how + " for " + id;
    if (!permitted(app)) return "error: the app no longer has the location permissions that geofences need";
    f.inside = transition != EXIT;
    f.since = now;
    f.dwelt = transition == DWELL;
    Location fix = FusedLocation.lastLocation(app);
    if (fix != null && (heldAt == null || heldAt.distanceTo(fix) > 0)) letGo();
    heldAt = fix;
    f.held = true;
    Location where = fix != null ? fix : at(f, f.inside);
    return tell(app, new Event(f.intent, transition), new ArrayList<>(List.of(f.parcel)), where) ? null
        : "error: the app cancelled the PendingIntent of " + id;
  }

  @Override
  public String toString() {
    dropExpired(SystemClock.elapsedRealtime());
    List<String> all = new ArrayList<>();
    for (Fence f : fences.values()) {
      all.add(f.id + " @" + f.latitude + "," + f.longitude + " r=" + f.radius + " "
          + (f.inside == null ? "unknown" : f.inside ? "inside" : "outside"));
    }
    return all.toString();
  }

  void clear() {
    fences.clear();
    heldAt = null;
  }
}

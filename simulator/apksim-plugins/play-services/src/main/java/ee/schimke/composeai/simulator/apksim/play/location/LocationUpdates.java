package ee.schimke.composeai.simulator.apksim.play.location;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeBoolField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeListField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeLongField;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.location.Location;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SystemClock;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The app's requests for location updates, and those waiting for one current location. They are changed and answered
 * on the main thread, where the fixes arrive ({@link LocationSim}); a call from a client's own thread is queued there,
 * so that an update is not delivered before the answer to the request for it.
 */
final class LocationUpdates {
  private static final String LISTENER = "com.google.android.gms.location.ILocationListener";
  private static final String CALLBACK = "com.google.android.gms.location.ILocationCallback";
  private static final String LOCATION_RESULT = "com.google.android.gms.location.LocationResult";
  private static final String EXTRA_RESULT = "com.google.android.gms.location.EXTRA_LOCATION_RESULT";
  private static final String EXTRA_LOCATION = "com.google.android.location.LOCATION";
  /** How much sooner than its interval a fix may come: they are sent once a second, give or take the frame. */
  private static final long INTERVAL_SLACK_MS = 50;

  /**
   * Who is told: a listener or a callback by its binder, or a PendingIntent. A client that asks again for the same
   * listener comes with a new binder and names the {@code old} one.
   */
  record Receiver(IBinder listener, IBinder callback, PendingIntent intent, IBinder old) {
    boolean replaces(Receiver o) {
      if (old != null && (old == o.listener || old == o.callback)) return true;
      return listener == o.listener && callback == o.callback && Objects.equals(intent, o.intent);
    }
  }

  /**
   * The parts of a LocationRequest that decide which fixes are delivered. Its smallest interval is not one of them: it
   * is for fixes that come sooner because another app asked for them.
   */
  record Request(long interval, float minDistance, int maxUpdates, long duration, long maxAge, boolean coarse) {
    static Request of(SafeParcels.Fields f) {
      long interval = f.longer(2, 3_600_000);
      // Clients before 21 give the time it ends, and no age: the last location is a first update whatever its age.
      long ends = f.longer(5, Long.MAX_VALUE);
      long duration = ends == Long.MAX_VALUE ? f.longer(10, Long.MAX_VALUE) : ends - SystemClock.elapsedRealtime();
      long maxAge = f.longer(11, Long.MAX_VALUE);
      return new Request(interval, f.floating(7, 0), f.integer(6, Integer.MAX_VALUE), duration,
          maxAge < 0 ? interval : maxAge, f.integer(12, 0) == 1);
    }
  }

  private static final class Update {
    final Receiver receiver;
    final Request request;
    final long ends;
    Location last;
    long lastAt;
    int delivered;

    Update(Receiver receiver, Request request) {
      this.receiver = receiver;
      this.request = request;
      long now = SystemClock.elapsedRealtime();
      this.ends = request.duration() > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + request.duration();
    }

    boolean wants(Location fix, long now) {
      if (last == null) return true;
      return now - lastAt >= request.interval() - INTERVAL_SLACK_MS
          && (request.minDistance() <= 0 || last.distanceTo(fix) >= request.minDistance());
    }
  }

  private static final class Current {
    final Consumer<Location> answer;
    Runnable timeout;

    Current(Consumer<Location> answer) {
      this.answer = answer;
    }
  }

  private final CopyOnWriteArrayList<Update> updates = new CopyOnWriteArrayList<>();
  private final CopyOnWriteArrayList<Current> waiting = new CopyOnWriteArrayList<>();
  /** Set once the app asks for a location, from when on Play services says that one is available. */
  private volatile boolean asked;
  private volatile boolean available;

  /** The requests that stand. */
  int size() {
    long now = SystemClock.elapsedRealtime();
    return (int) updates.stream().filter(u -> now < u.ends).count();
  }

  boolean available(Application app) {
    return asked && FusedLocation.lastLocation(app) != null;
  }

  void add(Application app, Receiver receiver, Request request, Runnable added) {
    asked = true;
    FusedLocation.onMain(() -> {
      updates.removeIf(u -> receiver.replaces(u.receiver));  // asked again: the new request takes the place of the old
      added.run();
      if (request.maxUpdates() <= 0 || request.duration() <= 0) return;
      Update u = new Update(receiver, request);
      updates.add(u);
      Location last = FusedLocation.lastLocation(app);
      available = last != null;
      tellAvailable(u);
      if (updates.contains(u) && last != null && FusedLocation.age(last) <= request.maxAge()) deliver(app, u, last, SystemClock.elapsedRealtime());
    });
  }

  void remove(Receiver receiver, Runnable removed) {
    FusedLocation.onMain(() -> {
      updates.removeIf(u -> receiver.replaces(u.receiver));
      removed.run();
    });
  }

  /** One location, not older than {@code maxAge}: the last, or the next within {@code duration}, else null. */
  Runnable current(Application app, long maxAge, long duration, boolean coarse, Consumer<Location> answer) {
    asked = true;
    Current c = new Current(fix -> taken(() -> {
      answer.accept(FusedLocation.forApp(app, fix, coarse));
      return true;
    }));
    waiting.add(c);
    FusedLocation.onMain(() -> {
      if (!waiting.contains(c)) return;  // cancelled meanwhile
      Location last = FusedLocation.lastLocation(app);
      if (last != null && FusedLocation.age(last) <= maxAge) {
        waiting.remove(c);
        c.answer.accept(last);
      } else if (duration <= 0 || !FusedLocation.locationEnabled(app)) {
        waiting.remove(c);
        c.answer.accept(null);
      } else if (duration < Long.MAX_VALUE) {
        c.timeout = () -> {
          if (waiting.remove(c)) c.answer.accept(null);
        };
        new Handler(Looper.getMainLooper()).postDelayed(c.timeout, duration);
      }
    });
    return () -> waiting.remove(c);
  }

  /** A fix from the device, or null when there is none any more. */
  void moved(Application app, Location fix) {
    if (updates.isEmpty() && waiting.isEmpty()) return;
    boolean now = fix != null;
    if (now != available) {
      available = now;
      for (Update u : updates) tellAvailable(u);
    }
    if (fix == null) return;
    for (Current c : waiting) {
      if (!waiting.remove(c)) continue;
      if (c.timeout != null) new Handler(Looper.getMainLooper()).removeCallbacks(c.timeout);
      c.answer.accept(fix);
    }
    long at = SystemClock.elapsedRealtime();
    for (Update u : updates) {
      if (at >= u.ends) updates.remove(u);
      else if (u.wants(fix, at)) deliver(app, u, fix, at);
    }
  }

  void clear() {
    updates.clear();
    waiting.clear();
    asked = false;
    available = false;
  }

  private void deliver(Application app, Update u, Location fix, long now) {
    Location l = FusedLocation.forApp(app, fix, u.request.coarse());
    if (l == null) return;  // the permission has been taken away
    u.last = fix;
    u.lastAt = now;
    if (++u.delivered >= u.request.maxUpdates()) updates.remove(u);
    if (!taken(() -> tell(app, u.receiver, l))) updates.remove(u);
  }

  /**
   * Runs the client's code on this thread, which may throw: an executor that was shut down, say. On a device it runs in
   * the app's own process, where a callback that throws is logged, and the next receiver is told all the same.
   */
  private static boolean taken(BooleanSupplier call) {
    try {
      return call.getAsBoolean();
    } catch (RuntimeException e) {
      System.err.println("[apksim] Play services: a location was not taken: " + e);
      return false;
    }
  }

  /** False when the receiver is gone. */
  private static boolean tell(Application app, Receiver r, Location l) {
    if (r.listener() != null) {
      return GmsBinder.send(r.listener(), LISTENER, 1, p -> {
        p.writeInt(1);
        l.writeToParcel(p, 0);
      });
    } else if (r.callback() != null) {
      return GmsBinder.send(r.callback(), CALLBACK, 1, p -> {
        p.writeInt(1);
        writeResult(p, l);
      });
    } else if (r.intent() != null) {
      return FusedLocation.send(app, r.intent(), updateIntent(app, l));
    }
    return true;
  }

  private static void writeResult(Parcel p, Location l) {
    int result = beginSafeParcel(p);  // LocationResult
    writeListField(p, 1, java.util.List.of(l), (out, item) -> item.writeToParcel(out, 0));
    finishSafeParcel(p, result);
  }

  /** What Play services adds to the app's intent: the LocationResult, as an object of the app's class and as bytes. */
  private static Intent updateIntent(Application app, Location l) {
    Intent fill = new Intent();
    fill.putExtra(EXTRA_LOCATION, l);
    Parcel p = Parcel.obtain();
    try {
      writeResult(p, l);
      fill.putExtra(EXTRA_RESULT + "_BYTES", p.marshall());
      p.setDataPosition(0);
      Class<?> type = Class.forName(LOCATION_RESULT, true, app.getClassLoader());
      Parcelable.Creator<?> creator = (Parcelable.Creator<?>) type.getField("CREATOR").get(null);
      fill.putExtra(EXTRA_RESULT, (Parcelable) creator.createFromParcel(p));
    } catch (ReflectiveOperationException renamed) {
      // The bytes are enough for a client that new.
    } finally {
      p.recycle();
    }
    return fill;
  }

  /** Tells a LocationCallback, the only receiver that hears of it, and drops the request of one that can't be told. */
  private void tellAvailable(Update u) {
    IBinder callback = u.receiver.callback();
    if (callback == null) return;
    if (!taken(() -> GmsBinder.send(callback, CALLBACK, 2, p -> {
      p.writeInt(1);
      writeAvailability(p, available);
    }))) updates.remove(u);
  }

  /** A LocationAvailability: its status is below 1000 when there is a location. */
  static void writeAvailability(Parcel p, boolean available) {
    int availability = beginSafeParcel(p);
    writeIntField(p, 1, 1);
    writeIntField(p, 2, 1);
    writeLongField(p, 3, available ? SystemClock.elapsedRealtimeNanos() : 0);
    writeIntField(p, 4, available ? 0 : 1000);
    writeBoolField(p, 6, available);
    finishSafeParcel(p, availability);
  }
}

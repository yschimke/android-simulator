package ee.schimke.composeai.simulator.inspect;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Room's {@code InvalidationTracker}s, as {@link ee.schimke.composeai.simulator.net.RoomHook}
 * records each one its constructor makes. After the {@code db} command changes a database on the
 * app's own connection, {@link #refreshAll} asks each to re-read its tables' versions, so queries
 * observed through {@code Flow} or {@code LiveData} re-run, which is what Android Studio's Database
 * Inspector does on a device (where it finds the trackers on the heap).
 */
public final class RoomTrackers {

  private static final List<WeakReference<Object>> TRACKERS = new ArrayList<>();

  private RoomTrackers() {}

  /** Called at the end of each {@code InvalidationTracker} constructor. Never throws. */
  public static void track(Object tracker) {
    if (tracker == null) return;
    synchronized (TRACKERS) {
      TRACKERS.removeIf(ref -> ref.get() == null);
      TRACKERS.add(new WeakReference<>(tracker));
    }
  }

  /** The trackers still alive. */
  static List<Object> trackers() {
    List<Object> out = new ArrayList<>();
    synchronized (TRACKERS) {
      for (WeakReference<Object> ref : TRACKERS) {
        Object tracker = ref.get();
        if (tracker != null) out.add(tracker);
      }
    }
    return out;
  }

  /**
   * Asks every tracker to refresh: {@code refreshVersionsAsync()} (Room 2.6 and before, still
   * there after), else {@code refreshAsync()}. Returns how many did.
   */
  public static int refreshAll() {
    int refreshed = 0;
    for (Object tracker : trackers()) {
      if (refresh(tracker)) refreshed++;
    }
    return refreshed;
  }

  static boolean refresh(Object tracker) {
    for (String name : new String[] {"refreshVersionsAsync", "refreshAsync"}) {
      try {
        Method method = tracker.getClass().getMethod(name);
        method.invoke(tracker);
        return true;
      } catch (NoSuchMethodException e) {
        // Try the next name.
      } catch (ReflectiveOperationException | RuntimeException e) {
        return false;
      }
    }
    return false;
  }

  /** For tests. */
  static void clear() {
    synchronized (TRACKERS) {
      TRACKERS.clear();
    }
  }
}

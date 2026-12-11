package ee.schimke.composeai.simulator.leaks;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;

/**
 * An object {@link LeakDetector} expects to be garbage collected soon, as LeakCanary's {@code
 * KeyedWeakReference}. The heap analysis ({@code ee.schimke.composeai.leaks.LeakAnalysis}) finds
 * the referents of this class's {@link #retained} instances in the heap dump by these fields'
 * names: rename them there too.
 */
final class WatchedReference extends WeakReference<Object> {

  final long key;

  /** Why it was watched: "Activity received Activity#onDestroy() callback". */
  final String description;

  final String className;

  /** When it was watched, on {@link System#nanoTime()}: wall time, whatever the device's clock. */
  final long watchedNanos;

  /** Still reachable {@link LeakDetector#RETAINED_AFTER_MS} after it was watched, and a GC. */
  volatile boolean retained;

  WatchedReference(
      Object referent, ReferenceQueue<Object> queue, long key, String description, long nanos) {
    super(referent, queue);
    this.key = key;
    this.description = description;
    this.className = referent.getClass().getName();
    this.watchedNanos = nanos;
  }

  long ageMillis(long nowNanos) {
    return (nowNanos - watchedNanos) / 1_000_000;
  }
}

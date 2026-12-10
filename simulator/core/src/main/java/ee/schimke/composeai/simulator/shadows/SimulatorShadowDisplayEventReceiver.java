package ee.schimke.composeai.simulator.shadows;

import android.os.Handler;
import android.os.Looper;
import android.os.MessageQueue;
import android.os.SystemClock;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowChoreographer;
import org.robolectric.shadows.ShadowDisplayEventReceiver;
import org.robolectric.shadows.ShadowSystem;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * A {@code Choreographer} on a thread of the app's own, not the main thread's, gets its frames. On
 * a device every looper's Choreographer has its own vsync. Robolectric's receivers share one "next
 * vsync" time, which the first receiver to see it due takes: the main thread's, which asks for a
 * frame every frame, so another thread's Choreographer never had a frame callback. A game engine
 * paces itself by one on a thread of its own (Unity's player, its "UnityChoreographer"), and waited
 * for it forever.
 *
 * <p>The main thread's receivers are Robolectric's, as before. Another looper's has a vsync of its
 * own: asked for one, it is delivered on that looper at the next frame (the Choreographer's frame
 * delay) of the simulator's clock, as a message on its queue. Added to the shadow map by name, by
 * {@code SimulatorSandbox}.
 */
@Implements(className = "android.view.DisplayEventReceiver", isInAndroidSdk = false)
@SuppressWarnings({"rawtypes", "unchecked"})
public class SimulatorShadowDisplayEventReceiver extends ShadowDisplayEventReceiver {

  /** Pointers of this shadow's own receivers, far above those of Robolectric's registry. */
  private static final long FIRST = 1L << 48;

  private static final AtomicLong next = new AtomicLong(FIRST);
  private static final Map<Long, OwnReceiver> own = new ConcurrentHashMap<>();

  /** A receiver on a looper other than the main one. */
  private static final class OwnReceiver {
    final WeakReference<?> receiver;
    final Handler handler;
    int frame;
    boolean scheduled;
    Object latest;

    OwnReceiver(WeakReference<?> receiver, Looper looper) {
      this.receiver = receiver;
      this.handler = new Handler(looper);
    }

    synchronized void schedule() {
      if (scheduled) return;
      scheduled = true;
      long delayMs = Math.max(1, ShadowChoreographer.getFrameDelay().toMillis());
      long now = SystemClock.uptimeMillis();
      handler.postAtTime(this::vsync, this, (now / delayMs + 1) * delayMs);
    }

    private void vsync() {
      synchronized (this) {
        scheduled = false;
      }
      Object real = receiver.get();
      if (real == null) return;
      Object data = vsyncEventData();
      synchronized (this) {
        latest = data;
      }
      ShadowDisplayEventReceiver shadow = Shadow.extract(real);
      ReflectionHelpers.callInstanceMethod(
          ShadowDisplayEventReceiver.class,
          shadow,
          "onVsync",
          ClassParameter.from(long.class, ShadowSystem.nanoTime()),
          ClassParameter.from(int.class, ++frame),
          ClassParameter.from(Object.class, data));
    }

    synchronized Object latest() {
      return latest != null ? latest : vsyncEventData();
    }

    void dispose() {
      handler.removeCallbacksAndMessages(this);
    }
  }

  /** A VsyncEventData as Robolectric's own receivers make one (none before API 31). */
  private static Object vsyncEventData() {
    try {
      Class<?> nativeReceiver =
          Class.forName(
              ShadowDisplayEventReceiver.class.getName() + "$NativeDisplayEventReceiver",
              false,
              ShadowDisplayEventReceiver.class.getClassLoader());
      return ReflectionHelpers.callStaticMethod(
          nativeReceiver,
          "newVsyncEventData",
          ClassParameter.from(long.class, ShadowChoreographer.getFrameDelay().toNanos()));
    } catch (ClassNotFoundException | RuntimeException e) {
      return null;
    }
  }

  private static boolean onMainThread() {
    Looper looper = Looper.myLooper();
    return looper == null || looper == Looper.getMainLooper();
  }

  private static long ownInit(WeakReference<?> receiver) {
    long ptr = next.getAndIncrement();
    own.put(ptr, new OwnReceiver(receiver, Looper.myLooper()));
    return ptr;
  }

  @Implementation
  protected static long nativeInit(
      WeakReference receiver, MessageQueue queue, int vsyncSource) {
    if (onMainThread()) return ShadowDisplayEventReceiver.nativeInit(receiver, queue, vsyncSource);
    return ownInit(receiver);
  }

  @Implementation
  protected static long nativeInit(
      WeakReference receiver, MessageQueue queue) {
    if (onMainThread()) return ShadowDisplayEventReceiver.nativeInit(receiver, queue);
    return ownInit(receiver);
  }

  @Implementation
  protected static long nativeInit(
      WeakReference receiver,
      MessageQueue queue,
      int vsyncSource,
      int eventRegistration) {
    if (onMainThread()) {
      return ShadowDisplayEventReceiver.nativeInit(receiver, queue, vsyncSource, eventRegistration);
    }
    return ownInit(receiver);
  }

  @Implementation
  protected static long nativeInit(
      WeakReference receiver,
      WeakReference vsyncEventData,
      MessageQueue queue,
      int vsyncSource,
      int eventRegistration,
      long layerHandle) {
    if (onMainThread()) {
      return ShadowDisplayEventReceiver.nativeInit(
          receiver, vsyncEventData, queue, vsyncSource, eventRegistration, layerHandle);
    }
    return ownInit(receiver);
  }

  @Implementation
  protected static void nativeDispose(long receiverPtr) {
    OwnReceiver receiver = own.remove(receiverPtr);
    if (receiver != null) receiver.dispose();
    else if (receiverPtr < FIRST) ShadowDisplayEventReceiver.nativeDispose(receiverPtr);
  }

  @Implementation
  protected static void nativeScheduleVsync(long receiverPtr) {
    OwnReceiver receiver = own.get(receiverPtr);
    if (receiver != null) receiver.schedule();
    else if (receiverPtr < FIRST) ShadowDisplayEventReceiver.nativeScheduleVsync(receiverPtr);
  }

  @Implementation
  protected static Object nativeGetLatestVsyncEventData(long receiverPtr) {
    OwnReceiver receiver = own.get(receiverPtr);
    if (receiver != null) return receiver.latest();
    return ShadowDisplayEventReceiver.nativeGetLatestVsyncEventData(receiverPtr);
  }
}

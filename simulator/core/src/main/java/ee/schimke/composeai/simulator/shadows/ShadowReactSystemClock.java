package ee.schimke.composeai.simulator.shadows;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSystem;

/**
 * React Native's clock ({@code com.facebook.react.common.SystemClock}), whose {@code nanoTime} is
 * the device's monotonic clock, the one {@code Choreographer} times its frames by. React Native's
 * timers are due at {@code nanoTime()} plus their delay, and fire on the first frame at or after
 * that time. Left to the host's {@code System.nanoTime()} (React Native's classes are not
 * instrumented), a timer was due hours of host uptime past Robolectric's frame clock, and no timer
 * with a delay ever fired: Joplin waited forever on a 100 ms interval. Added to the shadow map by
 * name, by {@code SimulatorSandbox}.
 */
@Implements(className = ShadowReactSystemClock.SYSTEM_CLOCK, isInAndroidSdk = false)
public class ShadowReactSystemClock {

  public static final String SYSTEM_CLOCK = "com.facebook.react.common.SystemClock";

  /** Public: the clock is a Kotlin {@code object}, whose one instance Robolectric shadows. */
  public ShadowReactSystemClock() {}

  @Implementation
  protected static long nanoTime() {
    return ShadowSystem.nanoTime();
  }
}

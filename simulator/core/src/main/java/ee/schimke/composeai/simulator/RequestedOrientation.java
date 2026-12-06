package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Where an activity's orientation request reaches the display, so it turns as a device's does
 * ({@link DeviceDisplay#requestedOrientationChanged}): the activity shadow's {@code
 * setRequestedOrientation}, and every resume. Kept apart from {@link DeviceDisplay} so that class
 * loads without the framework's lifecycle types.
 */
public final class RequestedOrientation {
  private RequestedOrientation() {}

  /** The applications whose activities' resumes are followed. */
  private static final Set<Application> following =
      Collections.newSetFromMap(new WeakHashMap<>());

  public static void changed(Activity activity) {
    DeviceDisplay.requestedOrientationChanged(activity);
  }

  /** Follows the resumes of [app]'s activities, once per application. */
  static synchronized void followResumes(Application app) {
    if (!following.add(app)) return;
    app.registerActivityLifecycleCallbacks(
        new Application.ActivityLifecycleCallbacks() {
          @Override
          public void onActivityResumed(Activity activity) {
            changed(activity);
          }

          @Override
          public void onActivityCreated(Activity a, Bundle b) {}

          @Override
          public void onActivityStarted(Activity a) {}

          @Override
          public void onActivityPaused(Activity a) {}

          @Override
          public void onActivityStopped(Activity a) {}

          @Override
          public void onActivitySaveInstanceState(Activity a, Bundle b) {}

          @Override
          public void onActivityDestroyed(Activity a) {}
        });
  }
}

package ee.schimke.composeai.simulator.leaks;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/** Hands {@link LeakDetector} each activity the app destroys, as LeakCanary's watcher does. */
final class DestroyedActivities implements Application.ActivityLifecycleCallbacks {

  static void register(Application app) {
    app.registerActivityLifecycleCallbacks(new DestroyedActivities());
  }

  @Override
  public void onActivityDestroyed(Activity activity) {
    LeakDetector.watch(activity, "Activity received Activity#onDestroy() callback");
  }

  @Override
  public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

  @Override
  public void onActivityStarted(Activity activity) {}

  @Override
  public void onActivityResumed(Activity activity) {}

  @Override
  public void onActivityPaused(Activity activity) {}

  @Override
  public void onActivityStopped(Activity activity) {}

  @Override
  public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
}

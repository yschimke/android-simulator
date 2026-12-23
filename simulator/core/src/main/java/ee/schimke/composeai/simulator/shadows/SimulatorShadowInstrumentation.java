package ee.schimke.composeai.simulator.shadows;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.Instrumentation.ActivityResult;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Display;
import ee.schimke.composeai.simulator.DevicePeers;
import ee.schimke.composeai.simulator.HelperInstrumentations;
import ee.schimke.composeai.simulator.TestRunnerApplication;
import java.util.concurrent.Executor;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowInstrumentation;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code Instrumentation} shadow, launching on the caller's display. On a device an
 * activity started without a launch display goes on the display of the activity that started it,
 * so in-app navigation on a secondary display stays there; Robolectric records the start with no
 * display, and {@link Navigator} would put it on the default display. Here the caller's display is
 * written into the start's options, as {@code ActivityOptions.setLaunchDisplayId} would, unless
 * the caller named one. Also notifies {@link TestRunnerApplication} when a custom test runner calls
 * static {@code Instrumentation.newApplication(Class, Context)}, and refuses a start of another of
 * the device's apps' activities that is not exported to it ({@link DevicePeers}). A {@code
 * bindService} that nothing on the device serves returns false, as on a device ({@link
 * #nothingServes}). Added to the shadow map by name, by {@link SimulatorSandbox}.
 */
@Implements(className = "android.app.Instrumentation")
public class SimulatorShadowInstrumentation extends ShadowInstrumentation {

  /** {@code ActivityOptions.KEY_LAUNCH_DISPLAY_ID}, hidden. */
  static final String LAUNCH_DISPLAY_ID = "android.activity.launchDisplayId";

  @Implementation
  protected static Application newApplication(Class<?> clazz, Context context)
      throws InstantiationException, IllegalAccessException, ClassNotFoundException {
    TestRunnerApplication.recordApplicationClass(clazz);
    return Shadow.directlyOn(
        Instrumentation.class,
        "newApplication",
        ClassParameter.from(Class.class, clazz),
        ClassParameter.from(Context.class, context));
  }

  /**
   * The {@code UiAutomation} of a test, or of a helper beside the app. Connecting it turns
   * accessibility on, as the system server does on a device ({@link
   * SimulatorShadowAccessibilityManager}); the simulator's own connection at boot, before the tests
   * start, does not.
   */
  @Implementation
  @Override
  protected android.app.UiAutomation getUiAutomation(int flags) {
    android.app.UiAutomation ui = super.getUiAutomation(flags);
    Application app = ee.schimke.composeai.simulator.InstrumentationRun.testsRunning();
    if (app == null && HelperInstrumentations.isHelper(realObject)) {
      app = RuntimeEnvironment.getApplication();
    }
    if (app != null) SimulatorShadowAccessibilityManager.uiAutomationConnected(app);
    return ui;
  }

  /** A helper's run has threads of its own ({@link HelperInstrumentations}). */
  @Implementation
  protected void start() {
    if (HelperInstrumentations.start(realObject)) return;
    Shadow.directlyOn(realObject, Instrumentation.class, "start");
  }

  /** The end of a helper's run, reported to whoever started it ({@link HelperInstrumentations}). */
  @Implementation
  protected void finish(int resultCode, Bundle results) {
    if (HelperInstrumentations.finish(realObject, resultCode, results)) return;
    Shadow.directlyOn(
        realObject,
        Instrumentation.class,
        "finish",
        ClassParameter.from(int.class, resultCode),
        ClassParameter.from(Bundle.class, results));
  }

  @Implementation
  @Override
  protected ActivityResult execStartActivity(
      Context who,
      IBinder contextThread,
      IBinder token,
      Activity target,
      Intent intent,
      int requestCode,
      Bundle options) {
    DevicePeers.checkActivityStart(who, intent);
    return super.execStartActivity(
        who, contextThread, token, target, intent, requestCode, onCallersDisplay(who, options));
  }

  @Implementation
  @Override
  protected ActivityResult execStartActivity(
      Context who,
      IBinder contextThread,
      IBinder token,
      String target,
      Intent intent,
      int requestCode,
      Bundle options) {
    DevicePeers.checkActivityStart(who, intent);
    return super.execStartActivity(
        who, contextThread, token, target, intent, requestCode, onCallersDisplay(who, options));
  }

  /**
   * Robolectric answers a bind that nothing registered a binder for with a connection to no
   * component: {@code onServiceConnected(null, null)}, which no device ever delivers and which apps
   * written in Kotlin fail on at once (a non-null {@code ComponentName} parameter). Element X binds
   * Element Classic's service, another app, to offer migrating its session. Where neither a binder
   * is registered for the intent nor any installed package declares a service for it, the bind
   * fails as on a device: {@code bindService} returns false and the connection is never called.
   * ({@link SimulatorShadowContextImpl} has already given the simulator's own services and
   * stand-ins their chance to register.)
   */
  @Override
  protected boolean bindService(Intent intent, ServiceConnection connection, int flags) {
    if (nothingServes(intent)) return false;
    return super.bindService(intent, connection, flags);
  }

  @Override
  protected boolean bindService(
      Intent intent, int flags, Executor executor, ServiceConnection connection) {
    if (nothingServes(intent)) return false;
    return super.bindService(intent, flags, executor, connection);
  }

  private boolean nothingServes(Intent intent) {
    if (intent == null) return false;
    ServiceConnectionDataWrapper data = getServiceConnectionDataWrapper(intent);
    if (data != null && (data.componentNameForBindService != null || data.binderForBindService != null)) {
      return false;
    }
    Application app = RuntimeEnvironment.getApplication();
    if (app == null) return false;
    try {
      return app.getPackageManager().resolveService(intent, 0) == null
          && app.getPackageManager().queryIntentServices(intent, 0).isEmpty();
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** [options], launching on [who]'s display when that is a secondary one and none is named. */
  static Bundle onCallersDisplay(Context who, Bundle options) {
    if (who == null) return options;
    if (options != null && options.getInt(LAUNCH_DISPLAY_ID, Display.INVALID_DISPLAY) >= 0) {
      return options;
    }
    int display;
    try {
      Display d = who.getDisplay();
      display = d == null ? Display.DEFAULT_DISPLAY : d.getDisplayId();
    } catch (UnsupportedOperationException e) {
      // A context with no display (the application's) starts on the default display.
      return options;
    }
    if (display == Display.DEFAULT_DISPLAY) return options;
    Bundle on = options == null ? new Bundle() : new Bundle(options);
    on.putInt(LAUNCH_DISPLAY_ID, display);
    return on;
  }
}

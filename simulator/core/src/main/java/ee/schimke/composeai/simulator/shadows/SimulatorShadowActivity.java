package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.Navigator;
import android.os.Handler;
import android.os.Looper;
import org.robolectric.annotation.Implementation;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowActivity;

/**
 * Robolectric's {@code Activity} shadow, with {@code recreate()} carried out by {@link Navigator}
 * as the simulator's {@code recreate} command does. Robolectric's own goes through {@code
 * ActivityController.recreate()}, which asks for window focus before the new window is attached and
 * fails on an activity the simulator's navigation started (an app switching theme, or a test's
 * {@code ActivityScenario.recreate()}). As on a device, the re-creation is posted, not run in the
 * call. Added to the shadow map by name, by {@link SimulatorSandbox}.
 */
@Implements(className = "android.app.Activity")
public class SimulatorShadowActivity extends ShadowActivity {

  @Implementation
  @Override
  protected void recreate() {
    Navigator navigator = Navigator.current();
    if (navigator == null) {
      super.recreate();
      return;
    }
    android.app.Activity activity = realActivity;
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              if (!navigator.recreate(activity)) {
                System.err.println("recreate: " + activity + " is not on the back stack");
              }
            });
  }

  @Implementation
  @Override
  public void startIntentSenderForResult(
      android.content.IntentSender intent,
      int requestCode,
      android.content.Intent fillInIntent,
      int flagsMask,
      int flagsValues,
      int extraFlags,
      android.os.Bundle options)
      throws android.content.IntentSender.SendIntentException {
    super.startIntentSenderForResult(
        intent, requestCode, fillInIntent, flagsMask, flagsValues, extraFlags, options);
    Navigator navigator = Navigator.current();
    if (navigator != null && intent != null) {
      navigator.handleIntentSender(intent, requestCode, realActivity);
    }
  }

  /**
   * {@code createPendingResult}, which Robolectric leaves to an {@code ActivityManager} that answers
   * null: a PendingIntent that, sent by this app or another, delivers its result to this activity's
   * {@code onActivityResult} ({@link ee.schimke.composeai.simulator.PendingIntentTokens}).
   */
  @Implementation
  protected android.app.PendingIntent createPendingResult(
      int requestCode, android.content.Intent data, int flags) {
    return ee.schimke.composeai.simulator.PendingIntentTokens.createPendingResult(
        realActivity, requestCode, data, flags);
  }

  public static final String PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY =
      "android.window.PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY";

  /**
   * Android 16 (API 36) ignores fixed orientation restrictions on large screens ({@code sw>=600dp})
   * for apps targeting API 36+, except for {@code CATEGORY_GAME} or (on targetSdk 36 only) when
   * {@code PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY=true} is declared. Android 17 (API 37,
   * targetSdk 37+) removes the opt-out.
   */
  /**
   * Whether the app has asked for an orientation; until it does, the manifest's {@code
   * screenOrientation} is the request, which Robolectric leaves out.
   */
  private boolean orientationRequested;

  @Implementation
  @Override
  protected void setRequestedOrientation(int requestedOrientation) {
    if (isFixedOrientation(requestedOrientation) && shouldIgnoreOrientationRestriction(realActivity)) {
      return;
    }
    orientationRequested = true;
    carriedOrientation = -2;
    super.setRequestedOrientation(requestedOrientation);
    ee.schimke.composeai.simulator.RequestedOrientation.changed(realActivity);
  }

  @Implementation
  @Override
  protected int getRequestedOrientation() {
    int current = super.getRequestedOrientation();
    if (carriedOrientation != -2) current = carriedOrientation;
    if (!orientationRequested && realActivity.getParent() == null) {
      android.content.pm.ActivityInfo info = manifestInfo(realActivity);
      if (info != null) current = info.screenOrientation;
    }
    if (isFixedOrientation(current) && shouldIgnoreOrientationRestriction(realActivity)) {
      return android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    }
    return current;
  }

  public static boolean isFixedOrientation(int orientation) {
    switch (orientation) {
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED:
        return true;
      default:
        return false;
    }
  }

  public static boolean shouldIgnoreOrientation(
      int sdk, int targetSdk, int smallestWidthDp, int appCategory, boolean optOutProperty) {
    if (sdk < 36 || targetSdk < 36) return false;
    if (smallestWidthDp < 600) return false;
    if (appCategory == android.content.pm.ApplicationInfo.CATEGORY_GAME) return false;
    // Temporary opt-out honored on targetSdk 36 (Android 16), ignored at targetSdk 37+ (Android 17).
    if (targetSdk == 36 && optOutProperty) return false;
    return true;
  }

  private static boolean shouldIgnoreOrientationRestriction(android.app.Activity activity) {
    if (activity == null || android.os.Build.VERSION.SDK_INT < 36) return false;
    android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
    int targetSdk =
        app != null
            ? ee.schimke.composeai.simulator.Permissions.targetSdk(app)
            : activity.getApplicationInfo().targetSdkVersion;
    int swDp = activity.getResources().getConfiguration().smallestScreenWidthDp;
    int category = activity.getApplicationInfo().category;
    boolean optOut = hasRestrictedResizabilityOptOut(activity);
    return shouldIgnoreOrientation(android.os.Build.VERSION.SDK_INT, targetSdk, swDp, category, optOut);
  }

  /**
   * A relaunch (a configuration change the activity does not handle, {@code recreate()}) keeps
   * what the app asked for with {@code setRequestedOrientation}, as the activity record does on a
   * device: [to], the new instance, reports [from]'s request, not the manifest's.
   */
  public static void carryRequestedOrientation(
      android.app.Activity from, android.app.Activity to) {
    if (!(Shadow.extract(from) instanceof SimulatorShadowActivity old)
        || !(Shadow.extract(to) instanceof SimulatorShadowActivity fresh)
        || !old.orientationRequested) {
      return;
    }
    fresh.orientationRequested = true;
    fresh.carriedOrientation = old.getRequestedOrientation();
  }

  /** The request a relaunch carried over ({@link #carryRequestedOrientation}), or -2 for none. */
  private int carriedOrientation = -2;

  /** [activity]'s manifest entry, or null where the package manager has none. */
  private static android.content.pm.ActivityInfo manifestInfo(android.app.Activity activity) {
    try {
      return activity.getPackageManager().getActivityInfo(activity.getComponentName(), 0);
    } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
      return null;
    }
  }

  private static boolean hasRestrictedResizabilityOptOut(android.app.Activity activity) {
    android.content.pm.PackageManager pm = activity.getPackageManager();
    try {
      android.content.pm.PackageManager.Property prop =
          pm.getProperty(PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY, activity.getComponentName());
      if (prop != null && prop.isBoolean()) return prop.getBoolean();
    } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException ignored) {
    }
    try {
      android.content.pm.PackageManager.Property prop =
          pm.getProperty(PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY, activity.getPackageName());
      if (prop != null && prop.isBoolean()) return prop.getBoolean();
    } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException ignored) {
    }
    return false;
  }
}

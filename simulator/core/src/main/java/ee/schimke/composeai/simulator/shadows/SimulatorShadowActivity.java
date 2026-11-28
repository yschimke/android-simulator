package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.Navigator;
import android.os.Handler;
import android.os.Looper;
import org.robolectric.annotation.Implementation;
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
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/**
 * Developer options' "Don't keep activities": an activity the user leaves is destroyed, keeping
 * its saved state, and created again from it when it comes back, its result first.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class DontKeepActivitiesTest {

  static final List<String> calls = new ArrayList<>();

  /** Counts taps into its saved state, and asks [Picker] for a result. */
  public static final class Counter extends Activity {
    /** Finishes as it is created again from its state, as one whose saved flow is stale does. */
    static boolean finishWhenRestored;

    int count;
    int lastResult;

    @Override
    protected void onCreate(Bundle saved) {
      super.onCreate(saved);
      if (saved != null) count = saved.getInt("count");
      calls.add("onCreate " + (saved != null));
      if (saved != null && finishWhenRestored) finish();
    }

    @Override
    protected void onStart() {
      super.onStart();
      calls.add("onStart");
    }

    @Override
    protected void onRestoreInstanceState(Bundle saved) {
      super.onRestoreInstanceState(saved);
      calls.add("onRestoreInstanceState");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
      super.onActivityResult(requestCode, resultCode, data);
      lastResult = resultCode;
      calls.add("onActivityResult " + requestCode);
    }

    @Override
    protected void onResume() {
      super.onResume();
      calls.add("onResume");
    }

    @Override
    protected void onNewIntent(Intent intent) {
      super.onNewIntent(intent);
      calls.add("onNewIntent");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
      super.onSaveInstanceState(out);
      out.putInt("count", count);
    }

    @Override
    protected void onDestroy() {
      super.onDestroy();
      calls.add("onDestroy");
    }
  }

  public static final class Picker extends Activity {}

  public static final class Other extends Activity {}

  private Application app;
  private Navigator navigator;
  private Device device;

  private void register(Class<? extends Activity> type) {
    ActivityInfo info = new ActivityInfo();
    info.packageName = app.getPackageName();
    info.name = type.getName();
    info.applicationInfo = app.getApplicationInfo();
    info.exported = true;
    Shadows.shadowOf(app.getPackageManager()).addOrUpdateActivity(info);
  }

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    register(Counter.class);
    register(Picker.class);
    register(Other.class);
    navigator = new Navigator(app, Protocol.create());
    device = new Device(app, navigator, new DeviceDisplay(app, navigator));
    calls.clear();
  }

  @AfterEach
  public void tearDown() {
    Navigator.setDontKeepActivities(false);
    Counter.finishWhenRestored = false;
  }

  @Test
  public void aLeftActivityIsDestroyedAndComesBackFromItsState() throws Exception {
    JSONObject put =
        device.settings(
            new JSONObject()
                .put("namespace", "global")
                .put("key", Settings.Global.ALWAYS_FINISH_ACTIVITIES)
                .put("value", 1));
    assertTrue(put.getString("effect").startsWith("don't keep activities"));
    assertEquals(
        1, Settings.Global.getInt(app.getContentResolver(), Settings.Global.ALWAYS_FINISH_ACTIVITIES));

    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Counter.class)), -1);
    Counter first = (Counter) navigator.top().activity();
    first.count = 5;
    first.startActivityForResult(new Intent().setComponent(new ComponentName(app, Picker.class)), 7);
    navigator.pump();
    assertEquals(Picker.class, navigator.top().activity().getClass());
    assertTrue("left behind, it is destroyed", first.isDestroyed());
    assertFalse(first.isChangingConfigurations());

    calls.clear();
    Activity picker = navigator.top().activity();
    picker.setResult(Activity.RESULT_OK);
    navigator.finishTop(android.view.Display.DEFAULT_DISPLAY);

    Counter back = (Counter) navigator.top().activity();
    assertNotSame(first, back);
    assertEquals(5, back.count);
    assertEquals(Activity.RESULT_OK, back.lastResult);
    assertEquals(
        List.of(
            "onCreate true",
            "onStart",
            "onRestoreInstanceState",
            "onActivityResult 7",
            "onResume"),
        calls);
  }

  @Test
  public void offActivitiesAreKept() throws Exception {
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Counter.class)), -1);
    Counter first = (Counter) navigator.top().activity();
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Picker.class)), -1);
    assertFalse(first.isDestroyed());
    navigator.finishTop(android.view.Display.DEFAULT_DISPLAY);
    assertSame(first, navigator.top().activity());
  }

  @Test
  public void aDiscardedActivityBroughtToTheFrontIsCreatedBeforeItsNewIntent() throws Exception {
    Navigator.setDontKeepActivities(true);
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Counter.class)), -1);
    Counter first = (Counter) navigator.top().activity();
    first.count = 3;
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Picker.class)), -1);
    assertTrue(first.isDestroyed());

    calls.clear();
    navigator.startActivity(
        new Intent()
            .setComponent(new ComponentName(app, Counter.class))
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        -1);

    Counter back = (Counter) navigator.top().activity();
    assertNotSame(first, back);
    assertFalse(back.isDestroyed());
    assertEquals(3, back.count);
    assertEquals(
        List.of("onCreate true", "onStart", "onRestoreInstanceState", "onNewIntent", "onResume"),
        calls);
  }

  @Test
  public void aRevivedActivityKeepsWhoStartedItForAResult() throws Exception {
    Navigator.setDontKeepActivities(true);
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Counter.class)), -1);
    Counter counter = (Counter) navigator.top().activity();
    counter.startActivityForResult(new Intent().setComponent(new ComponentName(app, Picker.class)), 7);
    navigator.pump();
    Activity picker = navigator.top().activity();
    ComponentName caller = new ComponentName(app, Counter.class);
    assertEquals(caller, picker.getCallingActivity());
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Other.class)), -1);
    assertTrue(picker.isDestroyed());

    navigator.finishTop(android.view.Display.DEFAULT_DISPLAY);

    Activity revived = navigator.top().activity();
    assertNotSame(picker, revived);
    assertEquals(Picker.class, revived.getClass());
    assertEquals(caller, revived.getCallingActivity());
    assertEquals(app.getPackageName(), revived.getCallingPackage());
  }

  @Test
  public void aRevivedActivityThatFinishesInOnCreateGoesNoFurther() throws Exception {
    Navigator.setDontKeepActivities(true);
    Counter.finishWhenRestored = true;
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Picker.class)), -1);
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Counter.class)), -1);
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Other.class)), -1);

    calls.clear();
    navigator.finishTop(android.view.Display.DEFAULT_DISPLAY);

    assertEquals(List.of("onCreate true", "onDestroy"), calls);
    Activity top = navigator.top().activity();
    assertEquals(Picker.class, top.getClass());
    assertFalse(top.isFinishing());
    assertFalse(top.isDestroyed());
  }

  @Test
  public void anActivityCoveredByAnotherAppIsDestroyedButNotOneTheScreenSleepsOver()
      throws Exception {
    Navigator.setDontKeepActivities(true);
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Counter.class)), -1);
    Counter first = (Counter) navigator.top().activity();
    first.count = 4;

    // The screen sleeps: stopped, kept.
    Navigator.Entry slept = navigator.screenOff();
    assertFalse(first.isDestroyed());
    navigator.screenOn(slept);
    assertSame(first, navigator.top().activity());

    // A browser covers it: destroyed, and created again from its state when it comes back.
    Navigator.Entry covered = navigator.coveredByAnotherApp();
    assertTrue(first.isDestroyed());
    navigator.screenOn(covered);
    Counter back = (Counter) navigator.top().activity();
    assertNotSame(first, back);
    assertEquals(4, back.count);
    assertFalse(back.isDestroyed());
  }

  @Test
  public void aResultFromAnotherAppReachesTheActivityCreatedAgain() throws Exception {
    Navigator.setDontKeepActivities(true);
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Counter.class)), -1);
    Counter first = (Counter) navigator.top().activity();
    first.count = 2;
    Navigator.Entry covered = navigator.coveredByAnotherApp();
    assertTrue(first.isDestroyed());

    calls.clear();
    navigator.deliverResult(first, 9, Activity.RESULT_OK, null);
    navigator.screenOn(covered);

    Counter back = (Counter) navigator.top().activity();
    assertNotSame(first, back);
    assertEquals(Activity.RESULT_OK, back.lastResult);
    assertEquals(2, back.count);
    assertEquals(
        List.of(
            "onCreate true",
            "onStart",
            "onRestoreInstanceState",
            "onActivityResult 9",
            "onResume"),
        calls);
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/** A task's root intent is the one it started with, whatever its activity does to its own. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class TaskRootIntentTest {

  /** Reads its intent and clears it, as Loop Habit Tracker's list does. */
  public static final class Consumer extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
      super.onCreate(savedInstanceState);
      setIntent(null);
    }
  }

  public static final class Editor extends Activity {}

  private static void register(Application app, Class<? extends Activity> type) {
    ActivityInfo info = new ActivityInfo();
    info.packageName = app.getPackageName();
    info.name = type.getName();
    info.applicationInfo = app.getApplicationInfo();
    info.exported = true;
    Shadows.shadowOf(app.getPackageManager())
        .addOrUpdateActivity(info);
  }

  @Test
  public void startingOverARootThatClearedItsIntentStartsTheActivity() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    register(app, Consumer.class);
    register(app, Editor.class);
    Navigator navigator = new Navigator(app, Protocol.create());
    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Consumer.class)), -1);

    navigator.startActivity(new Intent().setComponent(new ComponentName(app, Editor.class)), -1);

    assertEquals(Editor.class, navigator.top().activity().getClass());
  }
}

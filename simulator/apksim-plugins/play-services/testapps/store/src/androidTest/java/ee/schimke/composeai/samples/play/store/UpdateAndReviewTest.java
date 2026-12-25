package ee.schimke.composeai.samples.play.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.play.core.install.model.AppUpdateType;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** In-app updates and reviews without a screen; needs --start-activities, as BillingTest. */
@RunWith(AndroidJUnit4.class)
public class UpdateAndReviewTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  private static final String FOUND = "update 2 version=5 status=0 staleness=null priority=0 flexible=true immediate=true";
  private MainActivity activity;

  @Before
  public void launch() throws Exception {
    activity = (MainActivity) IN.startActivitySync(
        new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    next();  // billing is connected
  }

  private String next() throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && activity.result == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertNotNull("no answer", activity.result);
    return activity.result;
  }

  private String after(Runnable action) throws InterruptedException {
    IN.runOnMainSync(action);
    return next();
  }

  private static String shell(String command) throws IOException {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand(command))) {
      return new String(in.readAllBytes()).trim();
    }
  }

  private void until(String line) throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && !line.equals(activity.result); i++) never.await(10, TimeUnit.MILLISECONDS);
    assertEquals(line, activity.result);
  }

  @Test
  public void anUpdateIsFound() throws Exception {
    assertEquals("update 1 version=0 status=0 staleness=null priority=0 flexible=false immediate=false", after(activity::lookForUpdate));
    assertEquals("ok", shell("apksim update available 5 priority=4 staleness=9 immediate"));
    assertEquals("update 2 version=5 status=0 staleness=9 priority=4 flexible=false immediate=true", after(activity::lookForUpdate));
    assertEquals("not started", after(() -> activity.updateForResult(AppUpdateType.FLEXIBLE)));
    assertEquals("ok", shell("apksim update none"));
    assertEquals("update 1 version=0 status=0 staleness=null priority=0 flexible=false immediate=false", after(activity::lookForUpdate));
  }

  @Test
  public void anUpdateIsDownloadedMeanwhile() throws Exception {
    assertEquals("ok", shell("apksim update available 5 size=100"));
    assertEquals(FOUND, after(activity::lookForUpdate));
    after(() -> activity.updateForResult(AppUpdateType.FLEXIBLE));
    until("install 11");
    assertEquals(List.of("1 0/100", "2 50/100", "11 100/100"), activity.installs);
    assertEquals("update 3 version=5 status=11 staleness=null priority=0 flexible=true immediate=true", after(activity::lookForUpdate));
    after(activity::completeUpdate);
    until("install 4");
    assertEquals("update 1 version=0 status=0 staleness=null priority=0 flexible=false immediate=false", after(activity::lookForUpdate));
  }

  @Test
  public void aDownloadFails() throws Exception {
    assertEquals("ok", shell("apksim update available 5"));
    assertEquals("ok", shell("apksim update download hold"));
    after(activity::lookForUpdate);
    after(() -> activity.update(AppUpdateType.FLEXIBLE));
    until("flow -1");
    activity.result = null;
    assertEquals("ok", shell("apksim update status downloading 10"));
    assertEquals("install 2", next());
    assertEquals("not completed -7", after(activity::completeUpdate).split(":")[0]);
    activity.result = null;
    assertEquals("ok", shell("apksim update status failed"));
    assertEquals("install 5", next());
    assertEquals(FOUND, after(activity::lookForUpdate));
    after(() -> activity.update(AppUpdateType.FLEXIBLE));
    until("flow -1");
    assertEquals("ok", shell("apksim update download auto"));
    until("install 11");
  }

  @Test
  public void anUpdateAtOnce() throws Exception {
    assertEquals("ok", shell("apksim update available 5"));
    for (String[] how : new String[][] {{"cancel", "0"}, {"fail", "1"}, {"accept", "-1"}}) {
      assertEquals("ok", shell("apksim update flow " + how[0]));
      assertEquals(FOUND, after(activity::lookForUpdate));
      assertEquals("result " + how[1], after(() -> activity.updateForResult(AppUpdateType.IMMEDIATE)));
    }
    assertEquals(List.of(), activity.installs);
    after(activity::lookForUpdate);
    assertEquals("not started", after(() -> activity.updateForResult(AppUpdateType.IMMEDIATE)));
  }

  @Test
  public void aReviewIsAskedFor() throws Exception {
    assertEquals("reviewed", after(activity::review));
    assertEquals("flow=done requested=1 launched=1 submitted=0", shell("apksim review"));
    assertEquals("ok", shell("apksim review flow quota"));
    assertEquals("reviewed", after(activity::review));
    assertEquals("flow=quota requested=2 launched=1 submitted=0", shell("apksim review"));
  }
}

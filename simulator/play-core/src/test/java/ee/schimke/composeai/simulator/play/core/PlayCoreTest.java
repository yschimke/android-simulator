package ee.schimke.composeai.simulator.play.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.google.android.gms.tasks.Task;
import com.google.android.play.core.appupdate.AppUpdateInfo;
import com.google.android.play.core.appupdate.AppUpdateManager;
import com.google.android.play.core.install.InstallState;
import com.google.android.play.core.review.ReviewInfo;
import com.google.android.play.core.review.ReviewManager;
import ee.schimke.composeai.simulator.PlayServices;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class PlayCoreTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private PlayCore playCore;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    playCore = PlayCore.installForTest(queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    PlayCore.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  public interface TestInstallListener {
    void onStateUpdate(InstallState state);
  }

  @Test
  public void appUpdateFlexibleFlowNotifiesListenersAndCompletes() throws Exception {
    AppUpdateManager manager = (AppUpdateManager) playCore.createAppUpdateManager(loader);
    assertNotNull(manager);

    playCore.command(
        new JSONObject()
            .put("updateAvailable", true)
            .put("availableVersionCode", 42)
            .put("stalenessDays", 5)
            .put("priority", 4));
    assertEquals(PlayCore.UPDATE_AVAILABLE, playCore.updateAvailability());
    assertEquals(42, playCore.availableVersionCode());
    assertEquals(Integer.valueOf(5), playCore.stalenessDays());
    assertTrue(playCore.isUpdateTypeAllowed(PlayCore.APP_UPDATE_TYPE_FLEXIBLE));

    Task<AppUpdateInfo> infoTask = manager.getAppUpdateInfo();
    assertFalse(infoTask.isComplete());
    drain();
    assertTrue(infoTask.isSuccessful());
    assertNotNull(infoTask.getResult());

    List<Integer> observedStatuses = new ArrayList<>();
    TestInstallListener listener = state -> observedStatuses.add(state.installStatus());
    manager.registerListener(listener);

    boolean started =
        manager.startUpdateFlowForResult(
            infoTask.getResult(),
            PlayCore.APP_UPDATE_TYPE_FLEXIBLE,
            (android.app.Activity) null,
            700);
    assertTrue(started);
    drain();
    assertEquals(PlayCore.INSTALL_STATUS_DOWNLOADED, playCore.installStatus());
    assertTrue(observedStatuses.contains(PlayCore.INSTALL_STATUS_DOWNLOADING));
    assertTrue(observedStatuses.contains(PlayCore.INSTALL_STATUS_DOWNLOADED));

    Task<Void> complete = manager.completeUpdate();
    drain();
    assertTrue(complete.isSuccessful());
    assertEquals(PlayCore.INSTALL_STATUS_INSTALLED, playCore.installStatus());
    assertEquals(PlayCore.UPDATE_NOT_AVAILABLE, playCore.updateAvailability());
  }

  @Test
  public void reviewManagerRequestsAndLaunchesReviewFlow() throws Exception {
    ReviewManager manager = (ReviewManager) playCore.createReviewManager(loader);
    assertNotNull(manager);

    Task<ReviewInfo> req = manager.requestReviewFlow();
    drain();
    assertTrue(req.isSuccessful());
    assertNotNull(req.getResult());

    Task<Void> launch = manager.launchReviewFlow(null, req.getResult());
    drain();
    assertTrue(launch.isSuccessful());
    assertEquals(1, playCore.reviewPromptCount());

    playCore.command(new JSONObject().put("reviewOutcome", "error"));
    Task<ReviewInfo> failed = manager.requestReviewFlow();
    drain();
    assertFalse(failed.isSuccessful());

    playCore.command(new JSONObject().put("action", "clear"));
    assertEquals(0, playCore.reviewPromptCount());
  }

  @Test
  public void startUpdateFlowForResultWithActivityResultLauncherDispatchesResult()
      throws Exception {
    AppUpdateManager manager = (AppUpdateManager) playCore.createAppUpdateManager(loader);
    playCore.command(new JSONObject().put("updateAvailable", true));

    Task<AppUpdateInfo> infoTask = manager.getAppUpdateInfo();
    drain();
    assertTrue(infoTask.isSuccessful());

    List<Integer> deliveredResults = new ArrayList<>();
    androidx.activity.result.ActivityResultRegistry registry =
        new androidx.activity.result.ActivityResultRegistry();
    androidx.activity.result.ActivityResultLauncher<Object> launcher =
        registry.register("update_key", 901, deliveredResults::add);

    assertTrue(manager.startUpdateFlowForResult(infoTask.getResult(), launcher, null));
    drain();
    assertEquals(List.of(android.app.Activity.RESULT_OK), deliveredResults);

    playCore.command(new JSONObject().put("updateFlowOutcome", "canceled"));
    assertTrue(manager.startUpdateFlowForResult(infoTask.getResult(), launcher, null));
    drain();
    assertEquals(
        List.of(android.app.Activity.RESULT_OK, android.app.Activity.RESULT_CANCELED),
        deliveredResults);
  }

  @Test
  public void startUpdateFlowRejectsDisallowedUpdateType() throws Exception {
    AppUpdateManager manager = (AppUpdateManager) playCore.createAppUpdateManager(loader);
    Task<AppUpdateInfo> infoTask = manager.getAppUpdateInfo();
    drain();

    // No update available -> startUpdateFlow must fail without mutating installStatus.
    Task<Integer> disallowed = manager.startUpdateFlow(infoTask.getResult(), null, null);
    drain();
    assertFalse(disallowed.isSuccessful());
    assertEquals(PlayCore.INSTALL_STATUS_UNKNOWN, playCore.installStatus());

    // Update available, but flexible disallowed.
    playCore.command(new JSONObject().put("updateAvailable", true).put("allowFlexible", false));
    Task<Integer> disallowedFlexible = manager.startUpdateFlow(infoTask.getResult(), null, null);
    drain();
    assertFalse(disallowedFlexible.isSuccessful());
    assertEquals(PlayCore.INSTALL_STATUS_UNKNOWN, playCore.installStatus());
  }

  @Test
  public void startUpdateFlowForResultInvokesIntentSenderStarter() throws Exception {
    AppUpdateManager manager = (AppUpdateManager) playCore.createAppUpdateManager(loader);
    playCore.command(new JSONObject().put("updateAvailable", true));
    Task<AppUpdateInfo> infoTask = manager.getAppUpdateInfo();
    drain();

    int[] capturedRequestCode = {-1};
    com.google.android.play.core.common.IntentSenderForResultStarter starter =
        (intent, requestCode, fillInIntent, flagsMask, flagsValues, extraFlags, options) ->
            capturedRequestCode[0] = requestCode;

    assertTrue(
        manager.startUpdateFlowForResult(
            infoTask.getResult(), PlayCore.APP_UPDATE_TYPE_FLEXIBLE, starter, 777));
    drain();
    assertEquals(777, capturedRequestCode[0]);
  }

  @Test
  public void completeUpdateRequiresDownloadedState() throws Exception {
    AppUpdateManager manager = (AppUpdateManager) playCore.createAppUpdateManager(loader);
    playCore.command(new JSONObject().put("updateAvailable", true));

    Task<Void> premature = manager.completeUpdate();
    drain();
    assertFalse(premature.isSuccessful());
    assertEquals(PlayCore.INSTALL_STATUS_UNKNOWN, playCore.installStatus());
    assertEquals(PlayCore.UPDATE_AVAILABLE, playCore.updateAvailability());
  }
}

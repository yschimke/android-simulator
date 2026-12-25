package ee.schimke.composeai.samples.play.location;

import static ee.schimke.composeai.samples.play.location.Device.await;
import static ee.schimke.composeai.samples.play.location.Device.location;
import static ee.schimke.composeai.samples.play.location.Device.move;
import static ee.schimke.composeai.samples.play.location.Device.next;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.Manifest;
import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.location.ActivityRecognition;
import com.google.android.gms.location.ActivityRecognitionClient;
import com.google.android.gms.location.ActivityRecognitionResult;
import com.google.android.gms.location.ActivityTransition;
import com.google.android.gms.location.ActivityTransitionRequest;
import com.google.android.gms.location.ActivityTransitionResult;
import com.google.android.gms.location.DetectedActivity;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** ActivityRecognitionClient, on a device that is moved along {@code apksim location}'s routes. */
@RunWith(AndroidJUnit4.class)
public final class ActivityRecognitionTest {
  private final ActivityRecognitionClient client =
      ActivityRecognition.getClient(InstrumentationRegistry.getInstrumentation().getTargetContext());
  private final Device.Inbox inbox = new Device.Inbox("ee.schimke.composeai.samples.play.location.ACTIVITY");

  @Before
  public void start() throws Exception {
    move("48.8584", "2.2945");
  }

  @After
  public void stop() {
    inbox.close();
  }

  private void assertDoing(int activity) throws Exception {
    Intent got = null;
    for (int i = 0; i < 4; i++) {  // passing over those from before a change
      got = next(inbox.sent, 5000);
      assertNotNull("no result", got);
      if (ActivityRecognitionResult.extractResult(got).getMostProbableActivity().getType() == activity) return;
    }
    assertEquals(activity, ActivityRecognitionResult.extractResult(got).getMostProbableActivity().getType());
  }

  @Test
  public void theActivityFollowsTheSpeed() throws Exception {
    await(client.requestActivityUpdates(1000, inbox.intent));
    assertDoing(DetectedActivity.STILL);
    location("walk");
    assertDoing(DetectedActivity.WALKING);
    location("run");
    assertDoing(DetectedActivity.RUNNING);
    location("bike");
    assertDoing(DetectedActivity.ON_BICYCLE);
    location("drive");
    assertDoing(DetectedActivity.IN_VEHICLE);
    await(client.removeActivityUpdates(inbox.intent));
    inbox.sent.clear();
    assertNull(next(inbox.sent, 1500));
  }

  @Test
  public void thePermissionIsNeeded() throws Exception {
    Device.revoke(Manifest.permission.ACTIVITY_RECOGNITION);
    try {
      await(client.requestActivityUpdates(1000, inbox.intent));
      fail("asked without the permission");
    } catch (SecurityException expected) {
      assertTrue(inbox.sent.isEmpty());
    }
  }

  @Test
  public void nothingIsToldOnceThePermissionIsGone() throws Exception {
    await(client.requestActivityUpdates(1000, inbox.intent));
    assertDoing(DetectedActivity.STILL);
    Device.revoke(Manifest.permission.ACTIVITY_RECOGNITION);
    inbox.sent.clear();
    location("walk");
    assertNull(next(inbox.sent, 2500));
  }

  @Test
  public void theCommandSaysWhatIsDone() throws Exception {
    await(client.requestActivityUpdates(1000, inbox.intent));
    assertDoing(DetectedActivity.STILL);
    assertEquals("ok", Device.shell("apksim gms-location activity walking 60"));
    assertDoing(DetectedActivity.WALKING);
    ActivityRecognitionResult walking = ActivityRecognitionResult.extractResult(next(inbox.sent, 5000));
    assertEquals(60, walking.getActivityConfidence(DetectedActivity.WALKING));
    assertEquals(60, walking.getActivityConfidence(DetectedActivity.ON_FOOT));
    location("drive");  // the command goes before the speed
    String state = Device.shell("apksim gms-location");
    assertTrue(state, state.contains("activity=walking confidence=60 from=command activity-updates=1 transitions=0"));
    assertEquals("ok", Device.shell("apksim gms-location activity auto"));
    assertDoing(DetectedActivity.IN_VEHICLE);
    assertTrue(Device.shell("apksim gms-location activity flying").startsWith("usage: "));
    assertTrue(Device.shell("apksim gms-location activity still 101").startsWith("error: "));
  }

  /** Without a location no fix comes either: the app is told all the same. */
  @Test
  public void theCommandNeedsNoLocation() throws Exception {
    location("none");
    await(client.requestActivityUpdates(1000, inbox.intent));
    assertDoing(DetectedActivity.STILL);
    Device.shell("apksim gms-location activity tilting");
    assertDoing(DetectedActivity.TILTING);
  }

  private static ActivityTransition transition(int activity, int type) {
    return new ActivityTransition.Builder().setActivityType(activity).setActivityTransition(type).build();
  }

  private String transitions() throws Exception {
    Intent got = next(inbox.sent, 5000);
    assertNotNull("no transition", got);
    return ActivityTransitionResult.extractResult(got).getTransitionEvents().stream()
        .map(e -> e.getActivityType() + "/" + e.getTransitionType()).collect(Collectors.joining(" "));
  }

  @Test
  public void theTransitionsAskedForAreTold() throws Exception {
    await(client.requestActivityTransitionUpdates(new ActivityTransitionRequest(List.of(
        transition(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_EXIT),
        transition(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER),
        transition(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_EXIT),
        transition(DetectedActivity.ON_FOOT, ActivityTransition.ACTIVITY_TRANSITION_EXIT))), inbox.intent));
    location("walk");
    assertEquals("3/1 7/0", transitions());
    location("run");  // still on foot
    assertEquals("7/1", transitions());
    location("drive");
    assertEquals("2/1", transitions());
    await(client.removeActivityTransitionUpdates(inbox.intent));
    location("walk");
    assertNull(next(inbox.sent, 1500));
  }
}

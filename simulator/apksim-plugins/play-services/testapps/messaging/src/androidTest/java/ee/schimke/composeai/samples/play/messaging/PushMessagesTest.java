package ee.schimke.composeai.samples.play.messaging;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.cloudmessaging.CloudMessaging;
import com.google.android.gms.cloudmessaging.RegisterRequest;
import com.google.android.gms.tasks.Task;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.RemoteMessage;
import java.io.InputStream;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** The unmodified Firebase client's token, and messages from {@code apksim fcm}. */
@RunWith(AndroidJUnit4.class)
public final class PushMessagesTest {
  private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

  @Before
  public void start() {
    MessagingService.MESSAGES.clear();
    MessagingService.TOKENS.clear();
  }

  /** On apksim a wait on a latch lets the main thread work and moves a test run's clock. */
  private static void pause() throws InterruptedException {
    new CountDownLatch(1).await(10, TimeUnit.MILLISECONDS);
  }

  private static <T> T await(Task<T> task) throws Exception {
    long end = SystemClock.uptimeMillis() + 20_000;
    while (!task.isComplete() && SystemClock.uptimeMillis() < end) pause();
    assertTrue("no answer within 20 s", task.isComplete());
    if (task.getException() != null) throw task.getException();
    return task.getResult();
  }

  private static <T> T next(Queue<T> queue, long millis) throws Exception {
    long end = SystemClock.uptimeMillis() + millis;
    while (queue.isEmpty() && SystemClock.uptimeMillis() < end) pause();
    return queue.poll();
  }

  private static String push(String arguments) throws Exception {
    ParcelFileDescriptor out = InstrumentationRegistry.getInstrumentation().getUiAutomation()
        .executeShellCommand("apksim fcm " + arguments);
    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(out)) {
      return new String(in.readAllBytes()).trim();
    }
  }

  @Test
  public void aTokenIsGivenAndAnotherOnceDeleted() throws Exception {
    String token = await(FirebaseMessaging.getInstance().getToken());
    assertTrue(token, token.contains(":APA91b"));
    assertEquals(token, await(FirebaseMessaging.getInstance().getToken()));
    await(FirebaseMessaging.getInstance().deleteToken());
    MessagingService.TOKENS.clear();
    String second = await(FirebaseMessaging.getInstance().getToken());
    assertNotEquals(token, second);
    assertEquals(second, next(MessagingService.TOKENS, 5000));
  }

  @Test
  public void aDataMessageReachesTheService() throws Exception {
    await(FirebaseMessaging.getInstance().getToken());
    String sent = push("'{\"data\":{\"order\":\"42\",\"state\":\"on the way\"},\"android\":{\"priority\":\"high\",\"collapse_key\":\"k\",\"ttl\":\"60s\"}}'");
    assertTrue(sent, sent.startsWith("pushed through "));
    RemoteMessage got = next(MessagingService.MESSAGES, 5000);
    assertNotNull("no message", got);
    assertEquals("42", got.getData().get("order"));
    assertEquals("on the way", got.getData().get("state"));
    assertEquals(2, got.getData().size());
    assertNull(got.getNotification());
    assertTrue(got.getMessageId().startsWith("apksim-"));
    assertEquals("k", got.getCollapseKey());
    assertEquals(60, got.getTtl());
    assertEquals(RemoteMessage.PRIORITY_HIGH, got.getPriority());
    assertTrue(got.getSentTime() > 0);
  }

  /** The send call's durations and colours are other things in what the client reads. */
  @Test
  public void timesAndLightsAreTheClients() throws Exception {
    String sent = push("'{\"message\":{\"notification\":null,\"android\":{\"notification\":{\"title\":\"t\",\"event_time\":\"2026-01-02T15:00:00Z\","
        + "\"vibrate_timings\":[\"0.5s\",\"1s\"],\"visibility\":\"SECRET\","
        + "\"light_settings\":{\"color\":{\"red\":1,\"green\":0.5},\"light_on_duration\":\"1s\",\"light_off_duration\":\"2s\"}}}}}'");
    RemoteMessage got = next(MessagingService.MESSAGES, 5000);
    assertNotNull(sent, got);
    RemoteMessage.Notification shown = got.getNotification();
    assertEquals(Long.valueOf(1767366000000L), shown.getEventTime());
    assertArrayEquals(new long[] {500, 1000}, shown.getVibrateTimings());
    assertArrayEquals(new int[] {0xffff8000, 1000, 2000}, shown.getLightSettings());
    assertEquals(Integer.valueOf(-1), shown.getVisibility());
    assertEquals(RemoteMessage.PRIORITY_HIGH, got.getPriority());
  }

  @Test
  public void aMessageWithOnlyATopicIsNotData() throws Exception {
    assertTrue(push("'{\"message\":{\"topic\":\"news\"}}'").startsWith("usage: fcm"));
    assertTrue(push("'{\"topic\":\"news\"}'").startsWith("usage: fcm"));
  }

  @Test
  public void keysAndValuesAreDataToo() throws Exception {
    push("a=b text='two words'");
    RemoteMessage got = next(MessagingService.MESSAGES, 5000);
    assertEquals("b", got.getData().get("a"));
    assertEquals("two words", got.getData().get("text"));
  }

  @Test
  public void aTopicIsWhereItIsFrom() throws Exception {
    push("'{\"message\":{\"topic\":\"news\",\"data\":{\"a\":\"b\"}}}'");
    assertEquals("/topics/news", next(MessagingService.MESSAGES, 5000).getFrom());
  }

  /** To an app in front the client shows no notification: its service is told of it. */
  @Test
  public void aNotificationReachesTheServiceOfAnAppInFront() throws Exception {
    push("'{\"notification\":{\"title\":\"Hello\",\"body\":\"World\"},\"android\":{\"notification\":"
        + "{\"tag\":\"t\",\"channel_id\":\"news\",\"notification_priority\":\"PRIORITY_LOW\",\"title_loc_args\":[\"1\",\"2\"]}}}'");
    RemoteMessage got = next(MessagingService.MESSAGES, 5000);
    assertNotNull("no message", got);
    assertEquals("Hello", got.getNotification().getTitle());
    assertEquals("World", got.getNotification().getBody());
    assertEquals("t", got.getNotification().getTag());
    assertEquals("news", got.getNotification().getChannelId());
    assertEquals(Integer.valueOf(-1), got.getNotification().getNotificationPriority());
    assertEquals("2", got.getNotification().getTitleLocalizationArgs()[1]);
    assertTrue(got.getData().isEmpty());
  }

  @Test
  public void anInstallationCanBeTheRegistration() throws Exception {
    assertEquals("projects/12/registrations/fid", await(CloudMessaging.getClient(context).register(
        new RegisterRequest("12", "1:12:android:ab", "key", "fid", "auth", "fcm-test"))));
  }

  @Test
  public void whatIsNotAMessageIsRefused() throws Exception {
    assertTrue(push("'{\"data\":3}'").startsWith("error: bad JSON"));
    assertTrue(push("hello").startsWith("usage: fcm"));
  }
}

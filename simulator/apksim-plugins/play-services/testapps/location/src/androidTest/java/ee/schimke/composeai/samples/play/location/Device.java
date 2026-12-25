package ee.schimke.composeai.samples.play.location;

import static org.junit.Assert.assertTrue;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.tasks.Task;
import java.io.InputStream;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** What the tests do with the device: move it, and wait for it. */
final class Device {
  private Device() {}

  /**
   * Lets the main thread work, and time pass, for a moment: apksim runs a test's body on the main thread, where a wait
   * on a latch does both (Thread.sleep would leave the clock alone, and Tasks.await is refused there).
   */
  static void pause() throws InterruptedException {
    new CountDownLatch(1).await(10, TimeUnit.MILLISECONDS);
  }

  static <T> T await(Task<T> task) throws Exception {
    long end = SystemClock.uptimeMillis() + 5000;
    while (!task.isComplete() && SystemClock.uptimeMillis() < end) pause();
    assertTrue("no answer within 5 s", task.isComplete());
    if (task.getException() != null) throw task.getException();
    return task.getResult();
  }

  /** The next of {@code queue}, or null when none comes within {@code millis}. */
  static <T> T next(Queue<T> queue, long millis) throws Exception {
    long end = SystemClock.uptimeMillis() + millis;
    while (queue.isEmpty() && SystemClock.uptimeMillis() < end) pause();
    return queue.poll();
  }

  static String shell(String command) throws Exception {
    ParcelFileDescriptor out =
        InstrumentationRegistry.getInstrumentation().getUiAutomation().executeShellCommand(command);
    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(out)) {
      return new String(in.readAllBytes()).trim();
    }
  }

  static void location(String arguments) throws Exception {
    String answer = shell("apksim location " + arguments);
    assertTrue(answer, answer.equals("ok") || answer.startsWith("moving: "));
  }

  /** Until the next test's setup. */
  static void revoke(String permission) throws Exception {
    shell("pm revoke " + InstrumentationRegistry.getInstrumentation().getTargetContext().getPackageName() + " " + permission);
  }

  static void move(String latitude, String longitude) throws Exception {
    location(latitude + " " + longitude);
  }

  /** A PendingIntent of the app's, and what is sent to it. */
  static final class Inbox implements AutoCloseable {
    final Queue<Intent> sent = new ConcurrentLinkedQueue<>();
    final PendingIntent intent;
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
      @Override
      public void onReceive(Context context, Intent intent) {
        sent.add(intent);
      }
    };

    Inbox(String action) {
      context.registerReceiver(receiver, new IntentFilter(action), Context.RECEIVER_NOT_EXPORTED);
      intent = PendingIntent.getBroadcast(
          context, 0, new Intent(action).setPackage(context.getPackageName()), PendingIntent.FLAG_MUTABLE);
    }

    @Override
    public void close() {
      context.unregisterReceiver(receiver);
    }
  }
}

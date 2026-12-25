package ee.schimke.composeai.samples.play.wallet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;

/** The app open, and what it last heard. */
public abstract class InApp {
  static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  MainActivity activity;

  @Before
  public void launch() throws Exception {
    activity = (MainActivity) IN.startActivitySync(
        new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    assertEquals("ready true", next());
  }

  private String next() throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && activity.result == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertNotNull("no answer", activity.result);
    return activity.result;
  }

  String after(Runnable action) throws InterruptedException {
    activity.result = null;
    IN.runOnMainSync(action);
    return next();
  }

  JSONObject paid(JSONObject request) throws Exception {
    String shown = after(() -> activity.pay(request));
    assertTrue(shown, shown.startsWith("paid "));
    return new JSONObject(shown.substring(5));
  }

  static String pay(String command) throws IOException {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand(("apksim pay " + command).trim()))) {
      return new String(in.readAllBytes()).trim();
    }
  }
}

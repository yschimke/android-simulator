package ee.schimke.composeai.samples.play.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** ML Kit's prompt client, each test with a model of its own. */
@RunWith(AndroidJUnit4.class)
public class GenAiTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  private MainActivity activity;

  @Before
  public void launch() throws Exception {
    activity = (MainActivity) IN.startActivitySync(
        new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    assertEquals("a test starts without the last one's model", "status 3", next());
  }

  private String next() throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 1000 && activity.result == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertNotNull("no answer", activity.result);
    return activity.result;
  }

  private String after(Runnable action) throws InterruptedException {
    activity.result = null;
    IN.runOnMainSync(action);
    return next();
  }

  private static void genai(String command) throws Exception {
    String line = "genai " + Base64.getEncoder().encodeToString(command.getBytes(StandardCharsets.UTF_8));
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand("apksim " + line))) {
      String answer = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(answer, answer.startsWith("{"));
    }
  }

  @Test
  public void aCannedReply() throws Exception {
    genai("{\"replies\": [{\"text\": \"Hi\"}]}");
    assertEquals("said Hi", after(() -> activity.ask("Hello")));
  }

  @Test
  public void aModelThatIsNotThere() throws Exception {
    genai("{\"status\": \"unavailable\"}");
    assertEquals("status 0", after(activity::status));
  }

  @Test
  public void anErrorOfTheModels() throws Exception {
    genai("{\"replies\": [{\"error\": \"BUSY\"}]}");
    String said = after(() -> activity.ask("Hello"));
    assertTrue(said, said.startsWith("failed "));
  }
}

package ee.schimke.composeai.samples.play.firebaseauth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import android.app.Instrumentation;
import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class FirebaseAuthTest {
  private MainActivity activity;

  @Before
  public void launch() throws InterruptedException {
    Instrumentation in = InstrumentationRegistry.getInstrumentation();
    activity = (MainActivity) in.startActivitySync(
        new Intent(in.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    answer();
    in.runOnMainSync(activity::signOut);
  }

  private String answer() throws InterruptedException {
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 500 && activity.result == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertNotNull("no answer", activity.result);
    return activity.result;
  }

  private String after(Runnable action) throws InterruptedException {
    InstrumentationRegistry.getInstrumentation().runOnMainSync(action);
    return answer();
  }

  @Test
  public void googleAccount() throws InterruptedException {
    assertEquals("google test.user@example.com Test User", after(activity::google));
    assertEquals("token aud=demo-fixture by=google.com signed=false", after(activity::token));
  }

  /** The next test registers the same address too: each starts without the accounts of the one before. */
  @Test
  public void emailAndPassword() throws InterruptedException {
    assertEquals("registered grace@example.com null", after(activity::register));
    assertEquals("failed FirebaseAuthUserCollisionException", after(activity::register));
    assertEquals("password grace@example.com null", after(() -> activity.password(MainActivity.PASSWORD)));
    assertEquals("failed FirebaseAuthInvalidCredentialsException", after(() -> activity.password("wrong-one")));
  }

  @Test
  public void noAccountsOfAnotherTest() throws InterruptedException {
    assertEquals("registered grace@example.com null", after(activity::register));
  }
}

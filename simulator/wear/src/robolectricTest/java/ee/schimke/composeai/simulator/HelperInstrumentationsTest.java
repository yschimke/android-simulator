package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class HelperInstrumentationsTest {

  /** Interrupted alone, a looper's thread lives on and takes a whole core. */
  @Test
  public void stoppingARunEndsItsLooperThreadsAndNoOthers() throws Exception {
    ThreadGroup run = new ThreadGroup("run");
    HandlerThread[] started = new HandlerThread[1];
    CountDownLatch ready = new CountDownLatch(1);
    Thread plain =
        new Thread(
            run,
            () -> {
              // A HandlerThread joins the group of the thread that makes it.
              started[0] = new HandlerThread("helper");
              started[0].start();
              Looper.prepare();
              new Handler(Looper.myLooper()).post(ready::countDown);
              Looper.loop();
            });
    plain.start();
    HandlerThread other = new HandlerThread("app");
    other.start();
    other.getLooper();
    try {
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      started[0].getLooper();

      HelperInstrumentations.stop(run);

      plain.join(10_000);
      started[0].join(10_000);
      assertFalse("a thread with a looper of its own", plain.isAlive());
      assertFalse("a HandlerThread", started[0].isAlive());
      assertTrue("a thread outside the run", other.isAlive());
      assertFalse(other.isInterrupted());
    } finally {
      other.quit();
    }
  }
}

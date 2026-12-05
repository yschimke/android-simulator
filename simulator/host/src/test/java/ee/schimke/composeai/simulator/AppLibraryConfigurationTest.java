package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;

public class AppLibraryConfigurationTest {
  private final InstrumentationConfiguration config =
      new SimulatorSandbox.AppLibraryConfiguration(new InstrumentationConfiguration.Builder());

  @Test
  public void acquiresJnaThoughRobolectricNeverAcquiresComSun() {
    InstrumentationConfiguration robolectric = new InstrumentationConfiguration.Builder().build();
    assertFalse(robolectric.shouldAcquire("com.sun.jna.Native"));
    assertTrue(config.shouldAcquire("com.sun.jna.Native"));
    assertTrue(config.shouldAcquire("com.sun.jna.Library$Handler"));
  }

  /** EGL10 from the SDK, which has its implementation, not android.jar's stubs. */
  @Test
  public void acquiresThePlatformsEgl10() {
    InstrumentationConfiguration robolectric = new InstrumentationConfiguration.Builder().build();
    assertFalse(robolectric.shouldAcquire("javax.microedition.khronos.egl.EGLContext"));
    assertTrue(config.shouldAcquire("javax.microedition.khronos.egl.EGLContext"));
    assertTrue(config.shouldAcquire("javax.microedition.khronos.egl.EGL10"));
    assertFalse(config.shouldAcquire("javax.net.ssl.SSLContext"));
  }

  @Test
  public void leavesTheJdksOwnPackagesToTheParent() {
    assertFalse(config.shouldAcquire("com.sun.net.httpserver.HttpServer"));
    assertFalse(config.shouldAcquire("java.lang.String"));
    assertTrue(config.shouldAcquire("com.example.app.MainActivity"));
  }
}

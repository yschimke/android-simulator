package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** {@link SimulatorShadowLinux}: {@code strerror} answers Linux's messages. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = SimulatorShadowLinux.class)
public class SimulatorShadowLinuxTest {

  @Test
  public void strerrorNamesTheError() {
    assertEquals("No such file or directory", Os.strerror(OsConstants.ENOENT));
    assertEquals("No data available", Os.strerror(OsConstants.ENODATA));
    assertEquals("Unknown error 9999", Os.strerror(9999));
  }

  @Test
  public void anErrnoExceptionsMessageCarriesIt() {
    String message = new ErrnoException("getxattr", OsConstants.ENODATA).getMessage();
    assertTrue(message, message.endsWith("(No data available)"));
  }
}

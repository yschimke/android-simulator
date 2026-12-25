package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

/** {@link SimulatorShadowLinux}: {@code strerror} answers Linux's messages. */
@ExtendWith(RobolectricExtension.class)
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

  @Test
  public void aFileIsWrittenWithOneStream() throws Exception {
    File file = File.createTempFile("write", null);
    try (FileOutputStream out = new FileOutputStream(file)) {
      for (int i = 0; i < 50; i++) assertEquals(2, Os.write(out.getFD(), new byte[] {'a', 'b'}, 0, 2));
      // What the descriptor keeps until it is closed: the stream that opened it, and one more.
      List<?> kept = ReflectionHelpers.getField(out.getFD(), "otherParents");
      assertEquals(2, kept.size());
      assertEquals("ab".repeat(50), Files.readString(file.toPath()));
    } finally {
      file.delete();
    }
  }
}

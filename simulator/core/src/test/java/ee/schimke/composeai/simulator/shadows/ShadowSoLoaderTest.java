package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ShadowSoLoaderTest {

  @Test
  public void aMissingLibraryIsAPlainLinkErrorNamingIt() {
    UnsatisfiedLinkError error =
        assertThrows(
            UnsatisfiedLinkError.class,
            () -> ShadowSoLoader.loadLibrary("no_such_simulator_test_library"));
    assertTrue(error.getMessage(), error.getMessage().contains("no_such_simulator_test_library"));
  }

  @Test
  public void aFailedLoadIsTriedAgainNextTime() {
    // Not recorded as loaded: a host build provisioned later (or a retry) is still loaded.
    for (int i = 0; i < 2; i++) {
      assertThrows(
          UnsatisfiedLinkError.class,
          () -> ShadowSoLoader.loadLibrary("no_such_simulator_test_library", 0));
    }
  }
}

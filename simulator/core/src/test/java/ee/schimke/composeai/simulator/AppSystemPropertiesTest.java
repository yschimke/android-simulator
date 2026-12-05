package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** {@link AppSystemProperties}: the app reads ART's runtime where it decides by it, the host's else. */
public class AppSystemPropertiesTest {

  @Test
  public void theAppSeesArtsVersionAndRuntimeName() {
    assertEquals("2.1.0", AppSystemProperties.getProperty("java.vm.version"));
    assertEquals("Android Runtime", AppSystemProperties.getProperty("java.runtime.name"));
    assertEquals("Android Runtime", AppSystemProperties.getProperty("java.runtime.name", "x"));
  }

  @Test
  public void everythingElseIsTheHosts() {
    assertEquals(System.getProperty("java.vm.name"), AppSystemProperties.getProperty("java.vm.name"));
    assertEquals("d", AppSystemProperties.getProperty("composeai.no.such.property", "d"));
  }
}

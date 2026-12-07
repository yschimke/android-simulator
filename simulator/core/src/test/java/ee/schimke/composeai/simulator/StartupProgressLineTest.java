package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class StartupProgressLineTest {
  @Test
  public void buildsTheEventWithoutOrgJson() {
    assertEquals(
        "{\"event\":\"startup\",\"phase\":\"sandbox\",\"atMs\":1700000000123}",
        Startup.progressLine("sandbox", 1_700_000_000_123L));
  }
}

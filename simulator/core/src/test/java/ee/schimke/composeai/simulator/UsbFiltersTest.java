package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import org.junit.Test;

public class UsbFiltersTest {

  private static boolean genesys(Map<String, String> filter) {
    // Cadence's filter: the Genesys Logic storage bridge of the OpenSwim Pro, 05E3:0761.
    return UsbFilters.matches(filter, 0x05E3, 0x0761, 0, 0, 0, "Genesys", "SWIM PRO", "SIM1");
  }

  @Test
  public void decimalAndHexIdsMatchAsThePlatformReadsThem() {
    assertTrue(genesys(Map.of("vendor-id", "1507", "product-id", "1889")));
    assertTrue(genesys(Map.of("vendor-id", "0x05e3", "product-id", "0x0761")));
    assertFalse(genesys(Map.of("vendor-id", "1507", "product-id", "1890")));
  }

  @Test
  public void everyGivenAttributeMustMatchAndNoneMatchesAll() {
    assertTrue(genesys(Map.of()));
    assertTrue(genesys(Map.of("product-name", "SWIM PRO", "class", "0")));
    assertFalse(genesys(Map.of("product-name", "SWIM", "vendor-id", "1507")));
    assertFalse(genesys(Map.of("serial-number", "OTHER")));
  }

  @Test
  public void classAttributesMatchTheDeviceOrAnyInterface() {
    // A drive: device class 0, its interface mass storage (8 / SCSI 6 / bulk-only 0x50).
    int[][] classes = {{0, 0, 0}, {8, 6, 0x50}};
    java.util.Map<String, String> massStorage = Map.of("class", "8", "subclass", "6");
    assertTrue(UsbFilters.matches(massStorage, 0x05E3, 0x0761, classes, null, null, null));
    // Identity attributes still apply.
    assertFalse(
        UsbFilters.matches(
            Map.of("class", "8", "vendor-id", "1"), 0x05E3, 0x0761, classes, null, null, null));
    assertFalse(UsbFilters.matches(Map.of("class", "3"), 0x05E3, 0x0761, classes, null, null, null));
  }
}

package ee.schimke.composeai.cli.simulator.device

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

val EmulatorNmeaTest by testSuite {
  test("GGA gives position and altitude") {
    val fix =
      EmulatorConsole.nmeaFix(
        "\$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47",
      )!!
    assertEquals(48.1173, fix.getValue("lat").content.toDouble(), 1e-4)
    assertEquals(11.516667, fix.getValue("lng").content.toDouble(), 1e-4)
    assertEquals(545.4, fix.getValue("altitude").content.toDouble(), 1e-9)
  }

  test("RMC gives speed in metres a second and course") {
    val fix =
      EmulatorConsole.nmeaFix(
        "\$GPRMC,123519,A,3723.166,N,12205.034,W,022.4,084.4,230394,003.1,W*6A",
      )!!
    assertEquals(37.386100, fix.getValue("lat").content.toDouble(), 1e-4)
    assertEquals(-122.083900, fix.getValue("lng").content.toDouble(), 1e-4)
    assertEquals(22.4 * 0.514444, fix.getValue("speed").content.toDouble(), 1e-6)
    assertEquals(84.4, fix.getValue("bearing").content.toDouble(), 1e-9)
  }

  test("no fix or another sentence is refused") {
    assertNull(EmulatorConsole.nmeaFix("\$GPRMC,123519,V,,,,,,,230394,,*00"))
    assertNull(EmulatorConsole.nmeaFix("\$GPGGA,123519,4807.038,N,01131.000,E,0,00,,,M,,M,,*47"))
    assertNull(EmulatorConsole.nmeaFix("\$GPGSV,1,1,00*79"))
  }
}

package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

val SimulatorFlagsTest by testSuite {
  test("a value flag's value is not the APK") {
    // `--app` alone says the topology: there is no APK argument.
    assertNull(
      firstSimulatorPositional(
        listOf("--app", "phone:p.apk", "--app", "watch:w.apk", "--control", "stdio"),
      ),
    )
    for (flag in
      listOf(
        "--app",
        "--allow-host-ports",
        "--dwf-runtime",
        "--location",
        "--network-replay",
        "--network-replay-miss",
        "--pair-module",
        "--pcap",
        "--record",
        "--report-dir",
        "--state",
      )) {
      assertEquals("app.apk", firstSimulatorPositional(listOf(flag, "value", "app.apk")), flag)
    }
  }

  test("known options pass and unknown or incomplete options report an error") {
    assertNull(findSimulatorOptionError(listOf("--version")))
    assertNull(findSimulatorOptionError(listOf("-V")))
    assertNull(findSimulatorOptionError(listOf("--sdk", "35", "--headless", "app.apk")))
    assertNull(
      findSimulatorOptionError(listOf("--sdk=35", "--location", "London", "--pcap", "a.pcap")),
    )
    assertNull(findSimulatorOptionError(listOf("--", "--not-a-flag.apk")))
    assertNull(
      findSimulatorOptionError(
        listOf("a.apk", "--backend", "adb", "--serial", "S", "--fresh", "--uninstall"),
      ),
    )

    assertEquals("unknown option: --bogus", findSimulatorOptionError(listOf("--bogus")))
    assertEquals("unknown option: -X", findSimulatorOptionError(listOf("app.apk", "-X")))
    assertEquals("unknown option: --apk", findSimulatorOptionError(listOf("--apk", "app.apk")))
    assertEquals(
      "unknown option: --headless=true",
      findSimulatorOptionError(listOf("--headless=true")),
    )
    assertEquals(
      "unknown option: --bogus",
      findSimulatorOptionError(listOf("--version", "--bogus")),
    )
    assertEquals("option --sdk requires a value", findSimulatorOptionError(listOf("--sdk")))
  }
}

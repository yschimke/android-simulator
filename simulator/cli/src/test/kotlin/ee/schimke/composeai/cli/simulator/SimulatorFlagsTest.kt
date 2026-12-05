package ee.schimke.composeai.cli.simulator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SimulatorFlagsTest {
  @Test
  fun `a value flag's value is not the APK`() {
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
        "--network-replay",
        "--network-replay-miss",
        "--pair-module",
        "--record",
        "--report-dir",
        "--state",
      )) {
      assertEquals("app.apk", firstSimulatorPositional(listOf(flag, "value", "app.apk")), flag)
    }
  }
}

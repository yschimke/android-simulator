package ee.schimke.composeai.simulator.testing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class SimulatorRuleTest {
  @Test
  fun artifactsDefaultToSimArtifactsWhenSet() {
    assertEquals(
      File("/tmp/run/artifacts"),
      defaultArtifacts { if (it == "SIM_ARTIFACTS") "/tmp/run/artifacts" else null },
    )
    assertEquals(File("build/simulator-test"), defaultArtifacts { null })
    assertEquals(File("build/simulator-test"), defaultArtifacts { " " })
  }
}

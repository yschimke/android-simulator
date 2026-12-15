package ee.schimke.composeai.cli.simulator

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApksimPeerTest {
  @Test
  fun `an apksim device in a Wear pairing needs --experimental`() {
    val refused =
      ApksimPeer.refusal(listOf("watch"), listOf("phone", "watch"), listOf("watch"), false)
    assertNotNull(refused)
    assertTrue(refused.contains("--experimental"), refused)
    assertTrue(refused.startsWith("--backend watch=apksim pairs watch with phone"), refused)
    // An apksim phone paired with a Robolectric watch, too.
    assertNotNull(
      ApksimPeer.refusal(listOf("phone"), listOf("watch", "phone"), listOf("watch"), false),
    )
    assertNull(ApksimPeer.refusal(listOf("watch"), listOf("phone", "watch"), listOf("watch"), true))
  }

  @Test
  fun `an apksim device in no pairing runs without the flag`() {
    // A phone and a tablet: no watch, no Data Layer to join.
    assertNull(ApksimPeer.refusal(listOf("tablet"), listOf("phone", "tablet"), emptyList(), false))
    // Alone: nothing to pair with.
    assertNull(ApksimPeer.refusal(listOf("watch"), listOf("watch"), listOf("watch"), false))
    assertNull(ApksimPeer.refusal(emptyList(), listOf("phone", "watch"), listOf("watch"), false))
  }

  @Test
  fun `the bridge runs the peer as droidsim's main class with the hub as system properties`() {
    val jar = File("/dist/lib-apksim/apksim-peer.jar")
    val bridge =
      listOf("--instance", "x") + ApksimPeer.bridgeFlags("4711", "watch-sim", "Simulated Watch")
    assertEquals(
      listOf(
        "--set",
        "classpath = /dist/lib-apksim/apksim-peer.jar:\${SYSROOT}/system/framework/droidsim-bootstrap.jar",
        "--set",
        "main_class = ee.schimke.composeai.simulator.apksim.PeerBoot",
        "--set",
        "sysprop = composeai.simulator.datalayer.hub=4711",
        "--set",
        "sysprop = composeai.simulator.datalayer.node=watch-sim",
        "--set",
        "sysprop = composeai.simulator.datalayer.name=Simulated Watch",
      ),
      ApksimPeer.runFlags(bridge) { jar },
    )
  }

  @Test
  fun `the bridge adds nothing without a hub, and a hub needs a node`() {
    assertEquals(emptyList(), ApksimPeer.runFlags(listOf("--fresh")) { error("not asked") })
    assertFailsWith<IllegalArgumentException> {
      ApksimPeer.runFlags(listOf(ApksimPeer.HUB_FLAG, "4711")) { File("peer.jar") }
    }
  }

  @Test
  fun `the shim's entry point and jar name are the peer module's`() {
    val boot =
      File("../apksim-peer/src/main/java/ee/schimke/composeai/simulator/apksim/PeerBoot.java")
    val source = boot.readText()
    assertTrue(source.contains("package ee.schimke.composeai.simulator.apksim;"))
    assertTrue(source.contains("public final class PeerBoot"))
    assertTrue(source.contains("JAR_NAME = \"${ApksimPeer.JAR}\""))
    assertEquals(ApksimPeer.MAIN, "ee.schimke.composeai.simulator.apksim.PeerBoot")
  }
}

package ee.schimke.composeai.cli.simulator

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [SimulatorRuntimeSupport.locateRobolectricJars]: which Robolectric runtime the simulator uses.
 */
class RobolectricRuntimeTest {
  private val properties =
    listOf("composeai.cli.libRobolectricDir", "composeai.cli.libDaemonAndroidDir")

  @AfterTest
  fun clear() {
    properties.forEach(System::clearProperty)
  }

  private fun sidecar(name: String): File {
    val dir = Files.createTempDirectory(name).toFile()
    File(dir, "$name.jar").writeText("jar")
    return dir
  }

  @Test
  fun `the distribution's own lib-robolectric wins, without provisioning the daemon`() {
    System.setProperty("composeai.cli.libRobolectricDir", sidecar("robolectric").path)
    var provisioned = false
    val jars = SimulatorRuntimeSupport.locateRobolectricJars { true.also { provisioned = true } }
    assertEquals(listOf("robolectric.jar"), jars.map { it.name })
    assertFalse(provisioned)
  }

  @Test
  fun `lib-robolectric wins even when lib-daemon-android is also set`() {
    System.setProperty("composeai.cli.libRobolectricDir", sidecar("robolectric").path)
    System.setProperty("composeai.cli.libDaemonAndroidDir", sidecar("daemon").path)
    var provisioned = false
    val jars = SimulatorRuntimeSupport.locateRobolectricJars { true.also { provisioned = true } }
    assertEquals(listOf("robolectric.jar"), jars.map { it.name })
    assertFalse(provisioned)
  }

  @Test
  fun `without lib-robolectric the daemon sidecar is provisioned first`() {
    var provisioned = false
    val daemon = sidecar("daemon")
    val jars = SimulatorRuntimeSupport.locateRobolectricJars {
      provisioned = true
      System.setProperty("composeai.cli.libDaemonAndroidDir", daemon.path)
      true
    }
    assertTrue(provisioned)
    assertEquals(listOf("daemon.jar"), jars.map { it.name })
  }

  @Test
  fun `a failed provision finds nothing`() {
    assertTrue(SimulatorRuntimeSupport.locateRobolectricJars { false }.isEmpty())
  }
}

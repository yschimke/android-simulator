package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `simulator-service egress`, the host's ceiling on what a runner's apps reach: its settings, its
 * socket, and a jail's proxy chained to it as `sim-run` chains them.
 */
val SimulatorEgressTest by testSuite {
  testFixture { SimulatorEgressFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("it names its socket and its hosts, never every host") {
        assertTrue("SIM_EGRESS_LISTEN" in refused("SIM_EGRESS_HOSTS" to "example.com"))
        assertTrue("SIM_EGRESS_HOSTS" in refused("SIM_EGRESS_LISTEN" to "/run/e.sock"))
        assertTrue(
          "absolute" in refused("SIM_EGRESS_LISTEN" to "e.sock", "SIM_EGRESS_HOSTS" to "a.b"),
        )
        assertTrue(
          "10.0.0.5" in
            refused("SIM_EGRESS_LISTEN" to "/run/e.sock", "SIM_EGRESS_HOSTS" to "10.0.0.5"),
        )
        val config =
          SimulatorEgressConfig.fromEnv(
            mapOf(
              "SIM_EGRESS_LISTEN" to "/run/sim-egress/egress.sock",
              "SIM_EGRESS_HOSTS" to " Confetti-App.dev, sessionize.com ,",
            ),
          )
        assertEquals(File("/run/sim-egress/egress.sock"), config.socket)
        assertEquals(setOf("confetti-app.dev", "sessionize.com"), config.allowHosts)
      }

      test("a jail's proxy chained to it reaches only what both lists allow") {
        val egressSocket = dir.resolve("egress.sock").toFile()
        val refusedByEgress = mutableListOf<String>()
        val egress =
          serveEgress(
            SimulatorEgressConfig(egressSocket, setOf("allowed.test")),
            onLog = { if ("refused" in it) refusedByEgress += it },
          )
        egress.use {
          assertEquals(
            PosixFilePermissions.fromString("rw-rw----"),
            Files.getPosixFilePermissions(egressSocket.toPath()),
            "only the bridge's group may connect",
          )
          // The jail's proxy, as sim-run builds it for an app whose allowHosts adds `extra.test`.
          SandboxProxy(
              dir.resolve("jail.sock").toFile(),
              allow = setOf("allowed.test", "extra.test"),
              proxies = null,
              blockPrivateNetworks = true,
              ports = setOf(80, 443),
              upstream = egressSocket,
            )
            .start()
            .use { jail ->
              // Off the app's list: refused in the jail, never asked of the egress.
              assertTrue(ask(jail.socket, "elsewhere.test:443").startsWith("HTTP/1.1 403"))
              // On the app's list, off the operator's: refused at the egress, and a refusal in the
              // jail.
              assertTrue(ask(jail.socket, "extra.test:443").startsWith("HTTP/1.1 403"))
              assertEquals(1L, jail.hosts["extra.test"]?.refused)
              // Asked directly, the egress refuses a port off 80 and 443 too.
              assertTrue(ask(egressSocket, "allowed.test:25").startsWith("HTTP/1.1 403"))
            }
        }
        assertEquals(1, refusedByEgress.count { "extra.test" in it }, "$refusedByEgress")
      }
    }
}

private class SimulatorEgressFixture {
  val dir: Path = createTempDirectory()

  fun refused(vararg env: Pair<String, String>): String =
    assertFailsWith<IllegalArgumentException> { SimulatorEgressConfig.fromEnv(mapOf(*env)) }
      .message!!

  fun ask(socket: File, target: String): String =
    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
      channel.connect(UnixDomainSocketAddress.of(socket.toPath()))
      channel.write(ByteBuffer.wrap("CONNECT $target HTTP/1.1\r\n\r\n".toByteArray()))
      val buffer = ByteBuffer.allocate(512)
      channel.read(buffer)
      String(buffer.array(), 0, buffer.position()).lineSequence().first()
    }
}

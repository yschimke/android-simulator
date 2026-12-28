package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import ee.schimke.composeai.simulator.launch.sandbox.Seatbelt
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** An adb device in a jail ([AppSimulatorAdb]): its command line, and the host's end of its adb. */
val AppSimulatorAdbTest by testSuite {
  testFixture { AppSimulatorAdbFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("the host takes a connection the device made, and holds no more than a few") {
        AdbTunnel(root).use { tunnel ->
          assertFailsWith<IOException> { tunnel.connect(50) }
          val device = device(tunnel.socket)
          val host = tunnel.connect(5_000)
          device.write(ByteBuffer.wrap(byteArrayOf(7)))
          val got = ByteBuffer.allocate(1)
          host.read(got)
          assertEquals(7, got[0])

          // Whatever runs in the jail may connect: past the spares it is dropped.
          val flood = List(6) { runCatching { device(tunnel.socket) }.getOrNull() }
          val last = flood.filterNotNull().last()
          assertTrue(runCatching { last.read(ByteBuffer.allocate(1)) }.getOrDefault(-1) < 0)
          flood.forEach { it?.close() }
        }
      }

      test("closing it drops what waits and its directory, and gives out nothing more") {
        val tunnel = AdbTunnel(root)
        val device = device(tunnel.socket)
        tunnel.close()
        assertEquals(-1, runCatching { device.read(ByteBuffer.allocate(1)) }.getOrDefault(-1))
        assertFalse(tunnel.socket.parentFile.exists())
        assertFailsWith<IOException> { tunnel.connect(5_000) }
      }

      test("a connection taken as it closes is dropped too") {
        repeat(2_000) { round ->
          val tunnel = AdbTunnel(root)
          device(tunnel.socket).use { device ->
            tunnel.close()
            // Not a blocking read: a connection left open would hang the test, not fail it.
            device.configureBlocking(false)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            fun open() = runCatching { device.read(ByteBuffer.allocate(1)) }.getOrDefault(-1) == 0
            while (open()) {
              assertTrue(System.nanoTime() < deadline, "round $round: still open")
              Thread.sleep(1)
            }
          }
        }
      }

      test("the device is the CLI, told everything a sandbox would drop from its environment") {
        val sdk = File("/sdk")
        val command =
          AppSimulatorAdb.command(
            environment =
              AppSimulatorLauncher.Environment(
                java = File("/jdk/bin/java"),
                simulatorJars = emptyList(),
                robolectricJars = emptyList(),
                dex2jarJars = emptyList(),
                androidJar = File(sdk, "platforms/android-37/android.jar"),
              ),
            cliJars = listOf(File("/home/lib/a.jar"), File("/home/lib/b.jar")),
            launch =
              AppSimulatorLaunch(
                apks = mapOf(AppSimulatorDevice.WATCH to File("/apks/w.apk")),
                network = "wifi",
                maxHeap = "1g",
              ),
            device = AppSimulatorDevice.WATCH,
            apk = File("/apks/w.apk"),
            tunnel = File("/work/a-1/adb.sock"),
            depsDir = File("/deps"),
            nativesDir = null,
            properties = mapOf("user.home" to "/work/sim-1/home", "a" to "b"),
          )
        val java = command.indexOf("/jdk/bin/java")
        assertEquals(
          listOf("/usr/bin/env", "ANDROID_HOME=/sdk", "COMPOSE_PREVIEW_ROBOLECTRIC_DEPS_DIR=/deps"),
          command.take(java),
        )
        assertTrue("-Duser.home=/work/sim-1/home" in command)
        assertTrue("-Dcomposeai.simulator.adbTunnel=/work/a-1/adb.sock" in command)
        assertTrue("/home/lib/a.jar:/home/lib/b.jar" in command)
        val args = command.drop(command.indexOf("--adb"))
        assertEquals("/apks/w.apk", args[1])
        fun option(flag: String) = args[args.indexOf(flag) + 1]
        assertEquals("stdio", option("--control"))
        assertEquals("wear", option("--form-factor"))
        assertEquals("wifi", option("--network"))
        assertEquals("1g", option("--max-heap"))
        assertEquals(AppSimulatorDevice.WATCH.qualifiers, option("--qualifiers"))
        // The app's own JVM is told too.
        assertTrue("-Da=b" in args)
      }

      test("one app on one device, and never without a jail") {
        val phone = AppSimulatorDevice.PHONE to File(root, "p.apk")
        val watch = AppSimulatorDevice.WATCH to File(root, "w.apk")
        assertNotNull(AppSimulatorAdb.unavailableReason(AppSimulatorHost(home = root)))
        assertFailsWith<IllegalStateException> {
          AppSimulatorAdb.start(AppSimulatorLaunch(mapOf(phone)), AppSimulatorHost(home = root))
        }
        val jailed =
          AppSimulatorHost(
            home = root,
            sandbox = AppSimulatorSandbox(Bubblewrap(), File(root, "work")),
          )
        assertFailsWith<IllegalArgumentException> {
          AppSimulatorAdb.start(AppSimulatorLaunch(mapOf(phone, watch)), jailed)
        }
        assertEquals(
          "the android-simulator distribution has no command (`lib/`)",
          AppSimulatorAdb.unavailableReason(jailed),
        )
      }

      test("never in a sandbox that shares the host's network") {
        val host =
          AppSimulatorHost(
            home = root,
            sandbox = AppSimulatorSandbox(Seatbelt(), File(root, "work")),
          )
        assertEquals(
          "adb needs a sandbox with its own network, not Seatbelt",
          AppSimulatorAdb.unavailableReason(host),
        )
      }
    }
}

private class AppSimulatorAdbFixture {
  // Short: a Unix socket's path is at most about 108 bytes.
  val root: File = Files.createTempDirectory(Path.of("/tmp"), "adb").toFile()

  fun cleanUp() {
    root.deleteRecursively()
  }

  fun device(socket: File) =
    SocketChannel.open(StandardProtocolFamily.UNIX).apply {
      connect(UnixDomainSocketAddress.of(socket.toPath()))
    }
}

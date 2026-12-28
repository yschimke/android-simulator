package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

val AppSimulatorApksimTest by testSuite {
  testFixture { AppSimulatorApksimFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("it needs an Android CLI with apksim, a jail and the command") {
        assertEquals("no Android CLI is installed for it", reason(host(null)))
        assertTrue("needs a sandbox" in reason(host(installedCli(), sandboxed = false))!!)
        assertTrue("no command" in reason(host(installedCli()))!!)
        File(root, "lib").mkdirs()
        File(root, "lib/cli.jar").writeText("")
        assertNull(reason(host(installedCli())))
        File(root, "cli/.android/cli/packs/1.1/apksim").delete()
        assertTrue("no apksim" in reason(host(File(root, "cli")))!!)
      }

      test("a jail's CLI finds everything installed, in directories of its own") {
        val cli = installedCli()
        val home = File(root, "jail/home").also(File::mkdirs)
        val mounts = AppSimulatorApksim.provision(cli, home)
        assertEquals(
          setOf(".android/bin/android-cli", ".android/cli/bundles/abc", ".android/cli/packs/1.1"),
          mounts.keys.map { it.relativeTo(home).path }.toSet(),
        )
        for ((inside, source) in mounts) {
          assertEquals(source.relativeTo(cli), inside.relativeTo(home))
          assertTrue(inside.parentFile.isDirectory)
        }
        // Or it would look for an update, with no network to.
        assertTrue(File(home, ".android/cli/last_update_check").readText().toLong() > 0)
      }

      test("the bridge is told the display") {
        fun options(device: AppSimulatorDevice, setup: AppSimulatorDeviceSetup?): List<String> {
          val command =
            AppSimulatorApksim.command(
              java = File("/jdk/bin/java"),
              cliJars = listOf(File("/home/lib/a.jar"), File("/home/lib/b.jar")),
              android = File("/cli/bin/android"),
              apk = File("/apks/a.apk"),
              device = device,
              setup = setup,
              home = File("/work/home"),
              tmp = File("/work/tmp"),
              proxySocket = "/work/proxy.sock",
            )
          assertTrue("-D${SimulatorJvm.PROPERTY_PROXY_SOCKET}=/work/proxy.sock" in command)
          assertEquals("/usr/bin/env", command.first())
          assertTrue("ANDROID_SIMULATOR_APKSIM_ANDROID=/cli/bin/android" in command)
          assertTrue("-Duser.home=/work/home" in command)
          return command.drop(command.indexOf("--profile"))
        }
        assertEquals(listOf("--profile", "phone"), options(AppSimulatorDevice.PHONE, null))
        assertEquals(
          listOf("--profile", "tablet"),
          options(AppSimulatorDevice.PHONE, AppSimulatorDeviceSetup(preset = "tablet")),
        )
        assertEquals(
          listOf("--profile", "wear", "--qualifiers", "w192dp-h192dp-round-watch-xhdpi"),
          options(
            AppSimulatorDevice.WATCH,
            AppSimulatorDeviceSetup(qualifiers = "w192dp-h192dp-round-watch-xhdpi"),
          ),
        )
      }

      test("one app on one device it can be") {
        val phone = AppSimulatorDevice.PHONE to File(root, "p.apk")
        val watch = AppSimulatorDevice.WATCH to File(root, "w.apk")
        val glasses = AppSimulatorDevice.GLIMMER to File(root, "g.apk")
        assertFailsWith<IllegalArgumentException> {
          AppSimulatorApksim.start(AppSimulatorLaunch(mapOf(phone, watch)), host(installedCli()))
        }
        assertFailsWith<IllegalArgumentException> {
          AppSimulatorApksim.start(AppSimulatorLaunch(mapOf(glasses)), host(installedCli()))
        }
        assertFailsWith<IllegalStateException> {
          AppSimulatorApksim.start(AppSimulatorLaunch(mapOf(phone)), host(null))
        }
      }
    }
}

private class AppSimulatorApksimFixture {
  val root = File.createTempFile("apksim", "").apply { delete() }.also(File::mkdirs)

  fun cleanUp() {
    root.deleteRecursively()
  }

  /** What an installed Android CLI's `$HOME` holds, once it has fetched apksim. */
  fun installedCli(): File =
    File(root, "cli").apply {
      for (path in listOf("bin/android", ".android/bin/android-cli")) {
        resolve(path).apply { parentFile.mkdirs() }.writeText("")
        resolve(path).setExecutable(true)
      }
      resolve(".android/cli/bundles/abc").mkdirs()
      resolve(".android/cli/packs/1.1/apksim").mkdirs()
      resolve(".android/cli/packs/lock").writeText("")
    }

  fun host(cli: File?, sandboxed: Boolean = true): AppSimulatorHost {
    val sandbox = if (sandboxed) AppSimulatorSandbox(Bubblewrap(), File(root, "work")) else null
    return AppSimulatorHost(home = root, sandbox = sandbox).apply { apksimHome = cli }
  }

  fun reason(host: AppSimulatorHost) = AppSimulatorApksim.unavailableReason(host)
}

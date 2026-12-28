package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.HostNativesProvision
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.rules.TemporaryFolder

val AgloseInstallTest by testSuite {
  testFixture { AgloseInstallFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("it downloads the build once and keeps it") {
        val archive = archive()
        val install = install(HostNativesProvision.sha256(archive), archive)
        val launcher = install.launcher()
        assertTrue(launcher.canExecute())
        assertEquals(launcher, install.launcher())
        assertEquals(1, fetched.size)
        assertContains(fetched.single(), "github.com/yschimke/apksim/releases/download/linux-")
        assertEquals(
          listOf("apksim-x64", "apksim-x64.lock"),
          File(tmp.root, "root").list()!!.sorted(),
        )
      }

      test("a build that is not the pinned one is not installed") {
        val install = install("0".repeat(64), archive())
        assertContains(
          assertFailsWith<IllegalStateException> { install.launcher() }.message!!,
          "not 0000",
        )
        assertEquals(listOf("apksim-x64.lock"), File(tmp.root, "root").list()!!.toList())
      }

      test("without a network or a build it says so") {
        val offline = install("0", networkOff = true)
        assertContains(
          assertFailsWith<IllegalStateException> { offline.launcher() }.message!!,
          "network",
        )
        assertNull(offline.unavailable())
        assertContains(AgloseInstall(platform = "macos-x86_64").unavailable()!!, "macos-x86_64")
        for (platform in listOf("linux-x86_64", "linux-arm64", "macos-arm64")) {
          assertNull(AgloseInstall(platform = platform).unavailable())
        }
      }
    }
}

private class AgloseInstallFixture {
  val tmp = TemporaryFolder().apply { create() }

  val fetched = mutableListOf<String>()

  fun archive(): File {
    val dir = tmp.newFolder("made")
    File(dir, "apksim-x64").mkdirs()
    File(dir, "apksim-x64/apksim").apply {
      writeText("#!/bin/sh\n")
      setExecutable(true)
    }
    val tar = File(dir, "a.tar.gz")
    val command = listOf("tar", "-czf", tar.path, "-C", dir.path, "apksim-x64")
    assertEquals(0, ProcessBuilder(command).inheritIO().start().waitFor())
    return tar
  }

  fun install(sha256: String, archive: File? = null, networkOff: Boolean = false) =
    AgloseInstall(
      root = File(tmp.root, "root"),
      fetcher = { url, dest ->
        fetched += url
        archive!!.copyTo(dest)
      },
      networkDisabled = { networkOff },
      platform = "linux-x86_64",
      builds = mapOf("linux-x86_64" to AgloseInstall.Build("apksim-x64", sha256, 1)),
      log = {},
    )
}

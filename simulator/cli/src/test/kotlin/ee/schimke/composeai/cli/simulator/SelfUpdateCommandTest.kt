package ee.schimke.composeai.cli.simulator

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SelfUpdateCommandTest {
  @get:Rule val tmp = TemporaryFolder()

  private fun launcherUnder(root: File, version: String = "0.6.0"): File =
    File(root, "$version/bin/android-simulator").apply {
      parentFile.mkdirs()
      writeText("#!/bin/sh\n")
    }

  @Test
  fun `an install made by install_sh can update itself`() {
    val home = tmp.newFolder("home")
    val launcher = launcherUnder(File(home, ".local/share/android-simulator"))
    val command =
      SelfUpdateCommand(emptyList(), launcher, environment = emptyMap(), userHome = home)
    assertThat(command.installKind()).isEqualTo(SelfUpdateCommand.InstallKind.SCRIPT)
  }

  @Test
  fun `ANDROID_SIMULATOR_HOME moves the install root`() {
    val root = tmp.newFolder("elsewhere")
    val command =
      SelfUpdateCommand(
        emptyList(),
        launcherUnder(root),
        environment = mapOf("ANDROID_SIMULATOR_HOME" to root.path),
        userHome = tmp.newFolder("home"),
      )
    assertThat(command.installKind()).isEqualTo(SelfUpdateCommand.InstallKind.SCRIPT)
  }

  @Test
  fun `a build tree is not replaced`() {
    val build = tmp.newFolder("build", "install")
    val command =
      SelfUpdateCommand(
        emptyList(),
        launcherUnder(build, "android-simulator"),
        environment = emptyMap(),
        userHome = tmp.newFolder("home"),
      )
    assertThat(command.installKind()).isEqualTo(SelfUpdateCommand.InstallKind.UNKNOWN)
  }

  @Test
  fun `the update reruns the installer, pinned when a version is given`() {
    val command = SelfUpdateCommand(emptyList(), launcher = null)
    assertThat(command.command(null).last())
      .isEqualTo("set -o pipefail; curl -fsSL ${SelfUpdateCommand.INSTALL_URL} | bash -s --")
    assertThat(command.command("0.7.0").last())
      .isEqualTo("set -o pipefail; curl -fsSL ${SelfUpdateCommand.INSTALL_URL} | bash -s -- 0.7.0")
  }
}

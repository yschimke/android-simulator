package ee.schimke.composeai.cli.simulator

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import java.io.File
import java.nio.file.Files
import org.junit.rules.TemporaryFolder

val StableLauncherTest by testSuite {
  testFixture { StableLauncherFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("a script install's version is reached through current, which survives self-update") {
        val root = tmp.newFolder("android-simulator")
        val version = File(root, "0.6.0").apply { mkdirs() }
        Files.createSymbolicLink(File(root, "current").toPath(), File("0.6.0").toPath())
        assertThat(DesktopCommand.stableHome(version)).isEqualTo(File(root, "current"))
      }

      test("an older version or another layout is left as it is") {
        val root = tmp.newFolder("android-simulator")
        val old = File(root, "0.5.0").apply { mkdirs() }
        File(root, "0.6.0").mkdirs()
        Files.createSymbolicLink(File(root, "current").toPath(), File("0.6.0").toPath())
        assertThat(DesktopCommand.stableHome(old)).isEqualTo(old)
        val build = tmp.newFolder("build", "install", "android-simulator")
        assertThat(DesktopCommand.stableHome(build)).isEqualTo(build)
      }
    }
}

private class StableLauncherFixture {
  val tmp = TemporaryFolder().apply { create() }
}

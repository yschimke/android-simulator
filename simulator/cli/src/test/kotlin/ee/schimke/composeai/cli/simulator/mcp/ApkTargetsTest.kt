package ee.schimke.composeai.cli.simulator.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import org.junit.rules.TemporaryFolder

val ApkTargetsTest by testSuite {
  testFixture { ApkTargetsFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("finds build outputs under a root, newest first, with module and variant") {
        file("app/build/outputs/apk/debug/app-debug.apk", modified = 2_000_000L)
        file("wear/build/outputs/apk/release/wear-release.apk", modified = 3_000_000L)
        file("feature/x/build/outputs/apk/free/debug/x-free-debug.apk", modified = 1_000_000L)
        file("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")
        file("app/build/outputs/apk/release/app-release-unsigned.apk")
        file("app/build/intermediates/apk/debug/app-debug.apk")
        file("node_modules/pkg/build/outputs/apk/debug/pkg-debug.apk")
        file(".hidden/build/outputs/apk/debug/hidden-debug.apk")

        val targets = ApkTargets(recentFile = null).find(listOf(tmp.root))

        assertThat(targets.map { it.name })
          .containsExactly("wear-release", "app-debug", "x-free-debug")
          .inOrder()
        assertThat(targets.map { it.where })
          .containsExactly("wear · release", "app · debug", "feature/x · debug")
          .inOrder()
        assertThat(targets.none { it.recent }).isTrue()
      }

      test("launched apks come first, most recent first, and missing ones are dropped") {
        val built = file("app/build/outputs/apk/debug/app-debug.apk", modified = 5_000_000L)
        val downloaded = file("downloads/lnreader.apk")
        val gone = file("downloads/gone.apk")
        val targets = ApkTargets(File(tmp.root, "cache/recent.json"))
        targets.recordLaunch(gone)
        targets.recordLaunch(built)
        targets.recordLaunch(downloaded)
        gone.delete()

        val found = targets.find(listOf(tmp.root))

        assertThat(found.map { it.name }).containsExactly("lnreader", "app-debug").inOrder()
        assertThat(found.map { it.recent }).containsExactly(true, true).inOrder()
      }

      test("remembers at most a handful of launches") {
        val targets = ApkTargets(File(tmp.root, "recent.json"))
        val apks = (1..12).map { file("a/$it.apk") }
        apks.forEach(targets::recordLaunch)

        val found = targets.find(emptyList())

        assertThat(found).hasSize(ApkTargets.MAX_RECENT)
        assertThat(found.first().name).isEqualTo("12")
      }
    }
}

private class ApkTargetsFixture {
  val tmp = TemporaryFolder().apply { create() }

  fun file(path: String, modified: Long = 1_000L): File =
    File(tmp.root, path).apply {
      parentFile.mkdirs()
      writeText("apk")
      setLastModified(modified)
    }
}

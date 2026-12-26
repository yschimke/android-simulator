package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

val SimulatorBuildReplacementTest by testSuite {
  testFixture { SimulatorBuildReplacementFixture() } closeWith
    {
      dir.deleteRecursively()
    } asContextForEach
    {
      test("a republish of the same commit replaces its earlier build") {
        val (builds, project) = registry(dir)
        val first = builds.publish(project, "f13f094")
        val again = builds.publish(project, "f13f094")
        // Both still open for the hour, so a session on the first can finish...
        assertEquals(2, builds.listLiveBuilds().size)
        assertTrue(builds.getBuild(first.buildId)!!.expiresAtEpochMillis <= now + 3_600_000L)
        // ...but only the newer is offered.
        assertEquals(
          listOf(again.buildId),
          builds.withoutReplaced(builds.listLiveBuilds()).map { it.buildId },
        )
        now += 3_600_001L
        assertEquals(listOf(again.buildId), builds.listLiveBuilds().map { it.buildId })
      }

      test("a PR keeps its newest two commits, however often each was published") {
        val (builds, project) = registry(dir)
        builds.publish(project, "aaaaaaa")
        val b = builds.publish(project, "bbbbbbb")
        builds.publish(project, "ccccccc")
        val c = builds.publish(project, "ccccccc")
        val other = builds.publish(project, "ccccccc", pr = 783)
        assertEquals(
          listOf(other.buildId, c.buildId, b.buildId),
          builds.withoutReplaced(builds.listLiveBuilds()).map { it.buildId },
        )
      }

      test("a build keeps its PR's title, on one line") {
        val (builds, project) = registry(dir)
        val build = builds.publish(project, "f13f094", title = "fix:\tthe\nbanner  ")
        assertEquals("fix: the banner", builds.getBuild(build.buildId)!!.prTitle)
        assertEquals("https://github.com/yschimke/cadence/pull/782", build.prUrl())
        val banner = simulatorBuildBanner(build.copy(prTitle = "<b>x</b>"), now + 2 * 3_600_000L)
        assertTrue("&lt;b&gt;x&lt;/b&gt;" in banner, banner)
        assertTrue("2 hours ago" in banner, banner)
        assertTrue("""href="https://github.com/yschimke/cadence/commit/f13f094""" in banner, banner)
      }
    }
}

private class SimulatorBuildReplacementFixture {
  var now = 1_700_000_000_000L

  fun registry(dir: File): Pair<SimulatorBuildRegistry, SimulatorProjectV1> {
    val builds = SimulatorBuildRegistry(dir, clock = { now }, onLog = {})
    builds.putProject("yschimke", "cadence", SimulatorProjectConfig(repositoryId = 1, ownerId = 1))
    return builds to builds.getProject("yschimke", "cadence")!!
  }

  fun SimulatorBuildRegistry.publish(
    project: SimulatorProjectV1,
    sha: String,
    pr: Int = 782,
    title: String? = "test: add a loud banner",
  ): SimulatorBuildRecord {
    now += 60_000L
    val created =
      createBuild(
        project,
        pr = pr,
        headSha = sha.padEnd(40, '0'),
        publisher = "yschimke",
        runUrl = null,
        requestedVisibility = null,
        body = SimulatorFixtures.phoneApk().inputStream(),
        prTitle = title,
      )
    return assertIs<SimulatorBuildRegistry.CreateResult.Ok>(created).build
  }

  val dir: File = createTempDirectory().toFile()
}

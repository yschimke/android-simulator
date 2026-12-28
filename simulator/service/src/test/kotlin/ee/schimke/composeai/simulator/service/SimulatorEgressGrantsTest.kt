package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The hosts operators allowed in sessions, as sim-web writes them and the egress proxy reads them.
 */
val SimulatorEgressGrantsTest by testSuite {
  testFixture { SimulatorEgressGrantsFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("a session's hosts are the egress proxy's until it ends") {
        val grants = grants()
        grants.allow("s1", listOf("API.Example.com.", "cdn.example.net"))
        grants.allow("s2", listOf("other.test"))
        assertEquals(setOf("api.example.com", "cdn.example.net"), grants.of("s1"))
        assertEquals(setOf("api.example.com", "cdn.example.net", "other.test"), grants.all())
        grants.revoke("s1", listOf("cdn.example.net"))
        assertEquals(setOf("api.example.com", "other.test"), grants.all())
        grants.end("s2")
        assertEquals(setOf("api.example.com"), grants.all())
        grants.clear()
        assertEquals(emptySet(), grants.all())
      }

      test("only host names and session ids are written") {
        val grants = grants()
        assertFailsWith<IllegalArgumentException> { grants.allow("s1", listOf("a b")) }
        assertFailsWith<IllegalArgumentException> { grants.allow("../x", listOf("a.test")) }
        assertEquals(emptySet(), grants.all())
      }

      test("a file nobody wrote for a while is ignored") {
        var now = System.currentTimeMillis()
        val grants = grants { now }
        grants.allow("s1", listOf("a.test"))
        assertEquals(setOf("a.test"), grants.all())
        now += 120_000
        assertEquals(emptySet(), grants.all())
      }

      test("the egress proxy's approvals follow the files") {
        val grants = grants()
        EgressGrantsSync(grants, waitMillis = 200, periodMillis = 60_000).use { sync ->
          grants.allow("s1", listOf("example.com"))
          sync.sync()
          assertTrue(sync.approvals.granted("api.example.com"), "a grant covers subdomains")
          // A host no session allowed is refused when the proxy asks, not after the whole wait.
          val began = System.nanoTime()
          assertFalse(sync.approvals.await("elsewhere.test", 443))
          assertTrue((System.nanoTime() - began) / 1_000_000 < 150)
          grants.end("s1")
          sync.sync()
          assertFalse(sync.approvals.granted("example.com"))
          assertEquals(emptyMap(), sync.approvals.decisions)
        }
      }

      test("the service reads its directory from the environment") {
        assertEquals(null, SimulatorEgressGrants.fromEnv(emptyMap()))
        assertEquals(
          File("/run/sim-grants"),
          SimulatorEgressGrants.fromEnv(mapOf("SIM_EGRESS_GRANTS" to "/run/sim-grants"))?.dir,
        )
        assertFailsWith<IllegalArgumentException> {
          SimulatorEgressGrants.fromEnv(mapOf("SIM_EGRESS_GRANTS" to "grants"))
        }
      }
    }
}

private class SimulatorEgressGrantsFixture {
  val dir: Path = createTempDirectory()

  fun grants(clock: () -> Long = System::currentTimeMillis) =
    SimulatorEgressGrants(dir.resolve("grants").toFile(), ttlMillis = 60_000, clock = clock)
}

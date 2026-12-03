package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.service.SimulatorControlPolicy.Tier
import ee.schimke.composeai.simulator.service.SimulatorSessions.Kind
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class SimulatorStartupShotFillerTest {
  @TempDir lateinit var dir: Path
  private val now = AtomicLong(1_000_000)
  private val runtime = FakeSimulatorRuntime()
  private lateinit var registry: SimulatorAppRegistry
  private lateinit var pool: SimulatorSessions
  private lateinit var shots: SimulatorStartupShots
  private lateinit var filler: SimulatorStartupShotFiller

  @AfterTest
  fun tearDown() {
    filler.close()
    pool.close()
    shots.close()
  }

  private fun setUp() {
    registry = SimulatorAppRegistry(File(dir.toFile(), "apps"), onLog = {})
    registry.installApk("paired", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk())
    registry.installApk("paired", SimulatorDevice.WATCH, SimulatorFixtures.watchApk())
    registry.installApk("watchonly", SimulatorDevice.WATCH, SimulatorFixtures.watchApk())
    pool =
      SimulatorSessions(
        registry,
        runtime,
        clock = now::get,
        capacity = SimulatorSessions.Capacity(memoryBudgetMb = 100_000),
        sweepMillis = 3_600_000,
        meter = { ProcessMeter.Sample(500, 1.0) },
        onLog = {},
      )
    shots = SimulatorStartupShots(File(dir.toFile(), "shots"), clock = now::get, onLog = {})
    pool.onStartupFrame = { s, f -> shots.store(s.appId, s.version, f) }
    filler =
      SimulatorStartupShotFiller(
        pool,
        registry,
        shots,
        pollMillis = 500,
        clock = now::get,
        // The pool's boot threads run on real time; this filler's waits run on the test's clock.
        sleep = {
          Thread.sleep(5)
          now.addAndGet(it)
        },
        onLog = {},
      )
  }

  @Test
  fun `boots each app missing a shot, once, in the mode that covers its devices`() {
    setUp()
    assertEquals(
      listOf(
        SimulatorStartupShotFiller.Wanted("paired", null, SimulatorMode.PAIRED),
        SimulatorStartupShotFiller.Wanted("watchonly", null, SimulatorMode.WATCH),
      ),
      filler.wanted(),
    )
    assertEquals(2, filler.pass())
    assertNotNull(shots.png("paired", SimulatorDevice.PHONE))
    assertNotNull(shots.png("paired", SimulatorDevice.WATCH))
    assertNotNull(shots.png("watchonly", SimulatorDevice.WATCH))
    assertTrue(pool.all().all { it.stage.ended }, "its sessions are ended once shot")
    assertEquals(emptyList(), filler.wanted(), "nothing left to fill")
    assertEquals(0, filler.pass())
  }

  @Test
  fun `waits for an idle host`() {
    setUp()
    val visitor =
      assertIs<SimulatorSessions.Started.Ok>(
          pool.start("paired", SimulatorMode.PHONE, Kind.PAGE, Tier.VIEWER, "github:someone"),
        )
        .session
    assertEquals(0, filler.pass())
    assertEquals(1, pool.all().size, "started nothing beside the visitor's session")
    pool.close(visitor.id)
    assertEquals(2, filler.pass())
  }

  @Test
  fun `leaves an app that fails alone for a while`() {
    setUp()
    runtime.bootEvents = false
    // Never ready: each app times out, and is not retried on the next pass.
    assertEquals(0, filler.pass())
    assertEquals(emptyList(), filler.wanted())
  }

  @Test
  fun `a failing screenshot backs off that app and the pass goes on`() {
    setUp()
    runtime.failing["screenshot"] = "no screen"
    assertEquals(0, filler.pass())
    assertEquals(2, runtime.launches.size, "the second app was still tried")
    assertTrue(pool.all().all { it.stage.ended })
    assertEquals(emptyList(), filler.wanted(), "both wait out the back-off")
  }
}

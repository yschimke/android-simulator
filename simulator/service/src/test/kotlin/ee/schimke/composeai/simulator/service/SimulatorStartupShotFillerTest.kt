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
    pool.onStartupFrame = { s, f -> shots.store(s.appId, s.version, f, s.profile(f.device)) }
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

  private val phones = SimulatorDeviceProfile.forDevice(SimulatorDevice.PHONE)
  private val watches = SimulatorDeviceProfile.forDevice(SimulatorDevice.WATCH)

  @Test
  fun `boots each app at every display missing a shot, in the mode that covers its devices`() {
    setUp()
    assertEquals(
      listOf(
        SimulatorStartupShotFiller.Wanted(
          "paired",
          null,
          SimulatorMode.PAIRED,
          mapOf(SimulatorDevice.PHONE to "phone-large", SimulatorDevice.WATCH to "watch-large"),
        ),
        SimulatorStartupShotFiller.Wanted(
          "watchonly",
          null,
          SimulatorMode.WATCH,
          mapOf(SimulatorDevice.WATCH to "watch-large"),
        ),
      ),
      filler.wanted(),
    )
    // The paired app takes a session per phone display (the watch's ride along), the other one
    // per watch display.
    assertEquals(phones.size + watches.size, filler.pass())
    for (p in phones + watches) assertNotNull(shots.png("paired", p.device, p), p.id)
    for (p in watches) assertNotNull(shots.png("watchonly", p.device, p), p.id)
    assertEquals(null, shots.png("watchonly", SimulatorDevice.PHONE))
    assertEquals(
      1,
      runtime.launches.count { it.setups[SimulatorDevice.PHONE]?.profile == "tablet" },
      "one session started on the tablet",
    )
    assertTrue(pool.all().all { it.stage.ended }, "its sessions are ended once shot")
    assertEquals(emptyList(), filler.wanted(), "nothing left to fill")
    assertEquals(0, filler.pass())
  }

  @Test
  fun `a display that fails is left alone, the app's others are still shot`() {
    setUp()
    // The tablet does not start: its session fails, and the app's other displays are still shot.
    runtime.failsToStart = { launch -> launch.setups[SimulatorDevice.PHONE]?.profile == "tablet" }
    filler.pass()
    // The pass gives the rest of an app with a failed session up to the next one.
    filler.pass()
    val tablet = SimulatorDeviceProfile.of("tablet")!!
    assertEquals(null, shots.png("paired", SimulatorDevice.PHONE, tablet))
    for (p in phones - tablet) assertNotNull(shots.png("paired", p.device, p), p.id)
    assertEquals(emptyList(), filler.wanted(), "the tablet waits out its back-off")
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
    assertEquals(phones.size + watches.size, filler.pass())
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

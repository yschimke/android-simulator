package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject

val SimulatorPrewarmTest by testSuite {
  testFixture { SimulatorPrewarmFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("converts each wanted APK once, skipping converted and missing ones") {
        val runtime = Runtime()
        val a = apk("a.apk")
        val b = apk("b.apk")
        runtime.prepared += b
        val missing = File(dir.toFile(), "gone.apk")
        val prewarm = SimulatorPrewarm(runtime, wanted = { listOf(a, b, a, missing) }, onLog = {})
        assertEquals(1, prewarm.pass())
        assertEquals(listOf(a.absoluteFile), runtime.prepares)
        assertEquals(0, prewarm.pass(), "already converted: nothing to do")
        prewarm.close()
      }

      test("a failure is logged and the rest still convert") {
        val a = apk("a.apk")
        val b = apk("b.apk")
        val logs = mutableListOf<String>()
        val runtime =
          object : SimulatorRuntime by Runtime() {
            val done = mutableListOf<File>()

            override fun isPrepared(apk: File) = false

            override fun prepare(apk: File) {
              if (apk.name == "a.apk") throw IllegalStateException("dex2jar failed")
              done += apk
            }
          }
        val prewarm = SimulatorPrewarm(runtime, wanted = { listOf(a, b) }, onLog = { logs += it })
        assertEquals(1, prewarm.pass())
        assertEquals(listOf(b.absoluteFile), runtime.done)
        assertEquals(true, logs.any { "dex2jar failed" in it })
        prewarm.close()
      }

      test("nothing runs while the simulator is unavailable") {
        val runtime = Runtime()
        runtime.availability = SimulatorRuntime.Availability.Unavailable("x", "not installed")
        val prewarm = SimulatorPrewarm(runtime, wanted = { listOf(apk("a.apk")) }, onLog = {})
        assertEquals(0, prewarm.pass())
        assertEquals(emptyList(), runtime.prepares)
        prewarm.close()
      }

      test("a new build's APKs jump the queue and isReady reports them once converted") {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val order: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val runtime =
          object : SimulatorRuntime by Runtime() {
            val done: MutableSet<File> = Collections.synchronizedSet(mutableSetOf())

            override fun isPrepared(apk: File) = apk in done

            override fun prepare(apk: File) {
              if (apk.name == "blocker.apk") {
                started.countDown()
                gate.await(10, TimeUnit.SECONDS)
              }
              order += apk.name
              done += apk
            }
          }
        val blocker = apk("blocker.apk")
        val old = listOf(apk("old1.apk"), apk("old2.apk"))
        val fresh = listOf(apk("new-phone.apk"), apk("new-watch.apk"))
        // One converter: the blocker holds it while the pass queues the old APKs behind it.
        val prewarm =
          SimulatorPrewarm(
            runtime,
            wanted = { listOf(blocker) + old },
            parallelism = 1,
            onLog = {},
          )
        val pass = Thread { prewarm.pass() }.apply { start() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        // Give the pass time to queue the old APKs behind the blocker. (Were it slower, the new
        // APKs
        // would still come first: the one converter is busy until the gate opens.)
        Thread.sleep(200)
        prewarm.requestFirst(fresh)
        assertFalse(prewarm.isReady(fresh), "queued, not converted")
        gate.countDown()
        pass.join(10_000)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!prewarm.isReady(fresh) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(prewarm.isReady(fresh))
        assertEquals("blocker.apk", order.first())
        assertEquals(
          listOf("new-phone.apk", "new-watch.apk"),
          order.drop(1).take(2),
          "the new build converted before the APKs the pass had queued: $order",
        )
        prewarm.close()
      }

      test("isReady is false for an APK changed since it was converted") {
        val runtime = Runtime()
        val a = apk("a.apk")
        val prewarm = SimulatorPrewarm(runtime, wanted = { listOf(a) }, onLog = {})
        assertFalse(prewarm.isReady(listOf(a)))
        prewarm.pass()
        assertTrue(prewarm.isReady(listOf(a)))
        a.setLastModified(a.lastModified() + 10_000)
        assertFalse(prewarm.isReady(listOf(a)))
        assertFalse(prewarm.isReady(emptyList()), "nothing to boot is not ready")
        prewarm.close()
      }

      test("two conversions run at once by default") {
        val both = CountDownLatch(2)
        val runtime =
          object : SimulatorRuntime by Runtime() {
            override fun isPrepared(apk: File) = false

            override fun prepare(apk: File) {
              both.countDown()
              // Each waits for the other: only completes if both run concurrently.
              check(both.await(10, TimeUnit.SECONDS)) { "conversions ran one at a time" }
            }
          }
        val prewarm =
          SimulatorPrewarm(runtime, wanted = { listOf(apk("a.apk"), apk("b.apk")) }, onLog = {})
        assertEquals(2, prewarm.pass())
        prewarm.close()
      }

      test("requestFirst never calls the runtime on the caller's thread") {
        val caller = Thread.currentThread()
        val converted = CountDownLatch(1)
        val runtime =
          object : SimulatorRuntime by Runtime() {
            override fun availability(): SimulatorRuntime.Availability {
              check(Thread.currentThread() != caller) { "availability on the caller's thread" }
              return SimulatorRuntime.Availability.Ready
            }

            override fun isPrepared(apk: File) = false

            override fun prepare(apk: File) {
              check(Thread.currentThread() != caller) { "prepare on the caller's thread" }
              converted.countDown()
            }
          }
        val prewarm = SimulatorPrewarm(runtime, wanted = { emptyList() }, onLog = {})
        val a = apk("a.apk")
        prewarm.requestFirst(listOf(a))
        assertTrue(converted.await(10, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!prewarm.isReady(listOf(a)) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(prewarm.isReady(listOf(a)))
        prewarm.close()
      }
    }
}

private class SimulatorPrewarmFixture {
  val dir: Path = createTempDirectory()

  fun apk(name: String) = File(dir.toFile(), name).apply { writeText(name) }
}

private class Runtime : SimulatorRuntime {
  val prepared: MutableSet<File> = Collections.synchronizedSet(mutableSetOf())
  val prepares: MutableList<File> = Collections.synchronizedList(mutableListOf())
  var availability: SimulatorRuntime.Availability = SimulatorRuntime.Availability.Ready

  override fun availability() = availability

  override fun start(launch: SimulatorLaunch, onEvent: (SimulatorDevice, JsonObject) -> Unit) =
    error("not started")

  override fun isPrepared(apk: File) = apk in prepared

  override fun prepare(apk: File) {
    prepares += apk
    prepared += apk
  }
}

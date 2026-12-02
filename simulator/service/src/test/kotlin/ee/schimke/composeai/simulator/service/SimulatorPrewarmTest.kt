package ee.schimke.composeai.simulator.service

import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir

class SimulatorPrewarmTest {
  @TempDir lateinit var dir: Path

  private class Runtime : SimulatorRuntime {
    val prepared = mutableSetOf<File>()
    val prepares = mutableListOf<File>()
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

  private fun apk(name: String) = File(dir.toFile(), name).apply { writeText(name) }

  @Test
  fun `converts each wanted APK once, skipping converted and missing ones`() {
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

  @Test
  fun `a failure is logged and the rest still convert`() {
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

  @Test
  fun `nothing runs while the simulator is unavailable`() {
    val runtime = Runtime()
    runtime.availability = SimulatorRuntime.Availability.Unavailable("x", "not installed")
    val prewarm = SimulatorPrewarm(runtime, wanted = { listOf(apk("a.apk")) }, onLog = {})
    assertEquals(0, prewarm.pass())
    assertEquals(emptyList(), runtime.prepares)
    prewarm.close()
  }
}

package ee.schimke.composeai.leaks

import com.sun.management.HotSpotDiagnosticMXBean
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class LeakAnalysisTest {

  /** Stands in for core's `WatchedReference`: the fields the analysis reads, by name. */
  class Watched(referent: Any, @JvmField val description: String, @JvmField var retained: Boolean) :
    WeakReference<Any>(referent)

  class Screen

  class Released

  @Test
  fun findsTheRetainedReferentsPathFromAStaticField() {
    val leaked = Screen()
    leakedScreens += leaked
    val watches =
      listOf(
        Watched(leaked, "Activity received Activity#onDestroy() callback", retained = true),
        // Reachable, but not (yet) retained: not reported.
        Watched(Released().also { keep += it }, "not yet", retained = false),
      )
    val dir = Files.createTempDirectory("leaks")
    val hprof = dir.resolve("heap.hprof")
    try {
      ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
        .dumpHeap(hprof.toString(), true)

      val result = LeakAnalysis.analyze(hprof.toString(), Watched::class.java.name)

      assertNull(result["error"], "$result")
      assertEquals(1, result["retainedObjects"])
      @Suppress("UNCHECKED_CAST") val leaks = result["applicationLeaks"] as List<Map<String, Any?>>
      assertEquals(1, leaks.size, "$leaks")
      val leak = leaks.single()
      assertEquals(Screen::class.java.name, leak["className"])
      val trace = leak["trace"] as String
      assertTrue("leakedScreens" in trace, trace)
      assertTrue(
        (leak["leakingReason"] as String).contains("Activity received Activity#onDestroy()"),
        "$leak",
      )
    } finally {
      Files.deleteIfExists(hprof)
      Files.deleteIfExists(dir)
      watches.size
    }
  }

  companion object {
    @JvmField val leakedScreens = mutableListOf<Any>()
    @JvmField val keep = mutableListOf<Any>()
  }
}

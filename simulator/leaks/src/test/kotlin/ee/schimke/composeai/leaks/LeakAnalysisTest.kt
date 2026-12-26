package ee.schimke.composeai.leaks

import com.sun.management.HotSpotDiagnosticMXBean
import de.infix.testBalloon.framework.core.testSuite
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val LeakAnalysisTest by testSuite {
  test("finds the retained referents path from a static field") {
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
}

/** Stands in for core's `WatchedReference`: the fields the analysis reads, by name. */
private class Watched(referent: Any, val description: String, var retained: Boolean) :
  WeakReference<Any>(referent)

private class Screen

private class Released

private val leakedScreens = mutableListOf<Any>()

private val keep = mutableListOf<Any>()

package ee.schimke.composeai.leaks

import java.io.File
import shark.AndroidMetadataExtractor
import shark.AndroidObjectInspectors
import shark.AndroidReferenceMatchers
import shark.HeapAnalysisFailure
import shark.HeapAnalysisSuccess
import shark.HeapAnalyzer
import shark.HeapGraph
import shark.HprofHeapGraph.Companion.openHeapGraph
import shark.Leak
import shark.LeakingObjectFinder
import shark.LibraryLeak
import shark.MetadataExtractor
import shark.ObjectInspector
import shark.ObjectInspectors
import shark.OnAnalysisProgressListener

/**
 * The simulator's leak analysis: Shark, LeakCanary's analyzer, over a heap dump of the simulator
 * JVM, looking for the objects the simulator's `LeakDetector` watched and found still reachable.
 *
 * Loaded by `LeakDetector` in a class loader of its own (`lib-leaks/`), whose parent is the
 * platform's: what crosses back is `java.*` only, so the answer is a map of strings, numbers, lists
 * and maps rather than Shark's types.
 */
public object LeakAnalysis {

  /**
   * Analyses [hprof]. The leaking objects are the referents of [watchClass]'s instances (a
   * `WeakReference` subclass) whose `retained` field is true; each one's `description` says why it
   * was watched.
   *
   * @return `{applicationLeaks, libraryLeaks:
   *   [{signature, shortDescription, className, leakingReason, retainedBytes, retainedObjects, count, library, trace}],
   *   retainedObjects, analysisMillis}`, or `{error}` when Shark failed.
   */
  @JvmStatic
  public fun analyze(hprof: String, watchClass: String): Map<String, Any?> {
    val descriptions = HashMap<Long, String>()
    val finder = LeakingObjectFinder { graph -> retainedReferents(graph, watchClass, descriptions) }
    val watched = ObjectInspector { reporter ->
      descriptions[reporter.heapObject.objectId]?.let {
        reporter.leakingReasons += "the simulator's LeakDetector was watching it because $it"
      }
    }
    val analysis =
      File(hprof).openHeapGraph().use { graph ->
        // A simulator's heap has the sandbox's android.os.Build, which Android's matchers read;
        // a plain JVM's (this module's tests) has none.
        val android = graph.findClassByName("android.os.Build") != null
        HeapAnalyzer(OnAnalysisProgressListener.NO_OP)
          .analyze(
            heapDumpFile = File(hprof),
            graph = graph,
            leakingObjectFinder = finder,
            referenceMatchers =
              if (android) AndroidReferenceMatchers.appDefaults
              else AndroidReferenceMatchers.ignoredReferencesOnly,
            computeRetainedHeapSize = true,
            objectInspectors =
              (if (android) AndroidObjectInspectors.appDefaults else ObjectInspectors.jdkDefaults) +
                watched,
            metadataExtractor = if (android) AndroidMetadataExtractor else MetadataExtractor.NO_OP,
          )
      }
    return when (analysis) {
      is HeapAnalysisFailure -> mapOf("error" to analysis.exception.toString())
      is HeapAnalysisSuccess ->
        mapOf(
          "applicationLeaks" to analysis.applicationLeaks.map { describe(it) },
          "libraryLeaks" to analysis.libraryLeaks.map { describe(it) },
          "retainedObjects" to descriptions.size,
          "analysisMillis" to analysis.analysisDurationMillis,
        )
    }
  }

  /** The referents of [watchClass]'s retained instances, noting each one's description. */
  internal fun retainedReferents(
    graph: HeapGraph,
    watchClass: String,
    descriptions: MutableMap<Long, String>,
  ): Set<Long> {
    val ids = LinkedHashSet<Long>()
    for (heapClass in graph.classes) {
      if (heapClass.name != watchClass) continue
      for (instance in heapClass.instances) {
        if (instance[watchClass, "retained"]?.value?.asBoolean != true) continue
        val referent =
          instance["java.lang.ref.Reference", "referent"]?.value?.asNonNullObjectId ?: continue
        descriptions[referent] =
          instance[watchClass, "description"]?.value?.readAsJavaString().orEmpty()
        ids += referent
      }
    }
    return ids
  }

  private fun describe(leak: Leak): Map<String, Any?> {
    val first = leak.leakTraces.first()
    val leaking = first.leakingObject
    return linkedMapOf(
      "signature" to leak.signature,
      "shortDescription" to leak.shortDescription,
      "className" to leaking.className,
      "leakingReason" to leaking.leakingStatusReason,
      "retainedBytes" to leak.totalRetainedHeapByteSize,
      "retainedObjects" to leak.totalRetainedObjectCount,
      "count" to leak.leakTraces.size,
      "library" to (leak as? LibraryLeak)?.description,
      "trace" to first.toString(),
    )
  }
}

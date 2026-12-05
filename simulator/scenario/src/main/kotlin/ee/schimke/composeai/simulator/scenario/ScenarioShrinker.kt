package ee.schimke.composeai.simulator.scenario

import kotlinx.serialization.json.JsonObject

/**
 * Delta-debugging (ddmin) minimiser for a scenario's step list.
 *
 * Given a sequence of steps and a [reproduces] predicate (true when the candidate step list still
 * reproduces the target crash or failure), returns a 1-minimal subsequence that still satisfies
 * [reproduces]. Keeps the final assertion step anchored when [keepLast] is true.
 */
object ScenarioShrinker {

  fun shrink(
    steps: List<JsonObject>,
    keepLast: Boolean = false,
    reproduces: (List<JsonObject>) -> Boolean,
  ): List<JsonObject> {
    if (steps.size <= 1) return steps
    if (keepLast) {
      val prefix = steps.dropLast(1)
      val tail = steps.last()
      val reducedPrefix = ddmin(prefix) { candidate -> reproduces(candidate + tail) }
      return reducedPrefix + tail
    }
    return ddmin(steps, reproduces)
  }

  private fun ddmin(
    items: List<JsonObject>,
    test: (List<JsonObject>) -> Boolean,
  ): List<JsonObject> {
    var current = items
    var n = 2
    while (current.size >= 2) {
      val chunkSize = (current.size + n - 1) / n
      var reduced = false
      // 1. Try keeping only one chunk (fast collapse for long prefixes).
      var i = 0
      while (i < current.size) {
        val end = minOf(i + chunkSize, current.size)
        val subset = current.subList(i, end)
        if (subset.isNotEmpty() && subset.size < current.size && test(subset)) {
          current = subset.toList()
          n = 2
          reduced = true
          break
        }
        i = end
      }
      if (reduced) continue

      // 2. Try removing one chunk (complement).
      i = 0
      while (i < current.size) {
        val end = minOf(i + chunkSize, current.size)
        val complement = current.subList(0, i) + current.subList(end, current.size)
        if (complement.size < current.size && test(complement)) {
          current = complement
          n = maxOf(n - 1, 2)
          reduced = true
          break
        }
        i = end
      }
      if (reduced) continue

      if (n >= current.size) break
      n = minOf(current.size, n * 2)
    }
    return current
  }
}

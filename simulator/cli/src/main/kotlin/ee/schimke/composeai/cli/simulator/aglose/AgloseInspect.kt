package ee.schimke.composeai.cli.simulator.aglose

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `composition` and `theme`, over apksim's `ui tree` and `ui theme`.
 *
 * apksim's tree is of layout nodes, each naming the innermost composable call it came from, with a
 * table of the calls and their callers: the simulator's is of the calls, each with what its layouts
 * take of the screen. A call's file and line are where it is made, and so is its package: a library
 * composable that the app calls counts as the app's.
 *
 * apksim records the composables' names only once asked, for what is composed from then on, so the
 * first `composition` of a launch has none until the screen is made again.
 */
internal class AgloseInspect(private val app: () -> AgloseApp) {
  private var countingSince = 0L

  fun handle(cmd: String, request: JsonObject): JsonObject =
    if (cmd == "theme") Json.parseToJsonElement(app().plugin(PLUGIN, "theme")).jsonObject
    else composition(request)

  /** On each start of the app: it counts nothing yet. */
  fun started() {
    countingSince = 0
  }

  private fun ask(command: String): JsonObject =
    Json.parseToJsonElement(app().command(command)).jsonObject

  private fun composition(request: JsonObject): JsonObject {
    when (request.boolean("count")) {
      true -> {
        ask("ui recompositions on")
        ask("ui recompositions reset")
        countingSince = System.currentTimeMillis()
      }
      false -> {
        ask("ui recompositions off")
        countingSince = 0
      }
      null -> {}
    }
    var tree = ask(TREE)
    if (tree.state("names") == "off") {
      ask("ui names on")
      tree = ask(TREE)
    }
    // The names of a new screen are read a slice at a time.
    val giveUp = System.nanoTime() + NAMES_NANOS
    while (tree.getValue("compose").jsonObject.boolean("namesPending") == true) {
      if (System.nanoTime() > giveUp) break
      Thread.sleep(50)
      tree = ask(TREE)
    }
    return composition(tree, countingSince.takeIf { it > 0 })
  }

  /** One composable call, with those made in it. */
  private class Call(val of: JsonObject?, val id: String) {
    val inside = LinkedHashMap<String, Call>()
    var bounds: IntArray? = null

    fun add(box: IntArray) {
      if (box[2] <= box[0] || box[3] <= box[1]) return
      val b = bounds
      bounds =
        if (b == null) box
        else
          intArrayOf(
            minOf(b[0], box[0]),
            minOf(b[1], box[1]),
            maxOf(b[2], box[2]),
            maxOf(b[3], box[3]),
          )
    }
  }

  companion object {
    val FIELDS = mapOf("composition" to setOf("count", "display"), "theme" to setOf("display"))

    private const val TREE = "ui tree"
    private const val NAMES_NANOS = 2_000_000_000L
    private val LIBRARIES =
      listOf(
        "androidx.",
        "kotlin.",
        "kotlinx.",
        "com.google.accompanist.",
        "com.google.android.material.",
        "com.google.maps.android.",
        "coil.",
        "coil3.",
        "com.airbnb.lottie.",
      )

    private fun JsonObject.state(key: String) = this["compose"]?.jsonObject?.string(key)

    /** The `composition` answer that apksim's [tree] makes. */
    fun composition(tree: JsonObject, countingSince: Long?): JsonObject {
      val roots = mutableListOf<JsonObject>()
      var hosts = 0
      fun views(node: JsonObject) {
        // A window or a view that is not shown has nothing on screen.
        if (node.string("visibility") != null) return
        node["compose"]
          ?.takeIf { node.string("type") == "view" }
          ?.let {
            hosts++
            host(node, it.jsonObject)?.let(roots::add)
          }
        node.children().forEach(::views)
      }
      tree.getValue("windows").jsonArray.forEach { views(it.jsonObject) }
      return buildJsonObject {
        put("roots", JsonArray(roots))
        put("counting", countingSince != null)
        countingSince?.let { put("countingSince", it) }
        put("named", roots.isNotEmpty())
        if (roots.isEmpty() && hosts > 0) {
          put(
            "note",
            tree.getValue("compose").jsonObject.string("namesNote")
              ?: "composables are named from now on: `recreate` for the current screen",
          )
        }
      }
    }

    private fun JsonObject.children(): List<JsonObject> =
      this["children"]?.jsonArray?.map(JsonElement::jsonObject).orEmpty()

    private fun JsonObject.box(): IntArray =
      getValue("bounds").jsonArray.map { it.jsonPrimitive.int }.toIntArray()

    private fun host(view: JsonObject, compose: JsonObject): JsonObject? {
      val calls = compose["calls"]?.jsonObject ?: return null
      val counts = compose["counts"]?.jsonObject
      val top = Call(null, "")
      fun place(id: String): Call? {
        // Outermost first; a caller that is not in the table ends the chain.
        val chain = generateSequence(id) { calls[it]?.jsonObject?.string("parent") }
        val known = chain.takeWhile { it in calls }.take(MAX_DEPTH).toList().asReversed()
        if (known.isEmpty()) return null
        return known.fold(top) { of, one ->
          of.inside.getOrPut(one) { Call(calls.getValue(one).jsonObject, one) }
        }
      }
      fun walk(node: JsonObject) {
        // An AndroidView's own content is views, and a Compose view in it is a root of its own.
        if (node.string("type") != "compose" || node.boolean("placed") == false) return
        if (node.boolean("attached") == false) return
        node.string("call")?.let(::place)?.add(node.box())
        node.children().forEach(::walk)
      }
      view.children().forEach(::walk)
      val children = json(top, counts)
      if (children.isEmpty()) return null
      return buildJsonObject {
        put("name", view.string("class")?.substringAfterLast('.'))
        put("view", true)
        put("bounds", view.getValue("bounds"))
        put("children", JsonArray(children))
      }
    }

    private fun json(of: Call, counts: JsonObject?): List<JsonObject> =
      of.inside.values.flatMap {
        val children = json(it, counts)
        it.inside.values.forEach { child -> child.bounds?.let(it::add) }
        val bounds = it.bounds ?: return@flatMap emptyList()
        val call = it.of!!
        // A lambda or a call the compiler left no name for: what it makes is its caller's.
        val name = call.string("name") ?: return@flatMap children
        listOf(
          buildJsonObject {
            put("name", name)
            call["file"]?.let { file -> put("file", file) }
            call["line"]?.let { line -> put("line", line) }
            call.string("pkg")?.let { pkg ->
              put("package", pkg)
              if (LIBRARIES.any { "$pkg.".startsWith(it) }) put("lib", true)
            }
            put("key", it.id)
            // One that has not composed since counting began is in no count.
            if (counts != null && call.boolean("scope") == true) {
              put("count", counts[it.id]?.jsonArray?.firstOrNull() ?: JsonPrimitive(0))
            }
            put("bounds", buildJsonArray { bounds.forEach { n -> add(JsonPrimitive(n)) } })
            if (children.isNotEmpty()) put("children", JsonArray(children))
          },
        )
      }

    const val PLUGIN = "inspect"
    /** The system property with which its StrictMode is on before the app's code runs. */
    const val STRICT = "composeai.simulator.strictMode"
    private const val MAX_DEPTH = 600
  }
}

package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.SimulatorRuntimeSupport
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The `leaks` command and `leaks` events: apksim says which closed activities the app still holds
 * and dumps its heap, and the simulator's own analyzer (Shark, `lib-leaks/`) finds in the dump what
 * holds them, on this side.
 */
internal class AgloseLeaks(
  private val event: (JsonObject) -> Unit,
  /** The dump at the path, and the class whose instances mark what leaked, to what was found. */
  private val analyzer: (String, String) -> Map<String, Any?> = ::analyze,
  /** `--detect-leaks`: look without being asked. */
  private val auto: Boolean = false,
  private val app: () -> AgloseApp,
) {
  /** Application leaks found so far, by signature. */
  private val leaks = LinkedHashMap<String, JsonObject>()
  private var analyses = 0
  private var libraryLeaks = 0
  private var last: JsonObject? = null
  @Volatile private var analyzing = false
  private var tried = emptySet<JsonElement?>()
  /** One dump at a time. */
  private val dumping = Any()

  fun handle(request: JsonObject): JsonObject =
    when (val op = request.string("op") ?: "status") {
      "status" -> status(ask("leaks"))
      "analyze" -> {
        val hprof = request.string("hprof")
        if (request.boolean("wait") == true) {
          analyze(hprof)
        } else {
          val state = ask("leaks")
          if (!analyzing) begin(hprof)
          status(state)
        }
      }
      "clear" -> {
        ask("leaks clear")
        synchronized(this) {
          leaks.clear()
          analyses = 0
          libraryLeaks = 0
          last = null
        }
        buildJsonObject { put("cleared", true) }
      }
      else -> throw IllegalArgumentException("leaks op is status, analyze or clear, not $op")
    }

  /** Called again and again with [auto]: analyses once something more is retained. */
  fun look() {
    if (analyzing) return
    val retained = ask("leaks").getValue("retained").jsonArray.map { it.jsonObject["key"] }.toSet()
    // Those that a failed analysis left are not tried again on their own.
    if (tried.containsAll(retained)) return
    tried = retained
    begin(null)
  }

  /** On a thread of its own: requests are answered meanwhile. */
  private fun begin(hprof: String?) {
    analyzing = true
    val of = app()
    thread(isDaemon = true, name = "aglose-leaks") { analyze(hprof, of) }
  }

  private fun ask(command: String, of: AgloseApp = app()): JsonObject =
    Json.parseToJsonElement(of.plugin(AgloseInspect.PLUGIN, command)).jsonObject

  @Synchronized
  private fun status(state: JsonObject) = buildJsonObject {
    put("auto", auto)
    put("analyzing", analyzing)
    put("pending", state.getValue("pending"))
    put("retained", state.getValue("retained"))
    put("analyses", analyses)
    put("leaks", JsonArray(leaks.values.toList()))
    put("libraryLeaks", libraryLeaks)
    put("last", last ?: JsonNull)
  }

  /** What was found, or why nothing was; the `leaks` event says the same. */
  private fun analyze(keep: String?, of: AgloseApp = app()): JsonObject {
    analyzing = true
    val result =
      try {
        synchronized(dumping) { dumped(keep, of) }
      } catch (e: Exception) {
        buildJsonObject {
          put("analyzed", false)
          put("error", e.message ?: "$e")
        }
      } finally {
        analyzing = false
      }
    event(JsonObject(mapOf("event" to JsonPrimitive("leaks")) + result))
    return result
  }

  private fun dumped(keep: String?, of: AgloseApp): JsonObject {
    val folder = if (keep == null) Files.createTempDirectory("aglose-leaks-").toFile() else null
    try {
      val file = keep?.let { File(it).absoluteFile } ?: File(folder, "heap.hprof")
      val path = file.path.replace("%", "%25").replace(" ", "%20")
      // The dump waits for the youngest to be late, and nothing else is answered during it: so wait
      // here for most of that. A file of an earlier analysis goes.
      val giveUp = System.nanoTime() + PENDING_NANOS
      while (ask("leaks", of).int("pending") != 0 && System.nanoTime() < giveUp) Thread.sleep(250)
      val dump = ask("leaks dump $path replace", of)
      if (dump.string("path") == null) {
        return buildJsonObject {
          put("analyzed", false)
          put(
            "reason",
            if (analyses == 0) "nothing retained"
            else "nothing retained since the last analysis (`leaks` lists the leaks found)",
          )
        }
      }
      val found = json(analyzer(file.path, dump.required("watchClass"))).jsonObject
      val failed = "error" in found
      // What an analysis saw is not reported again by the next; a failed one can be tried again.
      if (!failed) ask("leaks clear retained", of)
      val result =
        JsonObject(
          found +
            buildJsonObject {
              put("analyzed", !failed)
              put("dumpMillis", dump.getValue("ms"))
              if (keep != null) put("heapDump", file.path)
            },
        )
      record(result)
      return result
    } finally {
      folder?.deleteRecursively()
    }
  }

  @Synchronized
  private fun record(result: JsonObject) {
    analyses++
    last = result
    for (leak in result["applicationLeaks"]?.jsonArray.orEmpty().map(JsonElement::jsonObject)) {
      val signature = leak.required("signature")
      val before = leaks[signature]?.int("count") ?: 0
      leaks[signature] = buildJsonObject {
        for (key in listOf("signature", "shortDescription", "className", "retainedBytes")) {
          leak[key]?.let { put(key, it) }
        }
        put("count", before + (leak.int("count") ?: 1))
      }
    }
    libraryLeaks += result["libraryLeaks"]?.jsonArray?.size ?: 0
  }

  companion object {
    val FIELDS = mapOf("leaks" to setOf("op", "wait", "hprof"))
    const val DETECT = "--detect-leaks"
    const val EVERY_MS = 2_000L
    private const val PENDING_NANOS = 10_000_000_000L

    private const val ANALYSIS = "ee.schimke.composeai.leaks.LeakAnalysis"

    private val analysis by lazy {
      val jars = SimulatorRuntimeSupport.locateSidecarJars("lib-leaks")
      check(jars.isNotEmpty()) { "no leak analyzer: this install has no lib-leaks/" }
      // A loader of its own, as in the simulator: Shark's Kotlin and Okio are not the CLI's.
      URLClassLoader(
          "leak-analysis",
          jars.map { it.toURI().toURL() }.toTypedArray(),
          ClassLoader.getPlatformClassLoader(),
        )
        .loadClass(ANALYSIS)
        .getMethod("analyze", String::class.java, String::class.java)
    }

    @Suppress("UNCHECKED_CAST")
    private fun analyze(hprof: String, watchClass: String): Map<String, Any?> =
      try {
        analysis.invoke(null, hprof, watchClass) as Map<String, Any?>
      } catch (e: InvocationTargetException) {
        throw e.cause as? Exception ?: e
      }

    private fun json(value: Any?): JsonElement =
      when (value) {
        null -> JsonNull
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> "$k" to json(v) })
        is List<*> -> JsonArray(value.map(::json))
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        else -> JsonPrimitive("$value")
      }
  }
}

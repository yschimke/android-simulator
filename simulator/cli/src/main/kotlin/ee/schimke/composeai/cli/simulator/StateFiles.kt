package ee.schimke.composeai.cli.simulator

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * `--state <file>`: reads a device's preconfigured state (JSON or YAML, the subset
 * [ScenarioRunner.MiniYamlParser] reads) and merges any number of them into the one JSON document
 * the simulator's JVM takes as `-Dcomposeai.simulator.state` (`LaunchState` in `:simulator-core`).
 *
 * Each top-level key but the metadata (`schema`, `name`, `description`) is a control-channel
 * command and its value one object of arguments or a list of them. Merging concatenates each key's
 * entries in file order, so the last file has the last word without losing what an earlier one set.
 *
 * Two keys are resolved here, never by the simulator:
 * - `include`: a path or a list of paths, relative to the including file, merged before the file's
 *   own sections (so the including file wins). A cycle is an error.
 * - `devices`: a map from a device's name (`phone`, `watch`, an `--app` device) to sections for
 *   that device alone, applied after the shared ones. [forDevice] picks them for one simulator JVM.
 */
internal object StateFiles {
  const val SCHEMA = "android-simulator-state/v1"
  private val METADATA = setOf("schema", "name", "description")
  private const val INCLUDE = "include"
  private const val DEVICES = "devices"

  /** Sections in order: each command's entries, concatenated across files. */
  private class Merged {
    val sections = LinkedHashMap<String, MutableList<JsonElement>>()
    val devices = LinkedHashMap<String, Merged>()
    val names = mutableListOf<String>()

    fun toJson(): JsonObject {
      val out = LinkedHashMap<String, JsonElement>()
      out["schema"] = JsonPrimitive(SCHEMA)
      if (names.isNotEmpty()) out["name"] = JsonPrimitive(names.joinToString(" + "))
      for ((key, entries) in sections) out[key] = JsonArray(entries)
      if (devices.isNotEmpty()) {
        out[DEVICES] = JsonObject(devices.mapValues { (_, d) -> JsonObject(d.sectionsJson()) })
      }
      return JsonObject(out)
    }

    fun sectionsJson(): Map<String, JsonElement> = sections.mapValues { JsonArray(it.value) }
  }

  /**
   * The merged document as compact JSON (its `devices` kept for [forDevice]), or null for no files.
   * Fails with a message naming the file.
   */
  fun merge(files: List<File>): String? {
    if (files.isEmpty()) return null
    val merged = Merged()
    for (file in files) {
      if (!file.isFile) throw IllegalArgumentException("no such --state file: $file")
      addFile(file.absoluteFile.normalize(), merged, ArrayDeque())
    }
    return Json.encodeToString(JsonObject.serializer(), merged.toJson())
  }

  /**
   * [state] (from [merge]) for the simulator JVM of [device]: the shared sections, then that
   * device's, with `devices` gone. Null stays null.
   */
  fun forDevice(state: String?, device: String): String? {
    if (state == null) return null
    val root = Json.parseToJsonElement(state) as JsonObject
    val devices = root[DEVICES] as? JsonObject
    if (devices == null) return state
    val out = LinkedHashMap<String, JsonElement>()
    for ((key, value) in root) if (key != DEVICES) out[key] = value
    val own = devices[device] as? JsonObject
    if (own != null) {
      for ((key, value) in own) {
        val before = (out[key] as? JsonArray).orEmpty()
        out[key] = JsonArray(before + (value as JsonArray))
      }
    }
    return Json.encodeToString(JsonObject.serializer(), JsonObject(out))
  }

  private fun addFile(file: File, into: Merged, stack: ArrayDeque<File>) {
    if (file in stack) {
      throw IllegalArgumentException(
        "--state include cycle: ${(stack + file).joinToString(" -> ") { it.name }}",
      )
    }
    if (!file.isFile) {
      val from = stack.lastOrNull()?.let { " (included from $it)" }.orEmpty()
      throw IllegalArgumentException("no such --state file: $file$from")
    }
    val root =
      try {
        parse(file.readText(), json = file.extension.equals("json", ignoreCase = true))
      } catch (e: Exception) {
        throw IllegalArgumentException("--state $file: ${e.message}", e)
      }
    val schema = (root["schema"] as? JsonPrimitive)?.contentOrNull ?: SCHEMA
    require(schema == SCHEMA) { "--state $file: schema '$schema' is not $SCHEMA" }
    stack.addLast(file)
    for (included in includes(root, file)) addFile(included, into, stack)
    stack.removeLast()
    (root["name"] as? JsonPrimitive)?.contentOrNull?.let { into.names += it }
    addSections(root, into, file, allowDevices = true)
  }

  private fun includes(root: JsonObject, file: File): List<File> {
    val value = root[INCLUDE] ?: return emptyList()
    val paths =
      when (value) {
        is JsonPrimitive -> listOf(value.content)
        is JsonArray ->
          value.map {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
              ?: throw IllegalArgumentException("--state $file: include takes paths")
          }
        else -> throw IllegalArgumentException("--state $file: include takes a path or a list")
      }
    return paths.map { path ->
      val f = File(path)
      (if (f.isAbsolute) f else File(file.parentFile, path)).absoluteFile.normalize()
    }
  }

  private fun addSections(root: JsonObject, into: Merged, file: File, allowDevices: Boolean) {
    for ((key, value) in root) {
      if (key in METADATA || key == INCLUDE) continue
      if (key == DEVICES) {
        require(allowDevices) { "--state $file: devices cannot nest" }
        val devices =
          value as? JsonObject
            ?: throw IllegalArgumentException("--state $file: devices must map names to sections")
        for ((device, sections) in devices) {
          val obj =
            sections as? JsonObject
              ?: throw IllegalArgumentException(
                "--state $file: devices.$device must be a map of sections",
              )
          addSections(obj, into.devices.getOrPut(device) { Merged() }, file, allowDevices = false)
        }
        continue
      }
      val entries = into.sections.getOrPut(key) { mutableListOf() }
      when (value) {
        is JsonObject -> entries += value
        is JsonArray ->
          value.forEach {
            require(it is JsonObject) {
              "--state $file: section '$key' must be an object or a list of objects"
            }
            entries += it
          }
        else ->
          throw IllegalArgumentException(
            "--state $file: section '$key' must be an object or a list of objects",
          )
      }
    }
  }

  internal fun parse(text: String, json: Boolean): JsonObject =
    if (json || text.trimStart().startsWith("{")) {
      Json.parseToJsonElement(text) as? JsonObject
        ?: throw IllegalArgumentException("the document must be an object")
    } else {
      ScenarioRunner.MiniYamlParser.parseObject(text)
    }
}

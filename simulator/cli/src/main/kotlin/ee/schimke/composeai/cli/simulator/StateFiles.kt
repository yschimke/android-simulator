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
 */
internal object StateFiles {
  const val SCHEMA = "android-simulator-state/v1"
  private val METADATA = setOf("schema", "name", "description")

  /**
   * The merged document as compact JSON, or null for no files. Fails with a message naming the
   * file.
   */
  fun merge(files: List<File>): String? {
    if (files.isEmpty()) return null
    val merged = LinkedHashMap<String, MutableList<JsonElement>>()
    val names = mutableListOf<String>()
    for (file in files) {
      if (!file.isFile) throw IllegalArgumentException("no such --state file: $file")
      val root =
        try {
          parse(file.readText(), json = file.extension.equals("json", ignoreCase = true))
        } catch (e: Exception) {
          throw IllegalArgumentException("--state $file: ${e.message}", e)
        }
      val schema = (root["schema"] as? JsonPrimitive)?.contentOrNull ?: SCHEMA
      require(schema == SCHEMA) { "--state $file: schema '$schema' is not $SCHEMA" }
      (root["name"] as? JsonPrimitive)?.contentOrNull?.let { names += it }
      for ((key, value) in root) {
        if (key in METADATA) continue
        val entries = merged.getOrPut(key) { mutableListOf() }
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
    val out = LinkedHashMap<String, JsonElement>()
    out["schema"] = JsonPrimitive(SCHEMA)
    if (names.isNotEmpty()) out["name"] = JsonPrimitive(names.joinToString(" + "))
    for ((key, entries) in merged) out[key] = JsonArray(entries)
    return Json.encodeToString(JsonObject.serializer(), JsonObject(out))
  }

  internal fun parse(text: String, json: Boolean): JsonObject =
    if (json || text.trimStart().startsWith("{")) {
      Json.parseToJsonElement(text) as? JsonObject
        ?: throw IllegalArgumentException("the document must be an object")
    } else {
      ScenarioRunner.MiniYamlParser.parseObject(text)
    }
}

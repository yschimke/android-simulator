package ee.schimke.composeai.simulator.scenario

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Serializes scenario and `--state` fixture JSON structures to clean, readable YAML compatible with
 * [ScenarioRunner.MiniYamlParser].
 */
object ScenarioYaml {

  private val SAFE_UNQUOTED = Regex("""^[A-Za-z0-9._/@+-][A-Za-z0-9 .:_/@+-]*$""")
  private val RESERVED_WORDS = setOf("true", "false", "null", "yes", "no", "on", "off", "~")

  /** Renders a complete scenario YAML document. */
  fun renderScenario(
    name: String,
    steps: List<JsonObject>,
    statePath: String? = null,
    launch: JsonObject? = null,
  ): String = buildString {
    append("name: ").append(formatScalar(JsonPrimitive(name))).append('\n')
    if (!statePath.isNullOrBlank()) {
      append("state: ").append(formatScalar(JsonPrimitive(statePath))).append('\n')
    }
    if (launch != null && launch.isNotEmpty()) {
      append("launch:\n")
      writeObject(this, launch, indent = 2)
    }
    if (steps.isEmpty()) {
      // Inline: the scenario parser reads a flow list only after its key.
      append("steps: []\n")
    } else {
      append("steps:\n")
      for (step in steps) {
        writeListItem(this, step, indent = 2)
      }
    }
  }

  /** Renders a `--state` fixture YAML document (`android-simulator-state/v1`). */
  fun renderState(name: String, sections: Map<String, JsonElement>): String = buildString {
    append("schema: android-simulator-state/v1\n")
    append("name: ").append(formatScalar(JsonPrimitive(name))).append('\n')
    for ((key, value) in sections) {
      writeEntry(this, key, value, indent = 0)
    }
  }

  private fun writeObject(sb: StringBuilder, obj: JsonObject, indent: Int) {
    for ((key, value) in obj) {
      writeEntry(sb, key, value, indent)
    }
  }

  private fun writeEntry(sb: StringBuilder, key: String, value: JsonElement, indent: Int) {
    repeat(indent) { sb.append(' ') }
    sb.append(key).append(':')
    when (value) {
      is JsonPrimitive,
      is JsonNull -> sb.append(' ').append(formatScalar(value)).append('\n')
      is JsonObject -> {
        if (value.isEmpty()) {
          sb.append(" {}\n")
        } else if (isInlineable(value)) {
          sb.append(' ').append(formatInlineObject(value)).append('\n')
        } else {
          sb.append('\n')
          writeObject(sb, value, indent + 2)
        }
      }
      is JsonArray -> {
        if (value.isEmpty()) {
          sb.append(" []\n")
        } else if (value.all { it is JsonPrimitive || it is JsonNull } && value.size <= 6) {
          sb.append(" [").append(value.joinToString(", ") { formatScalar(it) }).append("]\n")
        } else {
          sb.append('\n')
          for (item in value) {
            writeListItem(sb, item, indent + 2)
          }
        }
      }
    }
  }

  private fun writeListItem(sb: StringBuilder, item: JsonElement, indent: Int) {
    repeat(indent) { sb.append(' ') }
    when (item) {
      is JsonPrimitive,
      is JsonNull -> sb.append("- ").append(formatScalar(item)).append('\n')
      is JsonObject -> {
        if (item.isEmpty()) {
          sb.append("- {}\n")
          return
        }
        val entries = item.entries.toList()
        val (firstKey, firstVal) = entries.first()
        sb.append("- ").append(firstKey).append(':')
        when (firstVal) {
          is JsonPrimitive,
          is JsonNull -> sb.append(' ').append(formatScalar(firstVal)).append('\n')
          is JsonObject -> {
            if (firstVal.isEmpty()) {
              sb.append(" {}\n")
            } else if (isInlineable(firstVal)) {
              sb.append(' ').append(formatInlineObject(firstVal)).append('\n')
            } else {
              sb.append('\n')
              writeObject(sb, firstVal, indent + 4)
            }
          }
          is JsonArray -> {
            if (firstVal.isEmpty()) {
              sb.append(" []\n")
            } else if (
              firstVal.all { it is JsonPrimitive || it is JsonNull } && firstVal.size <= 6
            ) {
              sb.append(" [").append(firstVal.joinToString(", ") { formatScalar(it) }).append("]\n")
            } else {
              sb.append('\n')
              for (el in firstVal) writeListItem(sb, el, indent + 4)
            }
          }
        }
        for (i in 1 until entries.size) {
          val (k, v) = entries[i]
          writeEntry(sb, k, v, indent + 2)
        }
      }
      is JsonArray -> {
        sb.append("- [").append(item.joinToString(", ") { formatScalar(it) }).append("]\n")
      }
    }
  }

  private fun isInlineable(obj: JsonObject): Boolean =
    obj.size <= 4 &&
      obj.values.all { it is JsonPrimitive || it is JsonNull } &&
      obj.entries.sumOf { it.key.length + it.value.toString().length } <= 80

  private fun formatInlineObject(obj: JsonObject): String =
    "{ " + obj.entries.joinToString(", ") { (k, v) -> "$k: ${formatScalar(v)}" } + " }"

  internal fun formatScalar(el: JsonElement): String {
    if (el is JsonNull) return "null"
    if (el !is JsonPrimitive) return el.toString()
    if (!el.isString) return el.content
    val s = el.content
    if (
      s.isNotEmpty() &&
        s == s.trim() &&
        s.lowercase() !in RESERVED_WORDS &&
        s.toDoubleOrNull() == null &&
        !s.contains(": ") &&
        !s.endsWith(":") &&
        !s.startsWith("#") &&
        SAFE_UNQUOTED.matches(s)
    ) {
      return s
    }
    return "\"" +
      s.replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t") +
      "\""
  }
}

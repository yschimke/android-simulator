package ee.schimke.composeai.cli.simulator

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Parses a Play Data Safety declaration (CSV or JSON) and compares it with the Data Safety
 * categories and data types observed during a privacy audit run.
 */
internal object DataSafetyDeclaration {

  data class Entry(
    val category: String,
    val dataType: String,
    val collected: Boolean = true,
    val shared: Boolean = false,
  )

  data class ObservedItem(
    val category: String,
    val dataType: String,
    val sent: Boolean,
    val sdks: List<String>,
    val destinations: List<String>,
  )

  data class Comparison(
    val declaredFile: String,
    val declared: List<Entry>,
    val undeclared: List<ObservedItem>,
    val declaredButNotObserved: List<Entry>,
    val matched: List<ObservedItem>,
  )

  fun parse(file: File): List<Entry> {
    val text = file.readText().trim()
    if (text.isEmpty()) return emptyList()
    return if (
      file.extension.equals("json", ignoreCase = true) ||
        text.startsWith("{") ||
        text.startsWith("[")
    ) {
      parseJson(text)
    } else {
      parseCsv(text)
    }
  }

  fun compare(
    declaredFile: String,
    declared: List<Entry>,
    observed: List<ObservedItem>,
  ): Comparison {
    val undeclared = mutableListOf<ObservedItem>()
    val matched = mutableListOf<ObservedItem>()
    val matchedDeclaredIndices = mutableSetOf<Int>()

    for (item in observed) {
      if (!item.sent) continue
      val idx = declared.indexOfFirst { d -> (d.collected || d.shared) && matches(d, item) }
      if (idx >= 0) {
        matched += item
        matchedDeclaredIndices += idx
      } else {
        undeclared += item
      }
    }
    val notObserved = declared.filterIndexed { index, entry ->
      (entry.collected || entry.shared) && index !in matchedDeclaredIndices
    }
    return Comparison(
      declaredFile = declaredFile,
      declared = declared,
      undeclared = undeclared,
      declaredButNotObserved = notObserved,
      matched = matched,
    )
  }

  private fun matches(declared: Entry, observed: ObservedItem): Boolean {
    val dCat = norm(declared.category)
    val oCat = norm(observed.category)
    if (dCat != oCat) return false
    val dType = norm(declared.dataType)
    val oType = norm(observed.dataType)
    if (dType.isEmpty() || dType == "*" || dType == dCat) return true
    if (dType == oType) return true
    // Play Data Safety treats Advertising ID / Android ID / IMEI under "Device or other IDs".
    if (oCat == "deviceorotherids" && dType == "deviceorotherids") return true
    return dType.contains(oType) || oType.contains(dType)
  }

  private fun norm(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]"), "")

  private fun parseJson(text: String): List<Entry> {
    val root = Json.parseToJsonElement(text)
    val out = mutableListOf<Entry>()
    when (root) {
      is JsonArray -> parseJsonArray(root, out)
      is JsonObject -> {
        val listEl = root["dataSafety"] ?: root["declared"] ?: root["entries"] ?: root["collected"]
        if (listEl is JsonArray) {
          parseJsonArray(listEl, out)
        }
        val categories = root["categories"]
        if (categories is JsonObject) {
          for ((cat, value) in categories) {
            when (value) {
              is JsonArray -> {
                if (value.isEmpty()) {
                  out += Entry(cat, cat)
                } else {
                  for (el in value) {
                    val dt = (el as? JsonPrimitive)?.contentOrNull ?: continue
                    out += Entry(cat, dt)
                  }
                }
              }
              is JsonPrimitive -> {
                if (value.booleanOrNull == true) out += Entry(cat, cat)
              }
              else -> {}
            }
          }
        }
      }
      else -> {}
    }
    return out
  }

  private fun parseJsonArray(array: JsonArray, out: MutableList<Entry>) {
    for (el in array) {
      when (el) {
        is JsonPrimitive -> {
          val s = el.contentOrNull?.trim().orEmpty()
          if (s.isNotEmpty()) out += Entry(s, s)
        }
        is JsonObject -> {
          val cat = (el["category"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
          val dt =
            (el["dataType"] as? JsonPrimitive)?.contentOrNull?.trim()
              ?: (el["data_type"] as? JsonPrimitive)?.contentOrNull?.trim()
              ?: cat
          val collected = (el["collected"] as? JsonPrimitive)?.booleanOrNull ?: true
          val shared = (el["shared"] as? JsonPrimitive)?.booleanOrNull ?: false
          if (cat.isNotEmpty()) out += Entry(cat, dt, collected = collected, shared = shared)
        }
        else -> {}
      }
    }
  }

  private fun parseCsv(text: String): List<Entry> {
    val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    if (lines.isEmpty()) return emptyList()
    val header = splitCsvLine(lines.first()).map { it.lowercase().trim() }
    val out = mutableListOf<Entry>()

    // Google Play Console Data Safety CSV export format: Question ID, Response ID, Response value
    if (header.size >= 3 && header[0].contains("question") && header[1].contains("response")) {
      for (line in lines.drop(1)) {
        val cols = splitCsvLine(line)
        if (cols.size < 3) continue
        val qid = cols[0].trim()
        val value = cols[2].trim()
        if (!value.equals("true", ignoreCase = true) && !value.equals("yes", ignoreCase = true)) {
          continue
        }
        PLAY_CONSOLE_QUESTION_MAP[qid]?.let { (cat, dt) ->
          out += Entry(cat, dt, collected = true, shared = qid.contains("SHARED"))
        }
      }
      return out.distinctBy { norm(it.category) to norm(it.dataType) }
    }

    // Simple CSV: category,data_type[,collected[,shared]]
    val hasHeader =
      header.firstOrNull()?.contains("category") == true ||
        header.getOrNull(1)?.contains("type") == true
    val dataLines = if (hasHeader) lines.drop(1) else lines
    for (line in dataLines) {
      val cols = splitCsvLine(line)
      if (cols.isEmpty()) continue
      val cat = cols[0].trim()
      if (cat.isEmpty()) continue
      val dt = cols.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: cat
      val collected =
        cols.getOrNull(2)?.trim()?.let { !it.equals("false", ignoreCase = true) } ?: true
      val shared = cols.getOrNull(3)?.trim()?.equals("true", ignoreCase = true) ?: false
      out += Entry(cat, dt, collected = collected, shared = shared)
    }
    return out
  }

  private fun splitCsvLine(line: String): List<String> {
    val result = mutableListOf<String>()
    val cur = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
      val c = line[i]
      when {
        c == '"' -> {
          if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
            cur.append('"')
            i++
          } else {
            inQuotes = !inQuotes
          }
        }
        c == ',' && !inQuotes -> {
          result += cur.toString()
          cur.setLength(0)
        }
        else -> cur.append(c)
      }
      i++
    }
    result += cur.toString()
    return result
  }

  private val PLAY_CONSOLE_QUESTION_MAP: Map<String, Pair<String, String>> =
    mapOf(
      "PSL_DATA_TYPES_LOCATION:PSL_PRECISE_LOCATION" to ("Location" to "Precise location"),
      "PSL_DATA_TYPES_LOCATION:PSL_APPROX_LOCATION" to ("Location" to "Approximate location"),
      "PSL_DATA_TYPES_PERSONAL:PSL_NAME" to ("Personal info" to "Name"),
      "PSL_DATA_TYPES_PERSONAL:PSL_EMAIL" to ("Personal info" to "Email address"),
      "PSL_DATA_TYPES_PERSONAL:PSL_PHONE" to ("Personal info" to "Phone number"),
      "PSL_DATA_TYPES_PERSONAL:PSL_USER_ACCOUNT" to ("Personal info" to "User IDs"),
      "PSL_DATA_TYPES_CONTACTS:PSL_CONTACTS" to ("Contacts" to "Contacts"),
      "PSL_DATA_TYPES_FILES_AND_DOCS:PSL_FILES_AND_DOCS" to ("Files and docs" to "Files and docs"),
      "PSL_DATA_TYPES_IDENTIFIERS:PSL_DEVICE_ID" to
        ("Device or other IDs" to "Device or other IDs"),
      "PSL_DATA_TYPES_APP_ACTIVITY:PSL_INSTALLED_APPS" to
        ("App info and performance" to "Installed apps"),
      "PSL_DATA_TYPES_APP_PERFORMANCE:PSL_CRASH_LOGS" to
        ("App info and performance" to "Crash logs"),
      "PSL_DATA_TYPES_APP_PERFORMANCE:PSL_DIAGNOSTICS" to
        ("App info and performance" to "Diagnostics"),
    )
}

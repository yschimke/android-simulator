package ee.schimke.composeai.cli.simulator

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** `--asset-links report`: check a Restore Credential's `rp.id` asset links, never fail on them. */
internal const val ASSET_LINKS_REPORT = "report"

/** The modes `--asset-links` takes (`AssetLinks` in `:simulator-gms-utilities`). */
internal val ASSET_LINKS_MODES = listOf(ASSET_LINKS_REPORT, "enforce", "off")

/** The simulator's system property for `--asset-links` (`AssetLinks.MODE_PROPERTY`). */
internal const val ASSET_LINKS_PROPERTY = "composeai.simulator.assetLinks"

/**
 * The simulator's system property for `--asset-links-file`: a JSON object from each `rp.id` to its
 * statement list (`AssetLinks.DOCUMENTS_PROPERTY`). The CLI reads the files, so a sandboxed
 * simulator needs no access to them.
 */
internal const val ASSET_LINKS_DOCUMENTS_PROPERTY = "composeai.simulator.assetLinksDocuments"

/**
 * The system properties for `--asset-links` [mode] (null: the simulator's default, `report`) and
 * each `--asset-links-file host=path` of [files], read with [read]. Throws
 * [IllegalArgumentException] with the message to fail with.
 */
internal fun assetLinksProperties(
  mode: String?,
  files: List<String>,
  read: (File) -> String = File::readText,
): Map<String, String> = buildMap {
  if (mode != null) {
    require(mode in ASSET_LINKS_MODES) {
      "--asset-links is ${ASSET_LINKS_MODES.joinToString(", ")}, not $mode"
    }
    put(ASSET_LINKS_PROPERTY, mode)
  }
  if (files.isEmpty()) return@buildMap
  val documents = LinkedHashMap<String, JsonElement>()
  for (spec in files) {
    val host = spec.substringBefore('=', "").trim().lowercase()
    val path = spec.substringAfter('=', "").trim()
    require(host.isNotEmpty() && path.isNotEmpty() && '/' !in host) {
      "--asset-links-file is host=path (yschimke.github.io=assetlinks.json), not $spec"
    }
    val file = File(path)
    val text = runCatching {
      read(file)
    }
      .getOrElse { throw IllegalArgumentException("--asset-links-file $host: cannot read $file") }
    val statements =
      runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonArray
        ?: throw IllegalArgumentException(
          "--asset-links-file $host: $file is not a JSON array of statements (assetlinks.json)",
        )
    documents[host] = statements
  }
  put(
    ASSET_LINKS_DOCUMENTS_PROPERTY,
    Json.encodeToString(JsonObject.serializer(), JsonObject(documents)),
  )
}

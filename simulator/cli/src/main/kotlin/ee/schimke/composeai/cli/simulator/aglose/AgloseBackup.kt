package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Android's auto backup (`backup`) and the app on a new phone (`restore`). In apksim the
 * framework's own backup agent, or the app's, picks the files by the app's rules (`data backup`).
 */
internal class AgloseBackup(
  /** Starts the app again with the data of a backup set, or with none. */
  private val restart: (File?) -> JsonObject,
  private val app: () -> AgloseApp,
) {

  fun handle(cmd: String, request: JsonObject): JsonObject {
    val transport = request.string("transport") ?: CLOUD
    if (cmd == "backup") {
      val to = requireNotNull(request.string("to")) { "backup: `to` is required" }
      return backup(File(to).absoluteFile, transport)
    }
    val from = request.string("from")?.let { File(it).absoluteFile } ?: return restoreNow(transport)
    require(from.resolve(AgloseSnapshots.ABOUT).isFile) {
      "restore needs a backup set the backup command wrote on this backend, and $from is not one"
    }
    return restart(from)
  }

  /** A backup of now, and the new phone that gets it. */
  private fun restoreNow(transport: String): JsonObject {
    val dir = Files.createTempDirectory("aglose-backup").toFile()
    val set = dir.resolve("set")
    val backup = backup(set, transport)
    // The old app is gone once this starts: the set is then the only copy of its data.
    val restarted = runCatching {
      restart(set.takeIf(File::exists))
    }
      .getOrElse {
        throw IllegalStateException("${it.message}; the backup set is kept at $set", it)
      }
    SandboxFiles.deleteTree(dir)
    return JsonObject(restarted + ("backup" to backup))
  }

  private fun backup(to: File, transport: String): JsonObject {
    val kind =
      requireNotNull(KINDS[transport]) { "a backup's transport is cloud, d2d or reinstall" }
    if (to.exists()) {
      require(to.isDirectory && to.list()?.isEmpty() == true) { "$to is not an empty directory" }
      Files.delete(to.toPath())
    }
    val path = to.path.replace("%", "%25").replace(" ", "%20")
    val answer = runCatching { app().command("data backup $path $kind") }
    val disabled =
      answer.exceptionOrNull()?.let {
        it.message?.substringAfter(NOTHING, "")?.ifEmpty { null } ?: throw it
      }
    val saved = answer.getOrNull()?.let { Json.parseToJsonElement(it).jsonObject }.orEmpty()
    val files =
      to
        .walkTopDown()
        .filter { it.isFile && it != to.resolve(AgloseSnapshots.ABOUT) }
        .toList()
        .sorted()
    return buildJsonObject {
      put("hostPath", to.path)
      put("transport", transport)
      disabled?.let { put("disabled", it) }
      saved["rules"]?.let { put("rules", it) }
      put("files", files.size)
      put("bytes", files.sumOf(File::length))
      putJsonArray("included") { files.forEach { add(JsonPrimitive(named(it.relativeTo(to)))) } }
      // Which ones, apksim does not say.
      saved["notTaken"]?.let { put("excludedFiles", it) }
    }
  }

  /** A file of the set as backup rules name it: `sharedpref:user.xml`. */
  private fun named(file: File): String {
    val path = file.invariantSeparatorsPath
    if (path.startsWith("device/sdcard/")) {
      return "external:" +
        path.substringAfter("/Android/data/").split("/").drop(2).joinToString("/")
    }
    val prefix = if (path.startsWith(PROTECTED)) "device_" else ""
    val inData = path.removePrefix(PROTECTED).removePrefix("data/")
    val domain = DOMAINS[inData.substringBefore('/')] ?: return "${prefix}root:$inData"
    return "$prefix$domain:" + inData.substringAfter('/')
  }

  companion object {
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "backup" to setOf("to", "transport"),
        "restore" to setOf("from", "transport", "settle"),
      )

    private const val CLOUD = "cloud"

    /** Device protected storage, in a set. */
    private const val PROTECTED = "device/user_de/"
    private const val NOTHING = "nothing is backed up: "

    /** Our transports, and apksim's: what Play restores after an uninstall is the cloud's set. */
    private val KINDS = mapOf(CLOUD to CLOUD, "d2d" to "d2d", "reinstall" to CLOUD)
    private val DOMAINS =
      mapOf("files" to "file", "databases" to "database", "shared_prefs" to "sharedpref")
  }
}

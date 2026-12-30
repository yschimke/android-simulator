package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.NamedSnapshots
import ee.schimke.composeai.simulator.launch.AppDataArchive
import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Named snapshots (`snapshot`) of an app on apksim, beside the simulator's own under
 * [NamedSnapshots.root]. apksim writes what the app keeps (its `data save`), in a layout of its
 * own, so each backend starts only from those it saved: [ABOUT] tells them apart.
 */
internal class AgloseSnapshots(
  private val root: () -> File = { NamedSnapshots.root() },
  private val app: () -> AgloseApp,
) {

  fun handle(request: JsonObject): JsonObject {
    val save = request.string("save")
    val delete = request.string("delete")
    return when {
      save != null -> save(save, request.boolean("overwrite") == true)
      delete != null -> {
        val dir = dir(delete)
        require(dir.isDirectory) { "no snapshot named $delete" }
        SandboxFiles.deleteTree(dir)
        buildJsonObject { put("deleted", delete) }
      }
      else -> list(request.boolean("all") == true)
    }
  }

  /** `snapshotData`: what the app keeps, in the new folder `to`. */
  fun saveTo(request: JsonObject): JsonObject {
    val to = File(request.required("to")).absoluteFile
    require(!to.exists() || to.list()?.isEmpty() == true && to.delete()) {
      "snapshotData needs a new or empty directory, and $to is not one"
    }
    val saved = saveData(to)
    return buildJsonObject {
      put("hostPath", to.path)
      put("files", saved["files"] ?: JsonPrimitive(0))
      saved["notes"]?.let { put("notes", it) }
    }
  }

  /** What the app keeps, zipped into the answer: for a host that cannot read this one's files. */
  fun export(): JsonObject {
    val work = Files.createTempDirectory("export-data").toFile()
    try {
      val snapshot = work.resolve("data")
      val saved = saveData(snapshot)
      val zip = AppDataArchive.zip(snapshot)
      return buildJsonObject {
        put("files", saved["files"] ?: JsonPrimitive(0))
        put("bytes", zip.size)
        put("zip", Base64.getEncoder().encodeToString(zip))
        saved["notes"]?.let { put("notes", it) }
      }
    } finally {
      SandboxFiles.deleteTree(work)
    }
  }

  private fun saveData(to: File): JsonObject {
    val path = to.path.replace("%", "%25").replace(" ", "%20")
    return Json.parseToJsonElement(app().command("data save $path")).jsonObject
  }

  private fun dir(name: String): File {
    require(NAME.matches(name)) {
      "a snapshot name is letters, digits, '.', '_' and '-', not $name"
    }
    return root().resolve(app().info().packageName).resolve(name)
  }

  private fun save(name: String, overwrite: Boolean): JsonObject {
    val target = dir(name)
    require(overwrite || !target.exists()) {
      "a snapshot named $name exists; send \"overwrite\":true to replace it"
    }
    target.parentFile.mkdirs()
    // Whole before it takes the place of an older one, which a save that fails leaves alone.
    val staging = target.resolveSibling(".$name.saving-${System.nanoTime()}")
    try {
      val saved = saveData(staging)
      val meta =
        JsonObject(
          mapOf("name" to JsonPrimitive(name), "backend" to JsonPrimitive(AgloseLaunch.BACKEND)) +
            saved.filterKeys { it in KEPT } +
            ("sdk" to JsonPrimitive(app().info().apiLevel)),
        )
      staging.resolve(META).writeText("$meta\n")
      if (target.exists()) SandboxFiles.deleteTree(target)
      Files.move(staging.toPath(), target.toPath())
      return JsonObject(
        meta +
          mapOf(
            "path" to JsonPrimitive(target.path),
            "files" to (saved["files"] ?: JsonPrimitive(0)),
            "state" to JsonPrimitive(false),
          ) +
          saved.filterKeys { it == "notes" },
      )
    } finally {
      if (staging.exists()) SandboxFiles.deleteTree(staging)
    }
  }

  private fun list(all: Boolean): JsonObject {
    val mine = app().info().packageName
    val version = Regex("versionCode=(\\d+)").find(app().shell(listOf("dumpsys", "package", mine)))
    val packages =
      if (all) root().listFiles(File::isDirectory).orEmpty().sorted()
      else listOf(File(root(), mine))
    return buildJsonObject {
      putJsonArray("snapshots") {
        for (pkg in packages) {
          val dirs = pkg.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
          for (dir in dirs.sorted()) {
            addJsonObject {
              put("name", dir.name)
              val meta = runCatching {
                Json.parseToJsonElement(dir.resolve(META).readText()).jsonObject
              }
              meta.getOrNull()?.forEach { (key, value) -> put(key, value) }
              put("backend", if (dir.resolve(ABOUT).isFile) AgloseLaunch.BACKEND else OURS)
              put("package", pkg.name)
              put("path", dir.path)
              put("state", dir.resolve(NamedSnapshots.STATE).isFile)
              val saved = meta.getOrNull()?.string("versionCode")
              if (pkg.name == mine && saved != null && version != null) {
                put("sameVersion", saved == version.groupValues[1])
              }
            }
          }
        }
      }
      put("root", root().path)
    }
  }

  companion object {
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "snapshot" to setOf("save", "overwrite", "list", "all", "delete"),
        "snapshotData" to setOf("to"),
        "exportData" to emptySet(),
      )

    /** apksim's launch option that starts the app from what [ABOUT] is in. */
    const val FROM = "--data-from"

    /** What apksim's `data save` writes beside the data, and the simulator's snapshots lack. */
    const val ABOUT = AppDataArchive.APKSIM_ABOUT

    private const val META = "snapshot.json"
    private const val OURS = "robolectric"
    private val KEPT = setOf("package", "savedAt", "versionCode", "versionName")
    private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
  }
}

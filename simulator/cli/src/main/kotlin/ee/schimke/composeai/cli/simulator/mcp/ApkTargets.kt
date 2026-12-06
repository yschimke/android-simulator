package ee.schimke.composeai.cli.simulator.mcp

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * APKs the MCP App can offer to launch when nothing runs: the ones launched before (kept in
 * [recentFile]), then the Gradle build outputs (`<module>/build/outputs/apk/<variant>/<name>.apk`)
 * under the client's roots, newest first.
 *
 * The scan is bounded: it skips hidden directories, `node_modules` and the rest of every `build`
 * directory, and stops after [MAX_DIRS] directories, so a root such as a home directory costs a
 * fraction of a second rather than a full walk.
 */
class ApkTargets(private val recentFile: File?) {

  /** One APK to offer: its path, a short [name], where it was found and when it was built. */
  data class Target(
    val apk: File,
    val name: String,
    val where: String,
    val modifiedMs: Long,
    val recent: Boolean,
  )

  /** Records a launched APK as the most recent; best effort, never fails a launch. */
  fun recordLaunch(apk: File) {
    val file = recentFile ?: return
    runCatching {
      val paths = (listOf(apk.absolutePath) + readRecent()).distinct().take(MAX_RECENT)
      file.parentFile?.mkdirs()
      val tmp = File(file.parentFile, "${file.name}.tmp")
      tmp.writeText(
        Json.encodeToString(
          JsonObject.serializer(),
          buildJsonObject { putJsonArray("apks") { paths.forEach { add(JsonPrimitive(it)) } } },
        ),
      )
      if (!tmp.renameTo(file)) {
        file.writeText(tmp.readText())
        tmp.delete()
      }
    }
  }

  private fun readRecent(): List<String> {
    val file = recentFile?.takeIf { it.isFile } ?: return emptyList()
    return runCatching {
      val json = Json.parseToJsonElement(file.readText()) as? JsonObject
      (json?.get("apks") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
    }
      .getOrNull()
      .orEmpty()
  }

  /** The targets to offer, recent ones first, at most [limit]. */
  fun find(roots: List<File>, limit: Int = MAX_TARGETS): List<Target> {
    val seen = HashSet<String>()
    val out = ArrayList<Target>()
    for (path in readRecent()) {
      val apk = File(path)
      if (!apk.isFile || !seen.add(apk.canonicalPathOrSelf())) continue
      out += target(apk, roots, recent = true)
    }
    val built = ArrayList<Target>()
    for (root in roots.distinctBy { it.canonicalPathOrSelf() }) {
      for (apk in buildOutputs(root)) {
        if (seen.add(apk.canonicalPathOrSelf())) built += target(apk, roots, recent = false)
      }
    }
    out += built.sortedByDescending { it.modifiedMs }
    return out.take(limit)
  }

  private fun target(apk: File, roots: List<File>, recent: Boolean): Target {
    // `app/build/outputs/apk/debug/app-debug.apk` is the `app` module's `debug` variant.
    val parts = apk.absoluteFile.parentFile?.let { generateSequence(it) { f -> f.parentFile } }
    val variantDir = apk.parentFile
    val buildDir = parts?.firstOrNull { it.name == "build" }
    val module = buildDir?.parentFile
    val root = roots.firstOrNull { module != null && module.startsWith(it) }
    val moduleLabel =
      when {
        module == null -> apk.parentFile?.name.orEmpty()
        root != null && module.canonicalPathOrSelf() == root.canonicalPathOrSelf() -> module.name
        root != null -> module.relativeTo(root).path
        else -> module.name
      }
    val where =
      if (buildDir != null && variantDir != null && variantDir != buildDir) {
        "$moduleLabel · ${variantDir.name}"
      } else {
        apk.parentFile?.path.orEmpty()
      }
    return Target(apk, apk.nameWithoutExtension, where, apk.lastModified(), recent)
  }

  private fun buildOutputs(root: File): List<File> {
    if (!root.isDirectory) return emptyList()
    val found = ArrayList<File>()
    val queue = ArrayDeque<Pair<File, Int>>()
    queue += root to 0
    var visited = 0
    while (queue.isNotEmpty() && visited < MAX_DIRS) {
      val (dir, depth) = queue.removeFirst()
      visited++
      val children = dir.listFiles() ?: continue
      for (child in children) {
        if (!child.isDirectory) continue
        val name = child.name
        if (name.startsWith(".") || name in SKIPPED_DIRS) continue
        if (name == "build") {
          collectApks(File(child, "outputs/apk"), found)
          continue
        }
        if (depth + 1 <= MAX_DEPTH) queue += child to depth + 1
      }
    }
    return found
  }

  private fun collectApks(apkDir: File, into: MutableList<File>) {
    val variants = apkDir.listFiles() ?: return
    // `outputs/apk/<variant>/` and, with flavors, `outputs/apk/<flavor>/<buildType>/`.
    for (variant in variants) {
      val files = variant.listFiles() ?: continue
      for (f in files) {
        if (f.isDirectory) {
          f.listFiles()?.filter(::isAppApk)?.let { into += it }
        } else if (isAppApk(f)) {
          into += f
        }
      }
    }
  }

  private fun isAppApk(f: File): Boolean =
    f.isFile &&
      f.name.endsWith(".apk", ignoreCase = true) &&
      !f.name.contains("androidTest", ignoreCase = true) &&
      !f.name.contains("-unsigned", ignoreCase = true)

  private fun File.canonicalPathOrSelf(): String = runCatching { canonicalPath }.getOrDefault(path)

  companion object {
    const val MAX_TARGETS = 12
    const val MAX_RECENT = 8
    const val MAX_DEPTH = 6
    const val MAX_DIRS = 4_000
    private val SKIPPED_DIRS = setOf("node_modules", "Library", "Pictures", "Music", "Movies")

    /** `simulator-recent.json`, beside the bridge's discovery file. */
    fun defaultRecentFile(bridgeFile: File?): File? =
      bridgeFile?.resolveSibling("simulator-recent.json")

    fun toJson(targets: List<Target>): JsonObject = buildJsonObject {
      putJsonArray("targets") {
        for (t in targets) {
          add(
            buildJsonObject {
              put("apk", t.apk.absolutePath)
              put("name", t.name)
              put("where", t.where)
              put("modifiedMs", t.modifiedMs)
              put("recent", t.recent)
            },
          )
        }
      }
    }
  }
}

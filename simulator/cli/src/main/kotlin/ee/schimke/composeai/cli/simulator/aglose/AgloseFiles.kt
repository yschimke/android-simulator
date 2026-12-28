package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The app's storage (`files`), as `adb shell run-as` and `adb pull` reach it. apksim keeps it in
 * folders of this machine, so it is read and written there, with no trip through the app.
 */
internal class AgloseFiles(private val app: () -> AgloseApp) {

  fun handle(request: JsonObject): JsonObject {
    val op = requireNotNull(request.string("op")) { "files: `op` is required" }
    val path = request.string("path") ?: "."
    val file = resolve(path)
    val recursive = request.boolean("recursive") == true
    fun answer(host: File = file, more: JsonObjectBuilder.() -> Unit) = buildJsonObject {
      put("path", path)
      put("hostPath", host.path)
      more()
    }
    return when (op) {
      "list" -> {
        require(file.exists()) { "no such file: $path" }
        answer {
          putJsonArray("entries") {
            entries(file, recursive).forEach { entry ->
              addJsonObject {
                put("name", if (entry == file) entry.name else entry.relativeTo(file).path)
                put("dir", entry.isDirectory)
                if (!entry.isDirectory) put("size", entry.length())
              }
            }
          }
        }
      }
      "read" -> {
        require(file.isFile) { "not a file: $path" }
        require(file.length() <= MAX_READ) {
          "$path is ${file.length()} bytes; pull it, or read ${file.path} directly"
        }
        val bytes = file.readBytes()
        answer {
          put("size", bytes.size)
          val text = text(bytes)
          if (text != null) put("text", text)
          else put("base64", Base64.getEncoder().encodeToString(bytes))
        }
      }
      "write" -> {
        val bytes =
          request.string("base64")?.let { Base64.getDecoder().decode(it) }
            ?: requireNotNull(request.string("text")) { "files: write needs `text` or `base64`" }
              .toByteArray()
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
        answer { put("size", bytes.size) }
      }
      "mkdir" -> {
        file.mkdirs()
        answer { put("exists", file.isDirectory) }
      }
      "delete" -> {
        require(file !in roots()) { "$path is the whole storage; `clearData` empties it" }
        require(recursive || file.list().isNullOrEmpty()) {
          "$path is a directory; delete it recursively"
        }
        val count = if (file.exists()) file.walkBottomUp().count { it.delete() } else 0
        check(!file.exists()) { "$path could not be deleted" }
        answer { put("deleted", count) }
      }
      "pull" -> {
        require(file.exists()) { "no such file: $path" }
        val asked = File(request.string("to") ?: ".").absoluteFile.normalize()
        val to = if (asked.isDirectory) asked.resolve(file.name) else asked
        val count = copy(file, to)
        answer {
          put("to", to.path)
          put("files", count)
        }
      }
      "push" -> {
        val from =
          File(requireNotNull(request.string("from")) { "files: push needs `from`" }).absoluteFile
        require(from.exists()) { "no such file: $from" }
        val to = if (file.isDirectory) file.resolve(from.name) else file
        val count = copy(from, to)
        answer(to) { put("files", count) }
      }
      else ->
        throw IllegalArgumentException(
          "files: `op` is list, read, write, mkdir, delete, pull or push, not $op",
        )
    }
  }

  /** The files right in one of the app's own folders; none when there is no such folder. */
  fun names(folder: String): List<String> =
    dataDir().resolve(folder).listFiles().orEmpty().filter { it.isFile }.map { it.name }.sorted()

  /** The files in the app's own folders, on the shared storage too, of up to [most] bytes. */
  fun kept(most: Long): List<File> {
    val data = dataDir()
    val shared = external(data).resolve("Android/data/${app().info().packageName}")
    return listOf(data, shared)
      .flatMap { entries(it, true) }
      .filter { it.isFile && it.length() in 1..most && it.name != LOCK }
  }

  /** Where a file of the app's storage is on this machine. */
  fun hostPath(path: String): File = resolve(path)

  private fun dataDir(): File {
    // The folder's name can have spaces, so it is read up to the word after it.
    val stats = app().command("stats")
    val data = Regex(" data=(.+) clockAheadMs=").find(stats)?.groupValues?.get(1)
    return File(checkNotNull(data) { "files: apksim did not say where the app's data is: $stats" })
  }

  private fun external(data: File) = File("${data.path}.device/sdcard")

  private fun roots() = dataDir().let { listOf(it, external(it)) }

  private fun resolve(path: String): File {
    val data = dataDir()
    val pkg = app().info().packageName
    fun under(root: File, vararg prefixes: String) =
      prefixes
        .find { path == it || path.startsWith("$it/") }
        ?.let { inside(root, path.removePrefix(it).trimStart('/')) }
    return under(data, "/data/data/$pkg", "/data/user/0/$pkg")
      ?: under(external(data), "/sdcard", "/storage/emulated/0", "/storage/self/primary")
      ?: run {
        require(!path.startsWith("/")) {
          "$path is outside the app's storage (/data/data/$pkg, /sdcard)"
        }
        inside(data, path)
      }
  }

  private fun inside(root: File, relative: String): File {
    val file = root.resolve(relative).normalize()
    require(file.startsWith(root.normalize())) { "$relative climbs out of the app's storage" }
    // apksim's own, held for as long as the app runs.
    require(file != root.normalize().resolve(LOCK)) { "$relative is apksim's, not the app's" }
    return file
  }

  private fun entries(file: File, recursive: Boolean): List<File> {
    if (!file.isDirectory) return listOf(file)
    return file
      .listFiles()
      .orEmpty()
      .filterNot { it.name == LOCK && file in roots() }
      .sortedBy { it.name }
      .flatMap { listOf(it) + if (recursive && it.isDirectory) entries(it, true) else emptyList() }
  }

  private fun copy(from: File, to: File): Int {
    val source = from.canonicalFile
    val target = to.canonicalFile
    // `copyTo` deletes what it overwrites before it reads.
    require(target != source) { "$to is the file itself" }
    require(!target.startsWith(source)) { "$to is inside $from" }
    val (directories, files) =
      from.walkTopDown().filter { it.name != LOCK }.toList().partition { it.isDirectory }
    fun placed(file: File) = to.resolve(file.relativeTo(from)).normalize()
    directories.forEach { placed(it).mkdirs() }
    files.forEach { it.copyTo(placed(it), overwrite = true) }
    return files.size
  }

  private fun text(bytes: ByteArray): String? =
    try {
      Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
      null
    }

  companion object {
    private const val MAX_READ = 4L * 1024 * 1024
    private const val LOCK = ".lock"

    val FIELDS = mapOf("files" to setOf("op", "path", "to", "from", "text", "base64", "recursive"))
  }
}

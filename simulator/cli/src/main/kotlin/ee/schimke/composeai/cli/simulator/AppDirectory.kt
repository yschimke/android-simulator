package ee.schimke.composeai.cli.simulator

import java.io.File
import java.util.Base64
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `--apps <dir>`: a persistent directory of APKs, every one installed on the phone and none started
 * until something needs it, as a device's apps are installed but not running. Its index,
 * `<dir>/.android-simulator/index.json`, holds what the manifests say (package, version, each
 * component with its intent filters' actions and categories, providers' authorities) and what only
 * a running app can tell: its label and launcher icons, drawn from its own resources, learned the
 * first time it runs and kept (`icons/<package>/<activity>.png`), so a launcher shows them from
 * then on without starting it.
 *
 * [refresh] brings the index up to date with the directory: an APK added is read, one removed is
 * dropped with what was learned of it, and one replaced (another size or modification time) is read
 * again and learned again.
 */
internal class AppDirectory(val dir: File) {

  /** One APK of the directory. */
  data class App(
    val file: String,
    val size: Long,
    val modified: Long,
    val packageName: String,
    val versionCode: Long?,
    val versionName: String?,
    val components: List<ManifestSignals.Component>,
    /** The label the app told when it ran; null until it has. */
    val label: String? = null,
    /** Its launcher activities' icons, by class, as files under [ICONS]; empty until it has run. */
    val icons: Map<String, String> = emptyMap(),
    /** Its label resources (app's and launcher activities'), by resource id, as it told them. */
    val texts: Map<String, String> = emptyMap(),
  ) {
    val launchers: List<String>
      get() =
        components
          .filter {
            (it.kind == "activity" || it.kind == "activity-alias") &&
              "android.intent.action.MAIN" in it.actions &&
              "android.intent.category.LAUNCHER" in it.categories
          }
          .map { it.name }
  }

  val indexDir = File(dir, INDEX_DIR)
  val indexFile = File(indexDir, "index.json")

  @Volatile private var apps: List<App> = emptyList()

  fun apps(): List<App> = apps

  fun apk(app: App): File = File(dir, app.file)

  /**
   * Reads the directory and the index, and writes the index again with what changed: returns the
   * apps, in file name order. A file that is not a readable APK is left out, with a warning.
   */
  @Synchronized
  fun refresh(warn: (String) -> Unit = {}): List<App> {
    require(dir.isDirectory) { "--apps takes a directory of APKs; $dir is not one" }
    val known = read().associateBy { it.file }
    val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }
    val found = mutableListOf<App>()
    for (file in files.orEmpty().sortedBy { it.name }) {
      val previous = known[file.name]
      if (
        previous != null &&
          previous.size == file.length() &&
          previous.modified == file.lastModified()
      ) {
        found += previous
        continue
      }
      val app = inspect(file)
      if (app == null) {
        warn("${file.name} is not a readable APK; left out")
        continue
      }
      // A replaced APK: what was learned of the old one may not hold.
      if (previous != null) forget(previous.packageName)
      found += app
    }
    val gone = known.values.filter { old -> found.none { it.file == old.file } }
    for (old in gone) if (found.none { it.packageName == old.packageName }) forget(old.packageName)
    val duplicate = found.groupBy { it.packageName }.filterValues { it.size > 1 }.keys.firstOrNull()
    require(duplicate == null) {
      "$duplicate is in $dir twice (${found.filter { it.packageName == duplicate }.joinToString { it.file }}): one APK per package"
    }
    apps = found
    write()
    return found
  }

  /**
   * [packageName] told its label and launcher icons (its `label` broadcast on the device bus,
   * base64 PNGs by activity class): kept in the index for the next launch.
   */
  @Synchronized
  fun learn(
    packageName: String,
    label: String?,
    icons: Map<String, String>,
    texts: Map<String, String> = emptyMap(),
  ) {
    val app = apps.firstOrNull { it.packageName == packageName } ?: return
    val saved = linkedMapOf<String, String>()
    val iconDir = File(indexDir, "$ICONS/$packageName")
    for ((activity, png) in icons) {
      val bytes = runCatching { Base64.getDecoder().decode(png) }.getOrNull() ?: continue
      iconDir.mkdirs()
      val file = File(iconDir, "$activity.png")
      if (!file.isFile || !file.readBytes().contentEquals(bytes)) file.writeBytes(bytes)
      saved[activity] = "$ICONS/$packageName/$activity.png"
    }
    val updated =
      app.copy(
        label = label ?: app.label,
        icons = saved.ifEmpty { app.icons },
        texts = texts.ifEmpty { app.texts },
      )
    if (updated == app) return
    apps = apps.map { if (it.packageName == packageName) updated else it }
    write()
  }

  private fun forget(packageName: String) {
    File(indexDir, "$ICONS/$packageName").deleteRecursively()
  }

  private fun inspect(apk: File): App? = runCatching {
    val manifest =
      ZipFile(apk).use { zip ->
        zip.getEntry("AndroidManifest.xml")?.let { zip.getInputStream(it).readBytes() }
      } ?: return null
    val signals = ManifestSignals.read(manifest)
    if (signals.packageName.isEmpty()) return null
    App(
      file = apk.name,
      size = apk.length(),
      modified = apk.lastModified(),
      packageName = signals.packageName,
      versionCode = signals.versionCode,
      versionName = signals.versionName,
      components = signals.components,
    )
  }
    .getOrNull()

  private fun read(): List<App> {
    if (!indexFile.isFile) return emptyList()
    val root =
      runCatching { Json.parseToJsonElement(indexFile.readText()).jsonObject }.getOrNull()
        ?: return emptyList()
    if ((root["version"] as? JsonPrimitive)?.contentOrNull != VERSION.toString()) return emptyList()
    return root["apps"]?.jsonArray.orEmpty().mapNotNull { element ->
      runCatching {
        val o = element.jsonObject
        fun str(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
        fun strings(e: JsonElement?) =
          (e as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        App(
          file = str("file")!!,
          size = (o["size"] as JsonPrimitive).longOrNull!!,
          modified = (o["modified"] as JsonPrimitive).longOrNull!!,
          packageName = str("package")!!,
          versionCode = (o["versionCode"] as? JsonPrimitive)?.longOrNull,
          versionName = str("versionName"),
          components =
            o["components"]?.jsonArray.orEmpty().map { c ->
              val co = c.jsonObject
              ManifestSignals.Component(
                kind = (co["kind"] as JsonPrimitive).content,
                name = (co["name"] as JsonPrimitive).content,
                actions = strings(co["actions"]),
                categories = strings(co["categories"]),
                authorities = strings(co["authorities"]),
              )
            },
          label = str("label"),
          icons =
            (o["icons"] as? JsonObject)
              ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
              ?.toMap()
              .orEmpty(),
          texts =
            (o["texts"] as? JsonObject)
              ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
              ?.toMap()
              .orEmpty(),
        )
      }
        .getOrNull()
    }
  }

  private fun write() {
    val json = buildJsonObject {
      put("version", VERSION)
      put(
        "apps",
        buildJsonArray {
          for (app in apps) {
            add(
              buildJsonObject {
                put("file", app.file)
                put("size", app.size)
                put("modified", app.modified)
                put("package", app.packageName)
                app.versionCode?.let { put("versionCode", it) }
                app.versionName?.let { put("versionName", it) }
                app.label?.let { put("label", it) }
                if (app.icons.isNotEmpty()) {
                  put("icons", JsonObject(app.icons.mapValues { JsonPrimitive(it.value) }))
                }
                if (app.texts.isNotEmpty()) {
                  put("texts", JsonObject(app.texts.mapValues { JsonPrimitive(it.value) }))
                }
                put(
                  "components",
                  buildJsonArray {
                    for (c in app.components) {
                      add(
                        buildJsonObject {
                          put("kind", c.kind)
                          put("name", c.name)
                          if (c.actions.isNotEmpty()) {
                            put("actions", JsonArray(c.actions.map(::JsonPrimitive)))
                          }
                          if (c.categories.isNotEmpty()) {
                            put("categories", JsonArray(c.categories.map(::JsonPrimitive)))
                          }
                          if (c.authorities.isNotEmpty()) {
                            put("authorities", JsonArray(c.authorities.map(::JsonPrimitive)))
                          }
                        },
                      )
                    }
                  },
                )
              },
            )
          }
        },
      )
    }
    indexDir.mkdirs()
    val tmp = File(indexDir, "index.json.tmp")
    tmp.writeText(PRETTY.encodeToString(JsonObject.serializer(), json) + "\n")
    if (!tmp.renameTo(indexFile)) {
      indexFile.delete()
      tmp.renameTo(indexFile)
    }
  }

  companion object {
    const val INDEX_DIR = ".android-simulator"
    const val ICONS = "icons"

    /** Bumped when the index's shape changes: an older one is read again from the APKs. */
    const val VERSION = 1

    private val PRETTY = Json { prettyPrint = true }
  }
}

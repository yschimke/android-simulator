package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.cli.simulator.ArscMerger
import ee.schimke.composeai.cli.simulator.desktop.BinaryXml.Element
import java.io.File
import java.util.zip.ZipFile

/**
 * What a launcher shows of an app, read from its APK: the label and icon of its launcher activity
 * (an `<activity>` or `<activity-alias>` with `MAIN` and `LAUNCHER`), falling back to the
 * application's, as a device's launcher does. Resource references resolve against the APK's
 * `resources.arsc`, the default language first.
 */
internal class ApkLauncherInfo(
  val packageName: String,
  val label: String,
  val versionName: String?,
  val versionCode: Long?,
  /** `android:appCategory`'s name (`game`, `audio`, `productivity`, …), when set. */
  val category: String?,
  /** The launcher icon's resource id, or 0 for none. */
  val iconId: Int,
  internal val resources: ApkResources,
) {
  companion object {
    private val CATEGORIES =
      mapOf(
        0 to "game",
        1 to "audio",
        2 to "video",
        3 to "image",
        4 to "social",
        5 to "news",
        6 to "maps",
        7 to "productivity",
        8 to "accessibility",
      )

    /** Reads [apk]; throws [IllegalArgumentException] when it has no readable manifest. */
    fun read(apk: File): ApkLauncherInfo {
      val resources = ApkResources.read(apk)
      val manifest =
        resources.file("AndroidManifest.xml")?.let(BinaryXml::parse)?.takeIf {
          it.name == "manifest"
        } ?: throw IllegalArgumentException("$apk has no readable AndroidManifest.xml")
      val packageName =
        manifest.attrs.firstOrNull { it.name == "package" }?.string?.takeIf { it.isNotEmpty() }
          ?: throw IllegalArgumentException("$apk's manifest names no package")
      val versionCode =
        manifest.attrs
          .firstOrNull { it.name == "versionCode" || it.resId == 0x0101021b }
          ?.let {
            if (it.dataType == BinaryXml.TYPE_INT_DEC || it.dataType == BinaryXml.TYPE_INT_HEX)
              it.data.toLong() and 0xffffffffL
            else it.string?.toLongOrNull()
          }
      val versionName =
        manifest.attrs
          .firstOrNull { it.name == "versionName" || it.resId == 0x0101021c }
          ?.let { resources.string(it) }
      val application = manifest.child("application")
      val launcher = application?.let(::launcherActivity)
      fun pick(name: String): BinaryXml.Attr? = launcher?.attr(name) ?: application?.attr(name)
      val label =
        pick("label")?.let(resources::string)?.trim()?.takeIf { it.isNotEmpty() } ?: packageName
      val icon =
        listOfNotNull(pick("icon"), pick("roundIcon"))
          .firstOrNull { it.dataType == BinaryXml.TYPE_REFERENCE && it.data != 0 }
          ?.data ?: 0
      val category =
        application
          ?.attr("appCategory")
          ?.takeIf { it.dataType == BinaryXml.TYPE_INT_DEC }
          ?.let { CATEGORIES[it.data] }
      return ApkLauncherInfo(
        packageName,
        label,
        versionName,
        versionCode,
        category,
        icon,
        resources,
      )
    }

    /**
     * The first activity (or alias) a launcher lists: `MAIN` with `LAUNCHER`, else
     * `LEANBACK_LAUNCHER`.
     */
    private fun launcherActivity(application: Element): Element? {
      val activities =
        application.children.filter { it.name == "activity" || it.name == "activity-alias" }
      fun hasMainCategory(activity: Element, category: String): Boolean =
        activity.children
          .filter { it.name == "intent-filter" }
          .any { filter ->
            val names = filter.children.mapNotNull { child -> child.attr("name")?.string }.toSet()
            "android.intent.action.MAIN" in names && category in names
          }
      return activities.firstOrNull { hasMainCategory(it, "android.intent.category.LAUNCHER") }
        ?: activities.firstOrNull {
          hasMainCategory(it, "android.intent.category.LEANBACK_LAUNCHER")
        }
        ?: activities.firstOrNull { hasMainCategory(it, "com.oculus.intent.category.VR") }
    }
  }
}

/** An APK's files and resource table, for resolving the references its XML holds. */
internal class ApkResources(
  private val apk: File,
  private val values: Map<Int, List<ArscMerger.ResValue>>,
) {
  private val cache = HashMap<String, ByteArray?>()

  /** An entry of the APK, read when first asked for. */
  fun file(path: String): ByteArray? =
    cache.getOrPut(path) {
      runCatching {
        ZipFile(apk).use { zip ->
          zip.getEntry(path)?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
        }
      }
        .getOrNull()
    }

  /** Every value [id] has, across configurations. */
  fun values(id: Int): List<ArscMerger.ResValue> = values[id].orEmpty()

  /** An attribute's string: a literal, or a string resource in the default language. */
  fun string(attr: BinaryXml.Attr): String? =
    when (attr.dataType) {
      BinaryXml.TYPE_REFERENCE -> string(attr.data)
      else -> attr.string
    }

  fun string(id: Int, depth: Int = 0): String? {
    if (depth > 8) return null
    val all = values(id)
    val v = all.firstOrNull { it.language.isEmpty() } ?: all.firstOrNull() ?: return null
    return when (v.dataType) {
      BinaryXml.TYPE_REFERENCE -> string(v.data, depth + 1)
      BinaryXml.TYPE_STRING -> v.string
      else -> null
    }
  }

  companion object {
    fun read(apk: File): ApkResources {
      val arsc =
        ZipFile(apk).use { zip ->
          zip.getEntry("resources.arsc")?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
        }
      val values = arsc?.let { runCatching { ArscMerger.values(it) }.getOrNull() }
      return ApkResources(apk, values.orEmpty())
    }
  }
}

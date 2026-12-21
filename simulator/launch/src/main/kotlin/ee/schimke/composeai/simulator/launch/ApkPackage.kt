package ee.schimke.composeai.simulator.launch

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * An APK's package name, read from its binary `AndroidManifest.xml`: the `package` attribute of
 * `<manifest>`. The launcher names each app of a session by it, and the device bus addresses apps
 * by it.
 */
internal object ApkPackage {
  private const val RES_STRING_POOL_TYPE = 0x0001
  private const val RES_XML_START_ELEMENT_TYPE = 0x0102
  private const val TYPE_STRING = 0x03
  private const val UTF8_FLAG = 1 shl 8

  /**
   * The longest binary manifest read, compressed or not: a few kilobytes of deflate can otherwise
   * expand to gigabytes in the host's heap. Real ones are tens of kilobytes.
   */
  const val MAX_MANIFEST_BYTES: Int = 4 * 1024 * 1024

  /** A manifest over [MAX_MANIFEST_BYTES]: the APK is refused, not read as having none. */
  class ManifestTooLarge(apk: File) :
    IllegalArgumentException("${apk.name}'s manifest is over $MAX_MANIFEST_BYTES bytes")

  private val manifestCache =
    java.util.concurrent.ConcurrentHashMap<String, Pair<String, ByteArray>>()
  private const val MAX_MANIFEST_CACHE_ENTRIES = 128

  /** [apk]'s binary manifest, at most [MAX_MANIFEST_BYTES]; null when it has none to read. */
  private fun <T> withManifest(apk: File, read: (ByteArray) -> T): T? {
    val bytes = readManifestBytes(apk) ?: return null
    return runCatching { read(bytes) }.getOrNull()
  }

  private fun readManifestBytes(apk: File): ByteArray? {
    val stamp = FileFacts.stampOf(apk)
    val key = apk.absolutePath
    if (stamp != null) {
      manifestCache[key]?.let { (cachedStamp, cachedBytes) ->
        if (cachedStamp == stamp) return cachedBytes
      }
    }
    val bytes = runCatching {
      ZipFile(apk).use { zip ->
        val entry = zip.getEntry("AndroidManifest.xml") ?: return@use null
        if (entry.size > MAX_MANIFEST_BYTES) throw ManifestTooLarge(apk)
        val data = zip.getInputStream(entry).use { it.readNBytes(MAX_MANIFEST_BYTES + 1) }
        if (data.size > MAX_MANIFEST_BYTES) throw ManifestTooLarge(apk)
        data
      }
    }
      .getOrElse { if (it is ManifestTooLarge) throw it else null }
    if (bytes != null && stamp != null) {
      if (manifestCache.size >= MAX_MANIFEST_CACHE_ENTRIES) manifestCache.clear()
      manifestCache[key] = stamp to bytes
    }
    return bytes
  }

  /** [apk]'s package, or null when it has no manifest to read. */
  fun name(apk: File): String? = withManifest(apk, ::name)?.ifEmpty { null }

  private const val WATCH_FACE_FORMAT = "com.google.wear.watchface.format.version"
  private const val WATCH_FACE_XML = "res/raw/watchface.xml"
  private val DEX = Regex("""classes\d*\.dex""")

  /**
   * Whether [apk] is a Watch Face Format face, as the CLI's `ApkFormFactor` reads one: it declares
   * the format (`<property com.google.wear.watchface.format.version>`) or carries
   * `res/raw/watchface.xml`, and has no code: no dex, or dex the platform never runs (`<application
   * android:hasCode="false">`, as an Android Gradle plugin debug build of a face keeps a small
   * `classes.dex`). False when it cannot be read.
   */
  fun isWatchFaceFormat(apk: File): Boolean =
    FileFacts.remember(apk, "is-wff") {
        runCatching {
            val names =
              ZipFile(apk).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
            val manifest = readManifestBytes(apk) ?: return@runCatching false
            (containsString(manifest, WATCH_FACE_FORMAT) || WATCH_FACE_XML in names) &&
              (names.none { DEX.matches(it) } || !hasCode(manifest))
          }
          .getOrDefault(false)
          .toString()
      }
      .toBoolean()

  /**
   * The service actions of a Wear app's complication data sources and Wear Widgets, which a watch's
   * system UI puts on its face and in its carousel at launch (the CLI's `ApkFormFactor` reads them
   * as `hasWearSurfaces`).
   */
  private val WEAR_SURFACE_ACTIONS =
    listOf(
      "android.support.wearable.complications.ACTION_COMPLICATION_UPDATE_REQUEST",
      "androidx.glance.wear.action.BIND_WIDGET_PROVIDER",
    )

  /**
   * Whether [apk] declares a complication data source or a Wear Widget: its manifest holds one of
   * their actions. False when it cannot be read.
   */
  fun hasWearSurfaces(apk: File): Boolean =
    withManifest(apk) { manifest -> WEAR_SURFACE_ACTIONS.any { containsString(manifest, it) } }
      ?: false

  private val PROJECTED_DISPLAY_CATEGORIES =
    setOf("xr_projected", "android.hardware.display.category.XR_PROJECTED")
  private const val ATTR_NAME = 0x01010003
  private const val ATTR_REQUIRED_DISPLAY_CATEGORY = 0x0101066b

  /**
   * The fully qualified class name of [apk]'s first `<activity>` or `<activity-alias>` whose
   * `android:requiredDisplayCategory` is projected (`xr_projected`), or null when none is declared
   * or the manifest cannot be read.
   */
  fun projectedActivity(apk: File): String? = withManifest(apk, ::projectedActivity)

  /** As [projectedActivity] of an APK, from its binary manifest. */
  fun projectedActivity(bytes: ByteArray): String? {
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var strings: List<String> = emptyList()
    var resourceIds = IntArray(0)
    var packageName = ""
    var offset = buffer.getShort(2).toInt() and 0xffff
    while (offset + 8 <= bytes.size) {
      val type = buffer.getShort(offset).toInt() and 0xffff
      val headerSize = buffer.getShort(offset + 2).toInt() and 0xffff
      val size = buffer.getInt(offset + 4)
      if (size <= 0 || offset + size > bytes.size) break
      when (type) {
        RES_STRING_POOL_TYPE -> strings = stringPool(buffer, offset)
        RES_XML_RESOURCE_MAP_TYPE ->
          resourceIds =
            IntArray((size - headerSize) / 4) { buffer.getInt(offset + headerSize + it * 4) }
        RES_XML_START_ELEMENT_TYPE -> {
          val ext = offset + headerSize
          val element = strings.getOrNull(buffer.getInt(ext + 4))
          if (element == "manifest" || element == "activity" || element == "activity-alias") {
            val attributeStart = buffer.getShort(ext + 8).toInt() and 0xffff
            val attributeSize = buffer.getShort(ext + 10).toInt() and 0xffff
            val count = buffer.getShort(ext + 12).toInt() and 0xffff
            var name: String? = null
            var category: String? = null
            for (i in 0 until count) {
              val at = ext + attributeStart + i * attributeSize
              val nameIndex = buffer.getInt(at + 4)
              val id = resourceIds.getOrElse(nameIndex) { 0 }
              val attribute = strings.getOrNull(nameIndex)
              val raw = buffer.getInt(at + 8)
              val dataType = bytes[at + 15].toInt() and 0xff
              val data = buffer.getInt(at + 16)
              val text =
                when {
                  raw >= 0 -> strings.getOrNull(raw)
                  dataType == TYPE_STRING -> strings.getOrNull(data)
                  else -> null
                }
              when {
                element == "manifest" && attribute == "package" -> packageName = text ?: ""
                id == ATTR_NAME || attribute == "name" -> name = text
                id == ATTR_REQUIRED_DISPLAY_CATEGORY || attribute == "requiredDisplayCategory" ->
                  category = text
              }
            }
            if (
              (element == "activity" || element == "activity-alias") &&
                !name.isNullOrEmpty() &&
                category in PROJECTED_DISPLAY_CATEGORIES
            ) {
              return qualify(packageName, name)
            }
          }
        }
      }
      offset += size
    }
    return null
  }

  private fun qualify(packageName: String, name: String): String =
    when {
      name.startsWith(".") -> packageName + name
      '.' !in name && packageName.isNotEmpty() -> "$packageName.$name"
      else -> name
    }

  /** Whether a binary manifest's string pool holds [s], in UTF-8 or UTF-16 as aapt2 writes it. */
  private fun containsString(bytes: ByteArray, s: String): Boolean =
    indexOf(bytes, s.toByteArray(Charsets.UTF_8)) >= 0 ||
      indexOf(bytes, s.toByteArray(Charsets.UTF_16LE)) >= 0

  private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
    if (needle.isEmpty()) return 0
    outer@ for (i in 0..haystack.size - needle.size) {
      for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
      return i
    }
    return -1
  }

  /**
   * [apk]'s processes, each fully named as `Application.getProcessName()` gives it: the app's
   * default process first (the package, unless `<application android:process>` names another), then
   * each other `android:process` its components declare (`:remote` is `<package>:remote`). Empty
   * when it has no manifest to read.
   */
  fun processes(apk: File): List<String> = withManifest(apk, ::processes).orEmpty()

  private const val ATTR_PROCESS = 0x01010011
  private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
  private val COMPONENTS = setOf("activity", "activity-alias", "service", "receiver", "provider")

  /**
   * Each attribute of `<manifest>`, `<application>` and the components in a binary manifest, as
   * [visit] (element, attribute name, resource id, data type, data, string value).
   */
  private fun forEachAttribute(
    bytes: ByteArray,
    visit: (String, String?, Int, Int, Int, String?) -> Unit,
  ) {
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var strings: List<String> = emptyList()
    var resourceIds = IntArray(0)
    var offset = buffer.getShort(2).toInt() and 0xffff
    while (offset + 8 <= bytes.size) {
      val type = buffer.getShort(offset).toInt() and 0xffff
      val headerSize = buffer.getShort(offset + 2).toInt() and 0xffff
      val size = buffer.getInt(offset + 4)
      if (size <= 0 || offset + size > bytes.size) break
      when (type) {
        RES_STRING_POOL_TYPE -> strings = stringPool(buffer, offset)
        RES_XML_RESOURCE_MAP_TYPE ->
          resourceIds =
            IntArray((size - headerSize) / 4) { buffer.getInt(offset + headerSize + it * 4) }
        RES_XML_START_ELEMENT_TYPE -> {
          val ext = offset + headerSize
          val element = strings.getOrNull(buffer.getInt(ext + 4))
          if (element == "manifest" || element == "application" || element in COMPONENTS) {
            val attributeStart = buffer.getShort(ext + 8).toInt() and 0xffff
            val attributeSize = buffer.getShort(ext + 10).toInt() and 0xffff
            val count = buffer.getShort(ext + 12).toInt() and 0xffff
            for (i in 0 until count) {
              val at = ext + attributeStart + i * attributeSize
              val nameIndex = buffer.getInt(at + 4)
              val raw = buffer.getInt(at + 8)
              val dataType = bytes[at + 15].toInt() and 0xff
              val data = buffer.getInt(at + 16)
              val text =
                when {
                  raw >= 0 -> strings.getOrNull(raw)
                  dataType == TYPE_STRING -> strings.getOrNull(data)
                  else -> null
                }
              visit(
                element!!,
                strings.getOrNull(nameIndex),
                resourceIds.getOrElse(nameIndex) { 0 },
                dataType,
                data,
                text,
              )
            }
          }
        }
      }
      offset += size
    }
  }

  /** As [processes] of an APK, from its binary manifest. */
  fun processes(bytes: ByteArray): List<String> {
    var pkg: String? = null
    var application: String? = null
    val declared = mutableListOf<String>()
    forEachAttribute(bytes) { element, attribute, id, _, _, text ->
      if (element == "manifest" && attribute == "package") pkg = text
      if (element != "manifest" && (id == ATTR_PROCESS || attribute == "process")) {
        if (element == "application") application = text else text?.let(declared::add)
      }
    }
    val name = pkg ?: return emptyList()
    fun full(process: String?): String? =
      when {
        process.isNullOrEmpty() -> null
        process.startsWith(":") -> name + process
        else -> process
      }
    return (listOf(full(application) ?: name) + declared.mapNotNull(::full)).distinct()
  }

  private const val ATTR_HAS_CODE = 0x0101000c
  private const val TYPE_INT_BOOLEAN = 0x12

  /** `<application android:hasCode>`: false for a resource-only APK, whose dex is never run. */
  fun hasCode(bytes: ByteArray): Boolean {
    var hasCode = true
    forEachAttribute(bytes) { element, attribute, id, dataType, data, text ->
      if (element == "application" && (id == ATTR_HAS_CODE || attribute == "hasCode")) {
        hasCode = if (dataType == TYPE_INT_BOOLEAN) data != 0 else text?.toBoolean() ?: true
      }
    }
    return hasCode
  }

  /** The `package` of a binary manifest's `<manifest>` element. */
  fun name(bytes: ByteArray): String? {
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var strings: List<String> = emptyList()
    var offset = buffer.getShort(2).toInt() and 0xffff
    while (offset + 8 <= bytes.size) {
      val type = buffer.getShort(offset).toInt() and 0xffff
      val headerSize = buffer.getShort(offset + 2).toInt() and 0xffff
      val size = buffer.getInt(offset + 4)
      if (size <= 0 || offset + size > bytes.size) break
      when (type) {
        RES_STRING_POOL_TYPE -> strings = stringPool(buffer, offset)
        RES_XML_START_ELEMENT_TYPE -> {
          val ext = offset + headerSize
          if (strings.getOrNull(buffer.getInt(ext + 4)) == "manifest") {
            val attributeStart = buffer.getShort(ext + 8).toInt() and 0xffff
            val attributeSize = buffer.getShort(ext + 10).toInt() and 0xffff
            val count = buffer.getShort(ext + 12).toInt() and 0xffff
            for (i in 0 until count) {
              val at = ext + attributeStart + i * attributeSize
              if (strings.getOrNull(buffer.getInt(at + 4)) != "package") continue
              val raw = buffer.getInt(at + 8)
              val dataType = bytes[at + 15].toInt() and 0xff
              val data = buffer.getInt(at + 16)
              return when {
                raw >= 0 -> strings.getOrNull(raw)
                dataType == TYPE_STRING -> strings.getOrNull(data)
                else -> null
              }
            }
            return null
          }
        }
      }
      offset += size
    }
    return null
  }

  /**
   * A chunk's strings, each decoded when first asked for, and only from inside the manifest: a
   * pool's count and lengths are the APK's to choose, and every index may name the same long
   * string, so decoding them all at once could cost far more than the manifest's own size.
   */
  private fun stringPool(buffer: ByteBuffer, chunk: Int): List<String> {
    val limit = buffer.limit()
    val chunkSize = buffer.getInt(chunk + 4)
    val count = buffer.getInt(chunk + 8)
    val flags = buffer.getInt(chunk + 16)
    val stringsStart = buffer.getInt(chunk + 20)
    val headerSize = buffer.getShort(chunk + 2).toInt() and 0xffff
    val utf8 = flags and UTF8_FLAG != 0
    if (count < 0 || headerSize < 28 || count > (chunkSize - headerSize) / 4) return emptyList()
    val decoded = HashMap<Int, String>()
    return object : AbstractList<String>() {
      override val size: Int = count

      override fun get(index: Int): String {
        if (index !in 0 until count) throw IndexOutOfBoundsException("$index")
        return decoded.getOrPut(index) {
          val at = chunk.toLong() + stringsStart + buffer.getInt(chunk + headerSize + index * 4)
          if (at < 0 || at >= limit) ""
          else if (utf8) utf8String(buffer, at.toInt()) else utf16String(buffer, at.toInt())
        }
      }
    }
  }

  private fun utf8String(buffer: ByteBuffer, start: Int): String {
    var at = start
    // UTF-16 length, then UTF-8 length; each one byte, or two with the high bit set.
    at += if (buffer.get(at).toInt() and 0x80 != 0) 2 else 1
    var length = buffer.get(at).toInt() and 0xff
    if (length and 0x80 != 0) {
      length = ((length and 0x7f) shl 8) or (buffer.get(at + 1).toInt() and 0xff)
      at += 2
    } else {
      at += 1
    }
    if (at.toLong() + length > buffer.limit()) return ""
    return String(ByteArray(length) { buffer.get(at + it) }, Charsets.UTF_8)
  }

  private fun utf16String(buffer: ByteBuffer, start: Int): String {
    var at = start
    var length = buffer.getShort(at).toInt() and 0xffff
    if (length and 0x8000 != 0) {
      length = ((length and 0x7fff) shl 16) or (buffer.getShort(at + 2).toInt() and 0xffff)
      at += 4
    } else {
      at += 2
    }
    if (at.toLong() + length.toLong() * 2 > buffer.limit()) return ""
    return String(CharArray(length) { buffer.getShort(at + it * 2).toInt().toChar() })
  }
}

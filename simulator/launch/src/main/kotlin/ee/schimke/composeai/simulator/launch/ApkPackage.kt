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

  /** [apk]'s package, or null when it has no manifest to read. */
  fun name(apk: File): String? = runCatching {
    ZipFile(apk).use { zip ->
      zip.getEntry("AndroidManifest.xml")?.let { name(zip.getInputStream(it).readBytes()) }
    }
  }
    .getOrNull()
    ?.ifEmpty { null }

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

  private fun stringPool(buffer: ByteBuffer, chunk: Int): List<String> {
    val count = buffer.getInt(chunk + 8)
    val flags = buffer.getInt(chunk + 16)
    val stringsStart = buffer.getInt(chunk + 20)
    val headerSize = buffer.getShort(chunk + 2).toInt() and 0xffff
    val utf8 = flags and UTF8_FLAG != 0
    return List(count) { i ->
      val at = chunk + stringsStart + buffer.getInt(chunk + headerSize + i * 4)
      if (utf8) utf8String(buffer, at) else utf16String(buffer, at)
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
    return String(CharArray(length) { buffer.getShort(at + it * 2).toInt().toChar() })
  }
}

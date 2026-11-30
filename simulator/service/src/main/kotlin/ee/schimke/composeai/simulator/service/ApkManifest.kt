package ee.schimke.composeai.simulator.service

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Just enough of an APK's binary `AndroidManifest.xml` (Android Binary XML, AXML) for the registry:
 * its `package` attribute, and whether a string appears in its string pool. A copy of the preview
 * server's watch-face runtime reader, kept here so this service depends on nothing of `:server`.
 */
internal object ApkManifest {
  internal fun isBinaryXml(bytes: ByteArray): Boolean =
    bytes.size >= 8 &&
      (ByteBuffer.wrap(bytes, 0, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF) ==
        0x0003

  /** Extracts the `<manifest package="…">` attribute from an Android Binary XML (AXML) buffer. */
  internal fun readBinaryXmlPackageName(bytes: ByteArray): String? {
    if (!isBinaryXml(bytes)) return null
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val headerSize = buf.getShort(2).toInt() and 0xFFFF
    var offset = headerSize
    var strings: List<String>? = null

    while (offset + 8 <= bytes.size) {
      val chunkType = buf.getShort(offset).toInt() and 0xFFFF
      val chunkHeaderSize = buf.getShort(offset + 2).toInt() and 0xFFFF
      val chunkSize = buf.getInt(offset + 4)
      if (chunkSize <= 0 || offset + chunkSize > bytes.size) break

      when (chunkType) {
        0x0001 -> strings = parseStringPool(bytes, offset, chunkHeaderSize, chunkSize)
        0x0102 -> {
          val pool = strings ?: return null
          if (offset + chunkHeaderSize + 20 > bytes.size) return null
          val body = offset + chunkHeaderSize
          val nameIdx = buf.getInt(body + 4)
          if (pool.getOrNull(nameIdx) == "manifest") {
            val attrStart = buf.getShort(body + 8).toInt() and 0xFFFF
            val attrSize = buf.getShort(body + 10).toInt() and 0xFFFF
            val attrCount = buf.getShort(body + 12).toInt() and 0xFFFF
            val attrsOffset = body + attrStart
            for (i in 0 until attrCount) {
              val attrOffset = attrsOffset + i * attrSize
              if (attrOffset + 20 > offset + chunkSize) break
              val attrNameIdx = buf.getInt(attrOffset + 4)
              if (pool.getOrNull(attrNameIdx) == "package") {
                val rawValueIdx = buf.getInt(attrOffset + 8)
                if (rawValueIdx >= 0) {
                  return pool.getOrNull(rawValueIdx)
                }
                val dataType = bytes[attrOffset + 15].toInt() and 0xFF
                val data = buf.getInt(attrOffset + 16)
                if (dataType == 0x03) {
                  return pool.getOrNull(data)
                }
              }
            }
          }
        }
      }
      offset += chunkSize
    }
    return null
  }

  private fun parseStringPool(
    bytes: ByteArray,
    chunkOffset: Int,
    chunkHeaderSize: Int,
    chunkSize: Int,
  ): List<String> {
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val stringCount = buf.getInt(chunkOffset + 8)
    val flags = buf.getInt(chunkOffset + 16)
    val stringsStart = buf.getInt(chunkOffset + 20)
    val isUtf8 = (flags and 0x100) != 0
    val poolDataStart = chunkOffset + stringsStart
    val chunkEnd = chunkOffset + chunkSize
    val offsetsBase = chunkOffset + chunkHeaderSize
    if (stringCount <= 0 || offsetsBase + stringCount * 4 > chunkEnd) return emptyList()

    val result = ArrayList<String>(stringCount)
    for (i in 0 until stringCount) {
      val strOffset = poolDataStart + buf.getInt(offsetsBase + i * 4)
      if (strOffset < poolDataStart || strOffset >= chunkEnd) {
        result += ""
        continue
      }
      if (isUtf8) {
        var p = strOffset
        // Skip UTF-16 length (1 or 2 bytes)
        val u16First = bytes[p++].toInt() and 0xFF
        if ((u16First and 0x80) != 0 && p < chunkEnd) p++
        if (p >= chunkEnd) {
          result += ""
          continue
        }
        val u8First = bytes[p++].toInt() and 0xFF
        val byteLen =
          if ((u8First and 0x80) != 0 && p < chunkEnd) {
            ((u8First and 0x7F) shl 8) or (bytes[p++].toInt() and 0xFF)
          } else {
            u8First
          }
        val safeLen = byteLen.coerceAtMost((chunkEnd - p).coerceAtLeast(0))
        result += String(bytes, p, safeLen, Charsets.UTF_8)
      } else {
        var p = strOffset
        if (p + 2 > chunkEnd) {
          result += ""
          continue
        }
        val first = buf.getShort(p).toInt() and 0xFFFF
        p += 2
        val charLen =
          if ((first and 0x8000) != 0 && p + 2 <= chunkEnd) {
            val low = buf.getShort(p).toInt() and 0xFFFF
            p += 2
            ((first and 0x7FFF) shl 16) or low
          } else {
            first
          }
        val byteLen = (charLen * 2).coerceAtMost((chunkEnd - p).coerceAtLeast(0))
        result += String(bytes, p, byteLen, Charsets.UTF_16LE)
      }
    }
    return result
  }

  internal fun binaryXmlContainsString(bytes: ByteArray, needle: String): Boolean {
    val utf8 = needle.toByteArray(Charsets.UTF_8)
    val utf16 = needle.toByteArray(Charsets.UTF_16LE)
    return indexOfBytes(bytes, utf8) >= 0 || indexOfBytes(bytes, utf16) >= 0
  }

  private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
    if (needle.isEmpty() || haystack.size < needle.size) return -1
    val max = haystack.size - needle.size
    outer@ for (i in 0..max) {
      if (haystack[i] != needle[0]) continue
      for (j in 1 until needle.size) {
        if (haystack[i + j] != needle[j]) continue@outer
      }
      return i
    }
    return -1
  }
}

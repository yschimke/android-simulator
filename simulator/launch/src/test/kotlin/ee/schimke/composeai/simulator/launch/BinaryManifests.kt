package ee.schimke.composeai.simulator.launch

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Binary `AndroidManifest.xml`s as aapt2 writes them, as small as [ApkPackage] reads. */
internal object BinaryManifests {
  /**
   * `<manifest package>` with `<application>` and a `<service android:process>` per [processes].
   */
  fun manifest(
    pkg: String,
    processes: List<String> = emptyList(),
    extraStrings: List<String> = emptyList(),
    hasCode: Boolean? = null,
    activities: List<Pair<String, String?>> = emptyList(),
  ): ByteArray {
    val strings = mutableListOf("manifest", "package", pkg, "application", "service", "process")
    fun index(s: String) =
      strings.indexOf(s).takeIf { it >= 0 } ?: strings.size.also { strings += s }
    processes.forEach(::index)
    // In the pool only, as a `<property android:name>` would put it there.
    extraStrings.forEach(::index)
    val application = hasCode?.let { listOf(index("hasCode") to index("$it")) }.orEmpty()
    val activityElements = activities.map { (name, displayCategory) ->
      val attrs = buildList {
        add(index("name") to index(name))
        if (displayCategory != null) {
          add(index("requiredDisplayCategory") to index(displayCategory))
        }
      }
      element(index("activity"), attrs)
    }
    val elements =
      listOf(element(0, listOf(1 to 2)), element(3, application)) +
        processes.map { element(4, listOf(5 to index(it))) } +
        activityElements
    val pool = stringPool(strings)
    val body = pool + elements.fold(ByteArray(0)) { a, b -> a + b }
    return header(0x0003, 8, 8 + body.size) + body
  }

  /** A string pool claiming [count] strings, every offset at one string of [length] bytes. */
  fun aliasedPool(count: Int, length: Int): ByteArray {
    val offsets = count * 4
    val string =
      byteArrayOf(0, (0x80 or (length shr 8)).toByte(), length.toByte()) +
        ByteArray(length) { 'a'.code.toByte() } +
        0
    val size = 28 + offsets + string.size
    val pool =
      ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
        putShort(0x0001)
        putShort(28)
        putInt(size)
        putInt(count)
        putInt(0)
        putInt(1 shl 8)
        putInt(28 + offsets)
        putInt(0)
        repeat(count) { putInt(0) }
        put(string)
      }
    return header(0x0003, 8, 8 + size) + pool.array() + element(0, listOf(0 to 0))
  }

  /** An APK holding [manifest], and each of [entries]. */
  fun apk(file: File, manifest: ByteArray, entries: Map<String, ByteArray> = emptyMap()): File =
    file.apply {
      ZipOutputStream(outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
        zip.write(manifest)
        zip.closeEntry()
        for ((name, bytes) in entries) {
          zip.putNextEntry(ZipEntry(name))
          zip.write(bytes)
          zip.closeEntry()
        }
      }
    }

  private fun header(type: Int, headerSize: Int, size: Int): ByteArray =
    ByteBuffer.allocate(8)
      .order(ByteOrder.LITTLE_ENDIAN)
      .putShort(type.toShort())
      .putShort(headerSize.toShort())
      .putInt(size)
      .array()

  private fun stringPool(strings: List<String>): ByteArray {
    val encoded = strings.map {
      val bytes = it.toByteArray()
      byteArrayOf(it.length.toByte(), bytes.size.toByte()) + bytes + 0
    }
    val offsets = encoded.runningFold(0) { at, s -> at + s.size }.dropLast(1)
    val data = encoded.fold(ByteArray(0)) { a, b -> a + b }
    val padded = data + ByteArray((4 - data.size % 4) % 4)
    val size = 28 + strings.size * 4 + padded.size
    return ByteBuffer.allocate(size)
      .order(ByteOrder.LITTLE_ENDIAN)
      .apply {
        putShort(0x0001)
        putShort(28)
        putInt(size)
        putInt(strings.size)
        putInt(0)
        putInt(1 shl 8)
        putInt(28 + strings.size * 4)
        putInt(0)
        offsets.forEach { putInt(it) }
        put(padded)
      }
      .array()
  }

  /** A start element named by string [name], with (name, string value) attributes. */
  private fun element(name: Int, attributes: List<Pair<Int, Int>>): ByteArray {
    val size = 16 + 20 + attributes.size * 20
    return ByteBuffer.allocate(size)
      .order(ByteOrder.LITTLE_ENDIAN)
      .apply {
        putShort(0x0102)
        putShort(16)
        putInt(size)
        putInt(1)
        putInt(-1)
        putInt(-1)
        putInt(name)
        putShort(20)
        putShort(20)
        putShort(attributes.size.toShort())
        putShort(0)
        putShort(0)
        putShort(0)
        for ((attr, value) in attributes) {
          putInt(-1)
          putInt(attr)
          putInt(value)
          putShort(8)
          put(0)
          put(0x03)
          putInt(value)
        }
      }
      .array()
  }
}

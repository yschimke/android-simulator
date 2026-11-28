package ee.schimke.composeai.cli.simulator.desktop

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * A compiled (binary) XML file of an APK, as a tree: the manifest, an adaptive icon, a vector
 * drawable. Attributes keep their typed values ([Attr.dataType], [Attr.data]) and are found by name
 * or by resource id, so a file whose attribute names were stripped still reads.
 */
internal object BinaryXml {

  class Attr(
    val name: String,
    val resId: Int,
    /** The attribute's raw string, when it kept one (a literal the compiler did not type). */
    val raw: String?,
    val dataType: Int,
    val data: Int,
  ) {
    /** The value as a string: the raw one, or the string pool entry a string value names. */
    val string: String?
      get() = raw ?: if (dataType == TYPE_STRING) stringValue else null

    internal var stringValue: String? = null
  }

  class Element(val name: String, val attrs: List<Attr>, val children: MutableList<Element>) {
    fun attr(name: String): Attr? {
      val id = ANDROID_ATTRS[name]
      return attrs.firstOrNull { (id != null && it.resId == id) || it.name == name }
    }

    fun child(name: String): Element? = children.firstOrNull { it.name == name }

    /** Every element below this one, depth first. */
    fun descendants(): Sequence<Element> = sequence {
      for (c in children) {
        yield(c)
        yieldAll(c.descendants())
      }
    }
  }

  const val TYPE_NULL = 0x00
  const val TYPE_REFERENCE = 0x01
  const val TYPE_ATTRIBUTE = 0x02
  const val TYPE_STRING = 0x03
  const val TYPE_FLOAT = 0x04
  const val TYPE_DIMENSION = 0x05
  const val TYPE_FRACTION = 0x06
  const val TYPE_INT_DEC = 0x10
  const val TYPE_INT_HEX = 0x11
  const val TYPE_INT_BOOLEAN = 0x12
  const val TYPE_FIRST_COLOR = 0x1c
  const val TYPE_LAST_COLOR = 0x1f

  /** The `android:` attributes read here, by name: their ids in `android.R.attr`. */
  val ANDROID_ATTRS: Map<String, Int> =
    mapOf(
      "label" to 0x01010001,
      "icon" to 0x01010002,
      "name" to 0x01010003,
      "roundIcon" to 0x0101052c,
      "appCategory" to 0x01010545,
      "width" to 0x01010159,
      "height" to 0x01010155,
      "viewportWidth" to 0x01010402,
      "viewportHeight" to 0x01010403,
      "pathData" to 0x01010405,
      "fillColor" to 0x01010404,
      "strokeColor" to 0x01010406,
      "strokeWidth" to 0x01010407,
      "fillAlpha" to 0x010104cc,
      "strokeAlpha" to 0x010104cb,
      "fillType" to 0x0101051e,
      "rotation" to 0x01010326,
      "pivotX" to 0x010101b5,
      "pivotY" to 0x010101b6,
      "scaleX" to 0x01010324,
      "scaleY" to 0x01010325,
      "translateX" to 0x0101045a,
      "translateY" to 0x0101045b,
      "alpha" to 0x0101031f,
      "drawable" to 0x01010199,
      "color" to 0x010101a5,
      "inset" to 0x010104b5,
      "insetLeft" to 0x010101b7,
      "insetRight" to 0x010101b8,
      "insetTop" to 0x010101b9,
      "insetBottom" to 0x010101ba,
      "startColor" to 0x0101019d,
      "endColor" to 0x0101019e,
      "centerColor" to 0x0101020b,
      "type" to 0x010101a1,
      "startX" to 0x01010510,
      "startY" to 0x01010511,
      "endX" to 0x01010512,
      "endY" to 0x01010513,
      "centerX" to 0x010101a2,
      "centerY" to 0x010101a3,
      "gradientRadius" to 0x010101a4,
      "offset" to 0x01010514,
    )

  private const val RES_STRING_POOL_TYPE = 0x0001
  private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
  private const val RES_XML_START_ELEMENT_TYPE = 0x0102
  private const val RES_XML_END_ELEMENT_TYPE = 0x0103
  private const val UTF8_FLAG = 0x100

  /** The root element of [bytes], or null when it is not binary XML. */
  fun parse(bytes: ByteArray): Element? = runCatching { parseOrThrow(bytes) }.getOrNull()

  private fun parseOrThrow(bytes: ByteArray): Element? {
    if (bytes.size < 8) return null
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if ((b.getShort(0).toInt() and 0xffff) != 0x0003) return null
    var strings: List<String> = emptyList()
    var ids = IntArray(0)
    val stack = ArrayDeque<Element>()
    var root: Element? = null
    var offset = b.getShort(2).toInt() and 0xffff
    while (offset + 8 <= bytes.size) {
      val type = b.getShort(offset).toInt() and 0xffff
      val headerSize = b.getShort(offset + 2).toInt() and 0xffff
      val size = b.getInt(offset + 4)
      if (size <= 0 || offset + size > bytes.size) break
      when (type) {
        RES_STRING_POOL_TYPE -> strings = stringPool(b, offset)
        RES_XML_RESOURCE_MAP_TYPE ->
          ids = IntArray((size - headerSize) / 4) { b.getInt(offset + headerSize + it * 4) }
        RES_XML_START_ELEMENT_TYPE -> {
          val ext = offset + headerSize
          val name = strings.getOrNull(b.getInt(ext + 4)) ?: ""
          val attributeStart = b.getShort(ext + 8).toInt() and 0xffff
          val attributeSize = b.getShort(ext + 10).toInt() and 0xffff
          val count = b.getShort(ext + 12).toInt() and 0xffff
          val attrs =
            (0 until count).map { i ->
              val at = ext + attributeStart + i * attributeSize
              val nameIndex = b.getInt(at + 4)
              val raw = b.getInt(at + 8)
              val dataType = bytes[at + 15].toInt() and 0xff
              val data = b.getInt(at + 16)
              Attr(
                  strings.getOrNull(nameIndex) ?: "",
                  ids.getOrElse(nameIndex) { 0 },
                  if (raw >= 0) strings.getOrNull(raw) else null,
                  dataType,
                  data,
                )
                .also { if (dataType == TYPE_STRING) it.stringValue = strings.getOrNull(data) }
            }
          val element = Element(name, attrs, mutableListOf())
          stack.lastOrNull()?.children?.add(element) ?: run { if (root == null) root = element }
          stack.addLast(element)
        }
        RES_XML_END_ELEMENT_TYPE -> stack.removeLastOrNull()
      }
      offset += size
    }
    return root
  }

  private fun stringPool(b: ByteBuffer, chunk: Int): List<String> {
    val headerSize = b.getShort(chunk + 2).toInt() and 0xffff
    val count = b.getInt(chunk + 8)
    val utf8 = b.getInt(chunk + 16) and UTF8_FLAG != 0
    val stringsStart = b.getInt(chunk + 20)
    return (0 until count).map { i ->
      val at = chunk + stringsStart + b.getInt(chunk + headerSize + i * 4)
      if (utf8) utf8(b, at) else utf16(b, at)
    }
  }

  private fun utf8(b: ByteBuffer, start: Int): String {
    var p = start
    p += if (b.get(p).toInt() and 0x80 != 0) 2 else 1
    var len = b.get(p).toInt() and 0xff
    if (len and 0x80 != 0) {
      len = ((len and 0x7f) shl 8) or (b.get(p + 1).toInt() and 0xff)
      p += 2
    } else {
      p += 1
    }
    val bytes = ByteArray(len) { b.get(p + it) }
    return String(bytes, StandardCharsets.UTF_8)
  }

  private fun utf16(b: ByteBuffer, start: Int): String {
    var p = start
    var len = b.getShort(p).toInt() and 0xffff
    if (len and 0x8000 != 0) {
      len = ((len and 0x7fff) shl 16) or (b.getShort(p + 2).toInt() and 0xffff)
      p += 4
    } else {
      p += 2
    }
    return String(CharArray(len) { b.getChar(p + it * 2) })
  }

  /** A `TYPE_FLOAT` attribute's value. */
  fun float(attr: Attr): Float = java.lang.Float.intBitsToFloat(attr.data)

  /** A `TYPE_DIMENSION` value in its own unit (dp, px, sp: all one here). */
  fun dimension(data: Int): Float {
    val radix = (data shr 4) and 0x3
    val mantissa = (data shr 8).toFloat()
    val scale =
      when (radix) {
        0 -> 1f
        1 -> 1f / (1 shl 7)
        2 -> 1f / (1 shl 15)
        else -> 1f / (1 shl 23)
      }
    return mantissa * scale
  }

  /** A `TYPE_FRACTION` value, as a fraction of one (`25%` is 0.25). */
  fun fraction(data: Int): Float = dimension(data)
}

package ee.schimke.composeai.cli.simulator.desktop

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import javax.imageio.ImageIO

/** The icon formats a desktop launcher entry needs, written from images of one icon. */
internal object IconFiles {

  /** The sizes a Linux desktop's hicolor theme gets, each in `<n>x<n>/apps/`. */
  val HICOLOR_SIZES = listOf(48, 64, 128, 256, 512)

  /** A `.icns`'s PNG members, by type: 16 to 512 points at 1× and 2×. */
  val ICNS_TYPES =
    listOf(
      "icp4" to 16,
      "ic11" to 32,
      "icp5" to 32,
      "ic12" to 64,
      "ic07" to 128,
      "ic13" to 256,
      "ic08" to 256,
      "ic14" to 512,
      "ic09" to 512,
      "ic10" to 1024,
    )

  /** The sizes in a Windows `.ico`. */
  val ICO_SIZES = listOf(16, 24, 32, 48, 64, 128, 256)

  fun png(image: BufferedImage): ByteArray =
    ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()

  /**
   * An Apple icon file: the `icns` magic and length, then a PNG of each size, each as a four-letter
   * type and its length (big-endian, both counting their own eight bytes).
   */
  fun icns(render: (Int) -> BufferedImage): ByteArray {
    val pngs = mutableMapOf<Int, ByteArray>()
    val members = ICNS_TYPES.map { (type, size) ->
      type to pngs.getOrPut(size) { png(render(size)) }
    }
    val out = ByteArrayOutputStream()
    val data = DataOutputStream(out)
    data.writeBytes("icns")
    data.writeInt(8 + members.sumOf { 8 + it.second.size })
    for ((type, bytes) in members) {
      data.writeBytes(type)
      data.writeInt(8 + bytes.size)
      data.write(bytes)
    }
    data.flush()
    return out.toByteArray()
  }

  /**
   * A Windows icon file whose images are PNGs (Vista and later): a directory of 16-byte entries
   * (width and height, 0 meaning 256; 32 bits per pixel; size and offset, little-endian), then the
   * images.
   */
  fun ico(render: (Int) -> BufferedImage): ByteArray {
    val images = ICO_SIZES.map { it to png(render(it)) }
    val out = ByteArrayOutputStream()
    fun le16(v: Int) {
      out.write(v and 0xff)
      out.write((v ushr 8) and 0xff)
    }
    fun le32(v: Int) {
      le16(v and 0xffff)
      le16((v ushr 16) and 0xffff)
    }
    le16(0)
    le16(1)
    le16(images.size)
    var offset = 6 + 16 * images.size
    for ((size, bytes) in images) {
      out.write(if (size >= 256) 0 else size)
      out.write(if (size >= 256) 0 else size)
      out.write(0)
      out.write(0)
      le16(1)
      le16(32)
      le32(bytes.size)
      le32(offset)
      offset += bytes.size
    }
    images.forEach { out.write(it.second) }
    return out.toByteArray()
  }
}

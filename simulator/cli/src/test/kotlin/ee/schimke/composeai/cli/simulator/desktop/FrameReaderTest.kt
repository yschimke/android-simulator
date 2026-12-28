package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * [FrameReader] against a file written as `:simulator-core`'s `FrameStream` writes it: the header,
 * the sequence lock, both byte orders and a file that grows.
 */
val FrameReaderTest by testSuite {
  testFixture { FrameReaderFixture() } asContextForEach
    {
      test("reads a frame once, as RGB for BGRA bytes") {
        val file = File(dir, "bgra")
        val writer = Writer(file, 4)
        // B, G, R, A: a red pixel, then a blue one.
        writer.write(
          2,
          1,
          { i -> if (i == 0) byteArrayOf(0, 0, -1, -1) else byteArrayOf(-1, 0, 0, -1) },
        )
        FrameReader(file).use { reader ->
          val frame = assertNotNull(reader.read())
          assertEquals(BufferedImage.TYPE_INT_RGB, frame.image.type)
          assertEquals(0xFF0000, frame.image.getRGB(0, 0) and 0xFFFFFF)
          assertEquals(0x0000FF, frame.image.getRGB(1, 0) and 0xFFFFFF)
          assertEquals(120, frame.writeMicros)
          assertNull(reader.read(), "the same frame again is not a new one")
        }
      }

      test("reads RGBA bytes as BGR") {
        val file = File(dir, "rgba")
        val writer = Writer(file, 1)
        // R, G, B, A: red.
        writer.write(1, 1, { byteArrayOf(-1, 0, 0, -1) }, order = FrameReader.RGBA)
        FrameReader(file).use { reader ->
          val frame = assertNotNull(reader.read())
          assertEquals(BufferedImage.TYPE_INT_BGR, frame.image.type)
          assertEquals(0xFF0000, frame.image.getRGB(0, 0) and 0xFFFFFF)
        }
      }

      test("waits out a frame being written") {
        val file = File(dir, "odd")
        val writer = Writer(file, 1)
        writer.write(1, 1, { byteArrayOf(0, 0, 0, -1) })
        FrameReader(file).use { reader ->
          assertNotNull(reader.read())
          // Mid-write: the sequence is odd.
          writer.map.putLong(FrameReader.SEQUENCE, ++writer.sequence)
          writer.map.putLong(FrameReader.CAPTURED, System.nanoTime())
          assertNull(reader.read())
          writer.map.putLong(FrameReader.SEQUENCE, ++writer.sequence)
          assertNotNull(reader.read())
        }
      }

      test("follows a file that grows, and reuses an image of the same size") {
        val file = File(dir, "grow")
        val writer = Writer(file, 1)
        writer.write(1, 1, { byteArrayOf(0, 0, 0, -1) })
        FrameReader(file).use { reader ->
          val first = assertNotNull(reader.read())
          writer.write(3, 2, { byteArrayOf(0, -1, 0, -1) })
          val bigger = assertNotNull(reader.read(first.image))
          assertEquals(3, bigger.image.width)
          assertEquals(0x00FF00, bigger.image.getRGB(2, 1) and 0xFFFFFF)
          writer.write(3, 2, { byteArrayOf(0, 0, -1, -1) })
          val again = assertNotNull(reader.read(bigger.image))
          assertSame(bigger.image, again.image)
        }
      }

      test("nothing before the simulator writes") {
        FrameReader(File(dir, "missing")).use { assertNull(it.read()) }
      }
    }
}

private class FrameReaderFixture {
  val dir = Files.createTempDirectory("frames").toFile().apply { deleteOnExit() }
}

/** FrameStream's side, for the test: writes [pixels] (one int per pixel) as [order]. */
private class Writer(val file: File, pixels: Int) {
  val raf = RandomAccessFile(file, "rw")
  var map: MappedByteBuffer = map(pixels)
  var sequence = 0L

  fun map(pixels: Int): MappedByteBuffer {
    val size = FrameReader.HEADER + pixels * 4L
    if (raf.length() < size) raf.setLength(size)
    return raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, size).also {
      it.order(ByteOrder.LITTLE_ENDIAN)
      it.putInt(0, FrameReader.MAGIC)
      it.putInt(4, 1)
      it.putInt(FrameReader.CAPACITY, pixels)
    }
  }

  fun write(width: Int, height: Int, bytes: (Int) -> ByteArray, order: Int = FrameReader.BGRA) {
    if (FrameReader.HEADER + width * height * 4L > map.capacity()) map = map(width * height)
    map.putLong(FrameReader.SEQUENCE, ++sequence)
    for (i in 0 until width * height) {
      map.put(FrameReader.HEADER + i * 4, bytes(i), 0, 4)
    }
    map.putInt(FrameReader.WIDTH, width)
    map.putInt(FrameReader.HEIGHT, height)
    map.putLong(FrameReader.CAPTURED, System.nanoTime())
    map.putInt(FrameReader.ORDER, order)
    map.putInt(FrameReader.WRITE_MICROS, 120)
    map.putLong(FrameReader.FRAMES, sequence / 2 + 1)
    map.putLong(FrameReader.SEQUENCE, ++sequence)
  }
}

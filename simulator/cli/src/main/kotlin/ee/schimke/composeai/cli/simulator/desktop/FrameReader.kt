package ee.schimke.composeai.cli.simulator.desktop

import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.File
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Reads the frames `:simulator-core`'s `FrameStream` writes into [file], a memory-mapped file the
 * simulator JVM shares with this one. The layout and the sequence lock are `FrameStream`'s: a frame
 * is taken when the sequence is even and new, its pixels are copied straight into a
 * [BufferedImage]'s own array, and the copy is kept only if the sequence has not moved meanwhile.
 *
 * Not thread-safe: one thread polls.
 */
internal class FrameReader(private val file: File) : AutoCloseable {

  /** A whole frame: its pixels, and when and how fast the simulator wrote it. */
  class Frame(
    val image: BufferedImage,
    val sequence: Long,
    /** `System.nanoTime()` in the simulator JVM when it captured the frame; one host, one clock. */
    val capturedNanos: Long,
    val writeMicros: Int,
    /** Frames the simulator has written so far. */
    val written: Long,
  )

  private var channel: FileChannel? = null
  private var map: MappedByteBuffer? = null
  private var lastSequence = -1L
  private var lastCaptured = -1L

  /**
   * The newest whole frame if it is newer than the last one returned, else null. Its pixels go into
   * [recycle] when that has the frame's size and pixel type, otherwise into a new image.
   */
  fun read(recycle: BufferedImage? = null): Frame? {
    repeat(ATTEMPTS) {
      val m = mapped() ?: return null
      val sequence = LONGS.getAcquire(m, SEQUENCE) as Long
      if (sequence and 1L == 1L) return@repeat // being written: try again
      val captured = m.getLong(CAPTURED)
      if (captured == 0L || (sequence == lastSequence && captured == lastCaptured)) return null
      val width = m.getInt(WIDTH)
      val height = m.getInt(HEIGHT)
      if (width <= 0 || height <= 0) return null
      if (HEADER + width.toLong() * height * 4 > m.capacity()) {
        // The simulator grew the file for a bigger frame: map it again.
        remap()
        return@repeat
      }
      val type =
        if (m.getInt(ORDER) == RGBA) BufferedImage.TYPE_INT_BGR else BufferedImage.TYPE_INT_RGB
      val image =
        recycle?.takeIf { it.width == width && it.height == height && it.type == type }
          ?: BufferedImage(width, height, type)
      val pixels = (image.raster.dataBuffer as DataBufferInt).data
      // A duplicate starts big-endian whatever the original's order: set it again.
      m.duplicate()
        .order(ByteOrder.LITTLE_ENDIAN)
        .position(HEADER)
        .asIntBuffer()
        .get(pixels, 0, width * height)
      val writeMicros = m.getInt(WRITE_MICROS)
      val written = m.getLong(FRAMES)
      VarHandle.acquireFence()
      if (LONGS.getAcquire(m, SEQUENCE) as Long == sequence) {
        lastSequence = sequence
        lastCaptured = captured
        return Frame(image, sequence, captured, writeMicros, written)
      }
    }
    return null
  }

  private fun mapped(): MappedByteBuffer? {
    map?.let {
      return it
    }
    if (!file.isFile || file.length() < HEADER) return null
    // Not through a link: the file is in a directory a sandboxed app can write.
    val opened =
      FileChannel.open(
        file.toPath(),
        StandardOpenOption.READ,
        java.nio.file.LinkOption.NOFOLLOW_LINKS,
      )
    channel = opened
    val size = opened.size()
    return opened.map(FileChannel.MapMode.READ_ONLY, 0, size).also {
      it.order(ByteOrder.LITTLE_ENDIAN)
      if (it.getInt(0) != MAGIC) {
        close()
        return null
      }
      map = it
    }
  }

  private fun remap() {
    close()
  }

  override fun close() {
    map = null
    runCatching { channel?.close() }
    channel = null
  }

  companion object {
    // FrameStream's layout.
    const val MAGIC = 0x42465341
    const val HEADER = 64
    const val SEQUENCE = 8
    const val WIDTH = 16
    const val HEIGHT = 20
    const val CAPTURED = 24
    const val CAPACITY = 32
    const val WRITE_MICROS = 36
    const val FRAMES = 40
    const val ORDER = 48
    const val BGRA = 1
    const val RGBA = 2

    private const val ATTEMPTS = 4

    private val LONGS: VarHandle =
      MethodHandles.byteBufferViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)
  }
}

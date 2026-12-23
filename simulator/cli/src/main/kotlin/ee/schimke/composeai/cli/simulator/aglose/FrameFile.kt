package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.FrameReader
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import javax.imageio.ImageIO
import kotlin.concurrent.thread

/**
 * Writes frames into a file as `:simulator-core`'s `FrameStream` does, for [FrameReader], so the
 * desktop window shows an app of another backend. One thread writes.
 */
internal class FrameFile(file: File) : AutoCloseable {
  private val raf = RandomAccessFile(file, "rw")
  private var map: MappedByteBuffer = map(1)
  private var capacity = 1
  private var sequence = 0L
  private var written = 0L

  init {
    map.putInt(0, FrameReader.MAGIC)
    map.putInt(4, 1)
    map.putInt(FrameReader.ORDER, FrameReader.BGRA)
  }

  /** [image] as the newest frame; [capturedNanos] is when it was captured, as `nanoTime`. */
  fun write(image: BufferedImage, capturedNanos: Long) {
    val start = System.nanoTime()
    val rgb = if (image.type == BufferedImage.TYPE_INT_RGB) image else converted(image)
    val pixels = (rgb.raster.dataBuffer as DataBufferInt).data
    if (pixels.size > capacity) {
      map = map(pixels.size)
      capacity = pixels.size
    }
    LONGS.setVolatile(map, FrameReader.SEQUENCE, ++sequence)
    VarHandle.fullFence()
    map
      .duplicate()
      .order(ByteOrder.LITTLE_ENDIAN)
      .position(FrameReader.HEADER)
      .asIntBuffer()
      .put(pixels)
    map.putInt(FrameReader.WIDTH, rgb.width)
    map.putInt(FrameReader.HEIGHT, rgb.height)
    map.putLong(FrameReader.CAPTURED, capturedNanos)
    map.putInt(FrameReader.CAPACITY, capacity)
    map.putInt(FrameReader.WRITE_MICROS, ((System.nanoTime() - start) / 1_000).toInt())
    map.putLong(FrameReader.FRAMES, ++written)
    LONGS.setRelease(map, FrameReader.SEQUENCE, ++sequence)
  }

  private var scratch: BufferedImage? = null

  /** [image] (a decoded JPEG is `3BYTE_BGR`) in the file's pixel order. */
  private fun converted(image: BufferedImage): BufferedImage {
    val target =
      scratch?.takeIf { it.width == image.width && it.height == image.height }
        ?: BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also {
          scratch = it
        }
    target.createGraphics().apply {
      drawImage(image, 0, 0, null)
      dispose()
    }
    return target
  }

  private fun map(pixels: Int): MappedByteBuffer =
    raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, FrameReader.HEADER + pixels * 4L).also {
      it.order(ByteOrder.LITTLE_ENDIAN)
    }

  override fun close() = raf.close()

  companion object {
    private val LONGS: VarHandle =
      MethodHandles.byteBufferViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)
  }
}

/**
 * Decodes [app]'s live frames into [file] until the stream ends or this is closed. The frames are
 * JPEGs, so each costs a decode here that a frame of the simulator's own does not.
 */
internal class FramePump(app: AgloseApp, file: File, log: (String) -> Unit) : AutoCloseable {
  private val frames = app.frames()
  @Volatile private var closed = false
  private val pump =
    thread(isDaemon = true, name = "aglose-frames") {
      FrameFile(file).use { target ->
        try {
          while (!closed) {
            val frame = frames.next(POLL_MS) ?: continue
            val ageNanos = (epochMicros() - frame.presentedMicros) * 1_000
            val captured = System.nanoTime() - ageNanos
            target.write(ImageIO.read(ByteArrayInputStream(frame.jpeg)), captured)
          }
        } catch (e: IOException) {
          if (!closed) log("aglose-bridge: the live frames ended: ${e.message}")
        }
      }
    }

  override fun close() {
    closed = true
    frames.close()
    pump.join(JOIN_MS)
  }

  private companion object {
    const val POLL_MS = 1_000L
    const val JOIN_MS = 2_000L

    fun epochMicros(): Long =
      java.time.Instant.now().let { it.epochSecond * 1_000_000 + it.nano / 1_000 }
  }
}

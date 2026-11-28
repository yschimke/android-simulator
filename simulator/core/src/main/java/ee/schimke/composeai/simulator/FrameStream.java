package ee.schimke.composeai.simulator;

import android.graphics.Bitmap;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import javax.annotation.Priority;
import org.robolectric.simulator.pluginapi.ScreenRecorder;

/**
 * The default display's frames, for a desktop shell in another process ({@code android-simulator
 * --desktop}): each frame Robolectric's simulator captures is written into a memory-mapped file the
 * shell maps too, so a frame crosses processes as one copy of its pixels, with no PNG encoding and
 * nothing on the control channel.
 *
 * <p>Robolectric captures a frame after each draw (its {@code ScreenUpdateHandler}, the same frames
 * its own window shows) and hands it to the {@link ScreenRecorder} plugin when {@code
 * robolectric.recordVideo} is set; {@code robolectric.videoPath} names the file. This is that
 * plugin, ranked above Robolectric's no-op one.
 *
 * <p>The file is a {@value #HEADER}-byte header and then the pixels, row by row, four bytes each in
 * {@link Bitmap#copyPixelsToBuffer}'s order, which is the native Skia's: B, G, R, A in
 * Robolectric's desktop graphics (little-endian {@code 0xAARRGGBB}, Java2D's {@code
 * TYPE_INT_RGB}), R, G, B, A on a device's. The header says which. All little-endian:
 *
 * <pre>
 *   0  int   magic {@value #MAGIC} ("ASFB")
 *   4  int   version 1
 *   8  long  sequence: odd while a frame is being written, even once it is whole
 *  16  int   width
 *  20  int   height
 *  24  long  System.nanoTime() when the frame was captured (the same clock as the shell's, on one
 *            host)
 *  32  int   capacity of the pixel area, in pixels; the file grows when a frame needs more
 *  36  int   how long writing the last frame took, in microseconds
 *  40  long  frames written
 *  48  int   byte order: {@value #BGRA} for B, G, R, A; {@value #RGBA} for R, G, B, A
 * </pre>
 *
 * A reader takes a frame when the sequence is even, copies the pixels, and keeps the copy only if
 * the sequence is still the same (a sequence lock): there is one writer, and it never waits for a
 * reader.
 */
@Priority(100)
public final class FrameStream implements ScreenRecorder {

  static final int MAGIC = 0x42465341; // "ASFB" little-endian
  static final int HEADER = 64;
  static final int SEQUENCE = 8;
  static final int WIDTH = 16;
  static final int HEIGHT = 20;
  static final int CAPTURED = 24;
  static final int CAPACITY = 32;
  static final int WRITE_MICROS = 36;
  static final int FRAMES = 40;
  static final int ORDER = 48;
  static final int BGRA = 1;
  static final int RGBA = 2;

  private static final VarHandle LONGS =
      MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

  private RandomAccessFile file;
  private MappedByteBuffer map;
  private int capacity;
  private long sequence;
  private long frames;

  public FrameStream() {}

  @Override
  public void start(Path path, int width, int height, FrameRate frameRate) {
    try {
      file = new RandomAccessFile(path.toFile(), "rw");
      map(Math.max(1, width) * Math.max(1, height));
      map.putInt(0, MAGIC);
      map.putInt(4, 1);
      map.putInt(ORDER, byteOrder());
    } catch (IOException e) {
      System.err.println("compose-preview: cannot stream frames to " + path + ": " + e);
      file = null;
    }
  }

  @Override
  public void recordFrame(Bitmap bitmap) {
    if (file == null || bitmap == null) return;
    long start = System.nanoTime();
    int width = bitmap.getWidth();
    int height = bitmap.getHeight();
    try {
      if (width * height > capacity) map(width * height);
    } catch (IOException e) {
      System.err.println("compose-preview: cannot grow the frame file: " + e);
      return;
    }
    Bitmap pixels =
        bitmap.getConfig() == Bitmap.Config.ARGB_8888
            ? bitmap
            : bitmap.copy(Bitmap.Config.ARGB_8888, false);
    LONGS.setRelease(map, SEQUENCE, ++sequence);
    ByteBuffer target = map.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    target.position(HEADER).limit(HEADER + width * height * 4);
    pixels.copyPixelsToBuffer(target.slice());
    map.putInt(WIDTH, width);
    map.putInt(HEIGHT, height);
    map.putLong(CAPTURED, start);
    map.putLong(FRAMES, ++frames);
    map.putInt(WRITE_MICROS, (int) ((System.nanoTime() - start) / 1000));
    LONGS.setRelease(map, SEQUENCE, ++sequence);
    if (pixels != bitmap) pixels.recycle();
  }

  @Override
  public void stop() {
    try {
      if (file != null) file.close();
    } catch (IOException ignored) {
      // Ending anyway.
    }
    file = null;
  }

  /** Which order the graphics runtime copies a pixel's bytes in: one red pixel tells. */
  private static int byteOrder() {
    Bitmap probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
    probe.eraseColor(0xFFFF0000);
    ByteBuffer bytes = ByteBuffer.allocate(4);
    probe.copyPixelsToBuffer(bytes);
    probe.recycle();
    return (bytes.get(0) & 0xFF) == 0xFF ? RGBA : BGRA;
  }

  /** Maps the file with room for at least [pixels], keeping the header. */
  private void map(int pixels) throws IOException {
    // Some room to spare, so a resize a little larger does not remap at once.
    int room = Math.max(pixels, capacity) + pixels / 4;
    long size = HEADER + (long) room * 4;
    if (file.length() < size) file.setLength(size);
    map = file.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, size);
    map.order(ByteOrder.LITTLE_ENDIAN);
    capacity = room;
    // The sequence goes odd around the change, so a reader never trusts a stale capacity.
    LONGS.setRelease(map, SEQUENCE, sequence | 1);
    map.putInt(CAPACITY, capacity);
    LONGS.setRelease(map, SEQUENCE, sequence);
  }
}

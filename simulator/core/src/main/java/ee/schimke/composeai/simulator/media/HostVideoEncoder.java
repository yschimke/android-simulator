package ee.schimke.composeai.simulator.media;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * An H.264 {@code MediaCodec} encoder that takes its frames from a surface ({@code
 * createInputSurface}), on the host's {@code ffmpeg} with {@code libx264}: what a screen mirroring
 * server streams.
 *
 * <p>A display shown on the surface ({@link ee.schimke.composeai.simulator.DisplayMirrors}) offers
 * each frame to {@link #frame}. Only the newest waits to be encoded, so a slow encoder skips frames
 * rather than falling behind. {@code ffmpeg} answers in FLV, whose tags keep each frame whole and
 * apart, which a bare H.264 stream shows only once the next one starts.
 */
public final class HostVideoEncoder extends HostCodec implements Closeable {

  /** Frames a second at most, whatever the app asks for: each is a drawing of the whole screen. */
  private static final int MAX_FPS = 30;

  /** Encoded frames waiting for the client, above which no more are encoded. */
  private static final int MAX_BACKLOG = 4;

  /** How often an unchanged frame is sent again, as a device's encoder does before it stops. */
  private static final int MAX_REPEATS = 10;

  private static final Map<Surface, HostVideoEncoder> SURFACES =
      Collections.synchronizedMap(new WeakHashMap<>());

  /** The encoder that [surface] is the input of, or null for any other surface. */
  public static HostVideoEncoder of(Surface surface) {
    return surface == null ? null : SURFACES.get(surface);
  }

  private int width;
  private int height;
  private int bitrate;
  private int fps;
  private int keyFrameEvery;
  private long repeatAfterNanos;

  private final Object frameLock = new Object();
  private int[] newest;
  private int newestWidth;
  private int newestHeight;
  private boolean pending;
  private boolean ended;
  private int repeats;

  /** When each frame {@code ffmpeg} has not answered yet was taken. */
  private BlockingQueue<Long> times = new LinkedBlockingQueue<>();

  private volatile long lastTimeUs;
  private volatile boolean formatKnown;

  HostVideoEncoder(HostCodecs.Kind kind, String ffmpeg) {
    super(kind, ffmpeg);
  }

  @Override
  public void close() {
    stop();
  }

  /** The frames a second this encoder wants at most. */
  public int fps() {
    return fps;
  }

  public void input(Surface surface) {
    SURFACES.put(surface, this);
  }

  @Override
  public synchronized void configure(MediaFormat format) {
    inputFormat = format;
    formatReported = false;
    width = format.getInteger(MediaFormat.KEY_WIDTH);
    height = format.getInteger(MediaFormat.KEY_HEIGHT);
    if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) {
      throw new IllegalArgumentException("H.264 needs an even size, not " + width + "x" + height);
    }
    bitrate = integer(format, MediaFormat.KEY_BIT_RATE, 8_000_000);
    float rate = number(format, MediaFormat.KEY_FRAME_RATE, MAX_FPS);
    float limit = number(format, "max-fps-to-encoder", MAX_FPS);
    fps = Math.max(1, Math.round(Math.min(MAX_FPS, Math.min(rate, limit > 0 ? limit : MAX_FPS))));
    float interval = number(format, MediaFormat.KEY_I_FRAME_INTERVAL, 10);
    // Every frame for 0, the first only for a negative one.
    keyFrameEvery = interval < 0 ? 1_000_000 : Math.max(1, Math.round(interval * fps));
    repeatAfterNanos =
        format.containsKey(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER)
            ? format.getLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER) * 1000
            : 0;
    outputFormat = MediaFormat.createVideoFormat(kind.mime, width, height);
    outputFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
    outputFormat.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
    allocate(0, 64 * 1024);
  }

  private static int integer(MediaFormat format, String key, int otherwise) {
    return format.containsKey(key) ? format.getInteger(key) : otherwise;
  }

  private static float number(MediaFormat format, String key, float otherwise) {
    if (!format.containsKey(key)) return otherwise;
    try {
      return format.getInteger(key);
    } catch (ClassCastException e) {
      return format.getFloat(key);
    }
  }

  @Override
  boolean takesInputBuffers() {
    return false;
  }

  @Override
  List<String> arguments() {
    // Not with -fflags nobuffer: ffmpeg then drops the frame it looks at first.
    return List.of(
        "-probesize", "32", "-analyzeduration", "0",
        "-f", "rawvideo", "-pix_fmt", "bgra", "-s", width + "x" + height, "-r", "" + fps,
        "-i", "pipe:0",
        "-c:v", "libx264", "-preset", "veryfast", "-tune", "zerolatency",
        "-b:v", "" + bitrate, "-maxrate", "" + bitrate, "-bufsize", "" + bitrate,
        "-g", "" + keyFrameEvery, "-pix_fmt", "yuv420p",
        "-f", "flv", "-flvflags", "no_duration_filesize", "-flush_packets", "1", "pipe:1");
  }

  @Override
  void started(OutputStream stdin, int gen) {
    BlockingQueue<Long> taken = new LinkedBlockingQueue<>();
    times = taken;
    synchronized (frameLock) {
      ended = false;
      // A codec started again has the screen as it was, until it is given another.
      pending = newest != null;
      repeats = 0;
    }
    formatKnown = false;
    Thread writer = new Thread(() -> write(stdin, gen, taken), "host-codec frames");
    writer.setDaemon(true);
    writer.start();
  }

  /** The screen now, as ARGB pixels this keeps: scaled to the encoder's size, letterboxed. */
  public void frame(int[] pixels, int frameWidth, int frameHeight) {
    synchronized (frameLock) {
      if (newest != null
          && newestWidth == frameWidth
          && newestHeight == frameHeight
          && Arrays.equals(newest, pixels)) {
        return;
      }
      newest = pixels;
      newestWidth = frameWidth;
      newestHeight = frameHeight;
      pending = true;
      repeats = 0;
      frameLock.notifyAll();
    }
  }

  /** {@code signalEndOfInputStream}: what was taken is encoded, then the stream ends. */
  public void endOfInput() {
    synchronized (frameLock) {
      ended = true;
      frameLock.notifyAll();
    }
  }

  private void write(OutputStream stdin, int gen, BlockingQueue<Long> taken) {
    ByteBuffer bytes = ByteBuffer.allocate(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
    try (stdin) {
      while (gen == generation) {
        // A client that falls behind misses screens, and sees the newest once it catches up.
        if (backlog() >= MAX_BACKLOG) {
          Thread.sleep(5);
          continue;
        }
        int[] pixels = null;
        int w = 0;
        int h = 0;
        synchronized (frameLock) {
          if (!pending && !ended) {
            boolean repeat = repeatAfterNanos > 0 && newest != null && repeats < MAX_REPEATS;
            // Looks up now and then for a codec that was stopped.
            frameLock.wait(repeat ? Math.max(1, repeatAfterNanos / 1_000_000) : 500);
            if (!pending && !ended) {
              if (!repeat) continue;
              repeats++;
              pending = true;
            }
          }
          if (pending) {
            pixels = newest;
            w = newestWidth;
            h = newestHeight;
            pending = false;
          } else if (ended) {
            return;
          }
        }
        bytes.clear();
        bytes.asIntBuffer().put(w == width && h == height ? pixels : fitted(pixels, w, h));
        taken.add(System.nanoTime() / 1000);
        stdin.write(bytes.array());
        stdin.flush();
      }
    } catch (IOException e) {
      // ffmpeg ended first: stopped, or the reader reports the end of its output.
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private int[] fitted(int[] pixels, int w, int h) {
    BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
    image.setRGB(0, 0, w, h, pixels, 0, w);
    BufferedImage canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    double fit = Math.min(width / (double) w, height / (double) h);
    int fitWidth = (int) Math.round(w * fit);
    int fitHeight = (int) Math.round(h * fit);
    Graphics2D g = canvas.createGraphics();
    try {
      g.setRenderingHint(
          RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
      g.drawImage(
          image, (width - fitWidth) / 2, (height - fitHeight) / 2, fitWidth, fitHeight, null);
    } finally {
      g.dispose();
    }
    return ((DataBufferInt) canvas.getRaster().getDataBuffer()).getData();
  }

  @Override
  long lastTimeUs() {
    return lastTimeUs;
  }

  @Override
  boolean formatKnown(long timeoutUs) {
    long deadline = System.nanoTime() + timeoutUs * 1000;
    synchronized (frameLock) {
      while (!formatKnown) {
        long left = timeoutUs < 0 ? 100 : (deadline - System.nanoTime()) / 1_000_000;
        if (left <= 0) return false;
        try {
          frameLock.wait(left);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
      return true;
    }
  }

  private void formatKnown() {
    synchronized (frameLock) {
      formatKnown = true;
      frameLock.notifyAll();
    }
  }

  @Override
  void read(InputStream in, int gen) throws IOException {
    BlockingQueue<Long> taken = times;
    try {
      // The file's header, then the size of the tag before each tag, 0 for the first.
      if (!readFully(in, new byte[9 + 4], 0, 9 + 4)) return;
      byte[] header = new byte[11];
      while (readFully(in, header, 0, header.length)) {
        int size = (header[1] & 0xff) << 16 | (header[2] & 0xff) << 8 | (header[3] & 0xff);
        byte[] tag = new byte[size + 4];
        if (!readFully(in, tag, 0, tag.length)) return;
        if (header[0] == 9 && size > 5 && gen == generation) video(tag, size, gen, taken);
      }
    } finally {
      // Ended with no frame: whoever waits for the format goes on to the end of the stream.
      if (gen == generation) formatKnown();
    }
  }

  /** One FLV video tag: the stream's parameters, or a frame. */
  private void video(byte[] tag, int size, int gen, BlockingQueue<Long> taken) {
    boolean config = tag[1] == 0;
    if (config) {
      byte[][] sets = parameterSets(tag, 5);
      MediaFormat format = MediaFormat.createVideoFormat(kind.mime, width, height);
      format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
      format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
      format.setByteBuffer("csd-0", ByteBuffer.wrap(sets[0]));
      format.setByteBuffer("csd-1", ByteBuffer.wrap(sets[1]));
      outputFormat = format;
      formatKnown();
      AsyncSink sink = asyncSink;
      if (sink != null) sink.onOutputFormatChanged(format);
      byte[] both = Arrays.copyOf(sets[0], sets[0].length + sets[1].length);
      System.arraycopy(sets[1], 0, both, sets[0].length, sets[1].length);
      emit(gen, new Packet(both, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG));
    } else if (tag[1] == 1) {
      Long time = taken.poll();
      if (time != null) lastTimeUs = time;
      boolean key = (tag[0] & 0xf0) == 0x10;
      emit(
          gen,
          new Packet(
              startCodes(tag, 5, size), lastTimeUs, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0));
    }
  }

  /**
   * The sequence and picture parameter sets of an {@code AVCDecoderConfigurationRecord}, each after
   * the start code {@code MediaCodec} gives it.
   */
  static byte[][] parameterSets(byte[] record, int at) {
    int i = at + 5;
    byte[][] sets = new byte[2][];
    for (int kind = 0; kind < 2; kind++) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      int count = record[i++] & (kind == 0 ? 0x1f : 0xff);
      for (int n = 0; n < count; n++) {
        int length = (record[i] & 0xff) << 8 | (record[i + 1] & 0xff);
        out.writeBytes(START_CODE);
        out.write(record, i + 2, length);
        i += 2 + length;
      }
      sets[kind] = out.toByteArray();
    }
    return sets;
  }

  private static final byte[] START_CODE = {0, 0, 0, 1};

  /** [bytes] from [at] to [end], with a start code for the length before each unit. */
  static byte[] startCodes(byte[] bytes, int at, int end) {
    byte[] out = Arrays.copyOfRange(bytes, at, end);
    int i = 0;
    while (i + 4 <= out.length) {
      int length = ByteBuffer.wrap(out, i, 4).getInt();
      System.arraycopy(START_CODE, 0, out, i, 4);
      i += 4 + length;
    }
    return out;
  }
}

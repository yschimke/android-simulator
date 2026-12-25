package ee.schimke.composeai.simulator.video;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;

/**
 * One {@code ffmpeg} that encodes pictures of one size, each answered before the next is given. It
 * answers in FLV, whose tags keep each access unit whole: a bare H.264 stream shows where one ends
 * only once the next begins.
 */
final class H264Encoder {

  private static final byte[] START_CODE = {0, 0, 0, 1};
  private static final int VIDEO_TAG = 9;

  private final int width;
  private final int height;
  private final int codedWidth;
  private final int codedHeight;
  private final Process process;
  private final OutputStream in;
  private final DataInputStream out;
  private final ByteBuffer picture;
  private byte[] parameterSets = {};
  private boolean started;

  H264Encoder(ScreenVideo.Ffmpeg ffmpeg, int width, int height) throws IOException {
    this.width = width;
    this.height = height;
    // 4:2:0 chroma needs even sizes.
    codedWidth = width + (width & 1);
    codedHeight = height + (height & 1);
    picture = ByteBuffer.allocate(codedWidth * codedHeight * 4).order(ByteOrder.LITTLE_ENDIAN);
    process = ffmpeg.start(arguments(codedWidth, codedHeight));
    in = process.getOutputStream();
    out = new DataInputStream(new BufferedInputStream(process.getInputStream(), 64 * 1024));
  }

  /**
   * Each picture out as it goes in ({@code zerolatency}), at a steady quality within a bit rate, and
   * no key picture after the first but at a new screen. The search for where a block moved to is far
   * wider than the preset's: a scrolled list moves tens of pixels between two pictures, and finding
   * it makes that picture a tenth of the size, for no more time.
   */
  static List<String> arguments(int width, int height) {
    return List.of(
        "-hide_banner", "-loglevel", "error",
        "-probesize", "32", "-analyzeduration", "0",
        "-f", "rawvideo", "-pix_fmt", "bgra", "-s", width + "x" + height, "-r", "30",
        "-i", "pipe:0",
        "-vf", "scale=out_color_matrix=bt709:out_range=tv,format=yuv420p",
        "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709",
        "-color_range", "tv",
        "-c:v", "libx264", "-preset", "superfast", "-tune", "zerolatency",
        "-x264-params", "me=umh:merange=96",
        "-crf", "23", "-maxrate", "8M", "-bufsize", "4M",
        "-g", "1000000", "-threads", "2",
        "-f", "flv", "-flvflags", "no_duration_filesize", "-flush_packets", "1", "pipe:1");
  }

  boolean takes(int width, int height) {
    return this.width == width && this.height == height && process.isAlive();
  }

  ScreenVideo.Unit encode(int[] pixels) throws IOException {
    fill(pixels);
    in.write(picture.array());
    in.flush();
    if (!started) {
      // The file's header, and the size of the tag before the first, which is 0.
      out.readFully(new byte[9 + 4]);
      started = true;
    }
    while (true) {
      byte[] header = new byte[11];
      out.readFully(header);
      int size = (header[1] & 0xff) << 16 | (header[2] & 0xff) << 8 | (header[3] & 0xff);
      byte[] tag = new byte[size];
      out.readFully(tag);
      out.readInt();
      if (header[0] != VIDEO_TAG || size < 5) continue;
      if (tag[1] == 0) {
        parameterSets = parameterSets(tag, 5);
      } else if (tag[1] == 1) {
        boolean key = (tag[0] & 0xf0) == 0x10;
        return new ScreenVideo.Unit(annexB(key ? parameterSets : new byte[0], tag, 5), key);
      }
    }
  }

  private void fill(int[] pixels) {
    picture.clear();
    int[] row = new int[codedWidth];
    for (int y = 0; y < codedHeight; y++) {
      int from = Math.min(y, height - 1) * width;
      for (int x = 0; x < width; x++) row[x] = overBlack(pixels[from + x]);
      if (codedWidth > width) row[width] = row[width - 1];
      picture.asIntBuffer().put(row);
      picture.position(picture.position() + codedWidth * 4);
    }
  }

  /** A round screen's corners, and their edge. */
  private static int overBlack(int argb) {
    int a = argb >>> 24;
    if (a == 0xff) return argb;
    int r = ((argb >>> 16) & 0xff) * a / 255;
    int g = ((argb >>> 8) & 0xff) * a / 255;
    int b = (argb & 0xff) * a / 255;
    return 0xff000000 | r << 16 | g << 8 | b;
  }

  void kill() {
    process.destroyForcibly();
  }

  /** The sequence and picture parameter sets of an {@code AVCDecoderConfigurationRecord}. */
  static byte[] parameterSets(byte[] record, int at) {
    ByteArrayOutputStream sets = new ByteArrayOutputStream();
    int i = at + 5;
    for (int kind = 0; kind < 2; kind++) {
      int count = record[i++] & (kind == 0 ? 0x1f : 0xff);
      for (int n = 0; n < count; n++) {
        int length = (record[i] & 0xff) << 8 | (record[i + 1] & 0xff);
        sets.writeBytes(START_CODE);
        sets.write(record, i + 2, length);
        i += 2 + length;
      }
    }
    return sets.toByteArray();
  }

  /** {@code before}, then {@code tag} from {@code at} with a start code for each unit's length. */
  static byte[] annexB(byte[] before, byte[] tag, int at) {
    byte[] unit = Arrays.copyOf(before, before.length + tag.length - at);
    System.arraycopy(tag, at, unit, before.length, tag.length - at);
    int i = before.length;
    while (i + 4 <= unit.length) {
      int length = ByteBuffer.wrap(unit, i, 4).getInt();
      System.arraycopy(START_CODE, 0, unit, i, 4);
      i += 4 + length;
    }
    return unit;
  }
}

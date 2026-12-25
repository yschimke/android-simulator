package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.video.ScreenImage;
import ee.schimke.composeai.simulator.video.ScreenVideo;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import javax.imageio.ImageIO;
import org.json.JSONObject;

/**
 * Pure-Java hashing and JPEG/PNG encoding for inline {@code screenshot} replies. Runs off the
 * Android main thread so compression and Base64 never stall Choreographer animations or incoming
 * scroll/touch events.
 */
final class ScreenshotEncoder {

  private ScreenshotEncoder() {}

  /** Raw ARGB frame captured on the main thread, ready to hash and compress on a worker thread. */
  record CapturedFrame(
      int[] pixels,
      int width,
      int height,
      Integer rotation,
      String format,
      int quality,
      String ifNoneMatch) {}

  static JSONObject encode(CapturedFrame frame) throws IOException {
    return encode(frame, null, false);
  }

  /**
   * The frame's reply. One of format {@code h264} is {@code video}'s next access unit, with {@code
   * key} true when a decoder can start from it, as it must when {@code keyFrame}; without a {@code
   * video} that can encode it, it is a JPEG, and its {@code codec} says so.
   */
  static JSONObject encode(CapturedFrame frame, ScreenVideo video, boolean keyFrame)
      throws IOException {
    String digest = ScreenImage.digest(frame.width(), frame.height(), frame.pixels());
    Protocol.Json json =
        new Protocol.Json()
            .put("width", frame.width())
            .put("height", frame.height())
            .put("digest", digest);
    if (frame.rotation() != null) json.put("rotation", frame.rotation());
    if (frame.ifNoneMatch() != null && frame.ifNoneMatch().equals(digest)) {
      return json.put("unchanged", true).object();
    }
    String format = frame.format();
    if ("h264".equals(format)) {
      ScreenVideo.Unit unit =
          video == null
              ? null
              : video.encode(frame.pixels(), frame.width(), frame.height(), keyFrame);
      if (unit != null) {
        return json.put("codec", format)
            .put("key", unit.key())
            .put("data", Base64.getEncoder().encodeToString(unit.data()))
            .object();
      }
      format = "jpeg";
    }
    byte[] encoded =
        encodePixels(frame.pixels(), frame.width(), frame.height(), format, frame.quality());
    String b64 = Base64.getEncoder().encodeToString(encoded);
    json.put("codec", format).put("data", b64);
    if ("jpeg".equals(format)) {
      json.put("jpeg", b64);
    } else {
      json.put("png", b64);
    }
    return json.object();
  }

  static byte[] encodePixels(int[] pixels, int width, int height, String format, int quality)
      throws IOException {
    if ("jpeg".equals(format)) {
      return ScreenImage.jpeg(pixels, width, height, quality);
    }
    return encodeFastPng(pixels, width, height);
  }

  /**
   * Standard RGBA PNG using {@link Deflater#BEST_SPEED}: ~3x faster than {@link ImageIO}'s default
   * level-6 PNG writer with ~5% size overhead, preserving full alpha.
   */
  private static byte[] encodeFastPng(int[] pixels, int width, int height) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(4096, width * height / 8));
    out.write(new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});
    ByteArrayOutputStream ihdr = new ByteArrayOutputStream(13);
    DataOutputStream hd = new DataOutputStream(ihdr);
    hd.writeInt(width);
    hd.writeInt(height);
    hd.writeByte(8); // bit depth
    hd.writeByte(6); // RGBA
    hd.writeByte(0); // deflate
    hd.writeByte(0); // adaptive filtering
    hd.writeByte(0); // non-interlaced
    writePngChunk(out, "IHDR", ihdr.toByteArray());

    ByteArrayOutputStream idat = new ByteArrayOutputStream(Math.max(4096, width * height / 8));
    Deflater deflater = new Deflater(Deflater.BEST_SPEED);
    byte[] row = new byte[1 + width * 4];
    try (DeflaterOutputStream dos = new DeflaterOutputStream(idat, deflater, 16 * 1024)) {
      for (int y = 0; y < height; y++) {
        row[0] = 0; // None filter
        int base = y * width;
        for (int x = 0, o = 1; x < width; x++, o += 4) {
          int p = pixels[base + x];
          row[o] = (byte) (p >>> 16);
          row[o + 1] = (byte) (p >>> 8);
          row[o + 2] = (byte) p;
          row[o + 3] = (byte) (p >>> 24);
        }
        dos.write(row);
      }
    } finally {
      deflater.end();
    }
    writePngChunk(out, "IDAT", idat.toByteArray());
    writePngChunk(out, "IEND", new byte[0]);
    return out.toByteArray();
  }

  private static void writePngChunk(ByteArrayOutputStream out, String type, byte[] data)
      throws IOException {
    DataOutputStream d = new DataOutputStream(out);
    d.writeInt(data.length);
    byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
    d.write(typeBytes);
    d.write(data);
    CRC32 crc = new CRC32();
    crc.update(typeBytes);
    crc.update(data);
    d.writeInt((int) crc.getValue());
  }
}

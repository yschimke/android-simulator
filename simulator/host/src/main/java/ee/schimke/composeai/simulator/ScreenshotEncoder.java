package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.video.ScreenVideo;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Iterator;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.plugins.jpeg.JPEGImageWriteParam;
import javax.imageio.stream.MemoryCacheImageOutputStream;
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
    String digest = pixelDigest(frame.width(), frame.height(), frame.pixels());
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

  /** Fast 128-bit digest of raw ARGB pixels (two independent 64-bit mixing accumulators). */
  static String pixelDigest(int width, int height, int[] pixels) {
    long h1 = 0xcbf29ce484222325L ^ ((long) width << 32) ^ (height & 0xffffffffL);
    long h2 = 0x9e3779b97f4a7c15L ^ ((long) height << 32) ^ (width & 0xffffffffL);
    for (int p : pixels) {
      h1 = (h1 ^ p) * 0x100000001b3L;
      h2 = Long.rotateLeft(h2 ^ (p * 0x9e3779b97f4a7c15L), 27) * 0x94d049bb133111ebL;
    }
    h1 ^= h1 >>> 33;
    h1 *= 0xff51afd7ed558ccdL;
    h1 ^= h1 >>> 33;
    h2 ^= h2 >>> 33;
    h2 *= 0xc4ceb9fe1a85ec53L;
    h2 ^= h2 >>> 33;
    return String.format(Locale.ROOT, "%016x%016x", h1, h2);
  }

  static byte[] encodePixels(int[] pixels, int width, int height, String format, int quality)
      throws IOException {
    if ("jpeg".equals(format)) {
      return encodeJpeg(pixels, width, height, quality);
    }
    return encodeFastPng(pixels, width, height);
  }

  /**
   * JPEG via {@link BufferedImage#TYPE_3BYTE_BGR}, avoiding OpenJDK's slower {@code TYPE_INT_RGB}
   * conversion path. Transparent pixels (e.g. round watch corners) composite over black.
   */
  private static byte[] encodeJpeg(int[] pixels, int width, int height, int quality)
      throws IOException {
    BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
    byte[] dst = ((DataBufferByte) img.getRaster().getDataBuffer()).getData();
    for (int i = 0, j = 0; i < pixels.length; i++, j += 3) {
      int argb = pixels[i];
      int a = argb >>> 24;
      if (a == 0xFF) {
        dst[j] = (byte) argb;
        dst[j + 1] = (byte) (argb >>> 8);
        dst[j + 2] = (byte) (argb >>> 16);
      } else if (a == 0) {
        dst[j] = 0;
        dst[j + 1] = 0;
        dst[j + 2] = 0;
      } else {
        dst[j] = (byte) (((argb & 0xFF) * a) / 255);
        dst[j + 1] = (byte) ((((argb >>> 8) & 0xFF) * a) / 255);
        dst[j + 2] = (byte) ((((argb >>> 16) & 0xFF) * a) / 255);
      }
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(4096, width * height / 8));
    Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
    if (!writers.hasNext()) throw new IOException("no JPEG ImageWriter available");
    ImageWriter writer = writers.next();
    try (MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(out)) {
      writer.setOutput(ios);
      JPEGImageWriteParam param = new JPEGImageWriteParam(null);
      param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
      param.setCompressionQuality(quality / 100f);
      writer.write(null, new IIOImage(img, null, null), param);
    } finally {
      writer.dispose();
    }
    return out.toByteArray();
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

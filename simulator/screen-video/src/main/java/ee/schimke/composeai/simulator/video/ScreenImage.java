package ee.schimke.composeai.simulator.video;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Locale;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.plugins.jpeg.JPEGImageWriteParam;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** One picture of a screen, 0xAARRGGBB, for a live viewer that takes no video. */
public final class ScreenImage {

  private ScreenImage() {}

  /** Fast 128-bit digest of raw ARGB pixels (two independent 64-bit mixing accumulators). */
  public static String digest(int width, int height, int[] pixels) {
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

  /**
   * JPEG via {@link BufferedImage#TYPE_3BYTE_BGR}, avoiding OpenJDK's slower {@code TYPE_INT_RGB}
   * conversion path. Transparent pixels (e.g. round watch corners) composite over black.
   */
  public static byte[] jpeg(int[] pixels, int width, int height, int quality)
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
}

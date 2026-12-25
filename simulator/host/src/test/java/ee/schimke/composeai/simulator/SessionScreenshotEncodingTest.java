package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.video.ScreenImage;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.Base64;
import javax.imageio.ImageIO;
import org.json.JSONObject;
import org.junit.Test;

public class SessionScreenshotEncodingTest {

  private static int[] syntheticFrame(int width, int height) {
    int[] pixels = new int[width * height];
    for (int y = 0; y < height; y++) {
      for (int x = 0; x < width; x++) {
        int r = (x * 255) / Math.max(1, width - 1);
        int g = (y * 255) / Math.max(1, height - 1);
        int b = ((x + y) / 4) & 0xFF;
        pixels[y * width + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
      }
    }
    return pixels;
  }

  @Test
  public void pixelDigestDetectsSinglePixelChange() {
    int[] a = syntheticFrame(100, 100);
    int[] b = a.clone();
    String da = ScreenImage.digest(100, 100, a);
    assertEquals(da, ScreenImage.digest(100, 100, b));
    b[5050] ^= 1;
    assertNotEquals(da, ScreenImage.digest(100, 100, b));
  }

  @Test
  public void encodeSkipsCompressionWhenIfNoneMatchMatches() throws Exception {
    int[] pixels = syntheticFrame(64, 64);
    JSONObject first =
        ScreenshotEncoder.encode(
            new ScreenshotEncoder.CapturedFrame(pixels, 64, 64, 0, "jpeg", 82, null));
    assertFalse(first.optBoolean("unchanged", false));
    assertEquals("jpeg", first.getString("codec"));
    String digest = first.getString("digest");
    byte[] jpegBytes = Base64.getDecoder().decode(first.getString("data"));
    BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(jpegBytes));
    assertEquals(64, decoded.getWidth());
    assertEquals(64, decoded.getHeight());

    JSONObject second =
        ScreenshotEncoder.encode(
            new ScreenshotEncoder.CapturedFrame(pixels, 64, 64, 0, "jpeg", 82, digest));
    assertTrue(second.getBoolean("unchanged"));
    assertEquals(digest, second.getString("digest"));
    assertFalse(second.has("data"));
    assertFalse(second.has("jpeg"));
    assertFalse(second.has("png"));
  }

  @Test
  public void encodeSupportsFastPngWithAlphaAndAlphaCompositedJpeg() throws Exception {
    int[] pixels = new int[4 * 4];
    // Transparent corner (like a round watch), semi-transparent red, opaque green.
    pixels[0] = 0x00FFFFFF;
    pixels[1] = 0x80FF0000;
    pixels[2] = 0xFF00FF00;

    JSONObject png =
        ScreenshotEncoder.encode(
            new ScreenshotEncoder.CapturedFrame(pixels, 4, 4, 90, "png", 100, null));
    assertEquals("png", png.getString("codec"));
    assertEquals(90, png.getInt("rotation"));
    assertEquals(png.getString("data"), png.getString("png"));
    BufferedImage pngImg =
        ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(png.getString("png"))));
    assertEquals(0x00000000, pngImg.getRGB(0, 0) & 0xFF000000);
    assertEquals(0xFF00FF00, pngImg.getRGB(2, 0));

    JSONObject jpeg =
        ScreenshotEncoder.encode(
            new ScreenshotEncoder.CapturedFrame(pixels, 4, 4, null, "jpeg", 90, null));
    assertEquals("jpeg", jpeg.getString("codec"));
    assertFalse(jpeg.has("rotation"));
    BufferedImage jpgImg =
        ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(jpeg.getString("jpeg"))));
    assertEquals(4, jpgImg.getWidth());
    assertEquals(4, jpgImg.getHeight());
  }

  @Test
  public void h264WithoutAnEncoderIsAJpeg() throws Exception {
    ScreenshotEncoder.CapturedFrame frame =
        new ScreenshotEncoder.CapturedFrame(syntheticFrame(64, 64), 64, 64, 0, "h264", 82, null);
    ee.schimke.composeai.simulator.video.ScreenVideo broken =
        new ee.schimke.composeai.simulator.video.ScreenVideo(
            arguments -> {
              throw new java.io.IOException("no ffmpeg");
            });
    for (JSONObject reply :
        new JSONObject[] {
          ScreenshotEncoder.encode(frame, null, false), ScreenshotEncoder.encode(frame, broken, true)
        }) {
      assertEquals("jpeg", reply.getString("codec"));
      assertFalse(reply.has("key"));
      byte[] jpeg = Base64.getDecoder().decode(reply.getString("data"));
      assertEquals(64, ImageIO.read(new ByteArrayInputStream(jpeg)).getWidth());
    }
  }
}

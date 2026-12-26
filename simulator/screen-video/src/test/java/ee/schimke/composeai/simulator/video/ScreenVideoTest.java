package ee.schimke.composeai.simulator.video;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class ScreenVideoTest {

  private int starts;

  private final ScreenVideo.Ffmpeg ffmpeg =
      arguments -> {
        starts++;
        return ffmpeg(arguments);
      };

  private static Process ffmpeg(List<String> arguments) throws IOException {
    List<String> command = new ArrayList<>(List.of("ffmpeg"));
    command.addAll(arguments);
    return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
  }

  private static void assumeH264() {
    boolean has;
    try {
      Process p = ffmpeg(List.of("-hide_banner", "-encoders"));
      has = new String(p.getInputStream().readAllBytes()).contains("libx264");
    } catch (IOException e) {
      has = false;
    }
    assumeTrue("needs ffmpeg with libx264", has);
  }

  /** Stripes, moved down by {@code offset}. */
  private static int[] screen(int width, int height, int offset) {
    int[] pixels = new int[width * height];
    for (int y = 0; y < height; y++) {
      for (int x = 0; x < width; x++) {
        int v = ((y - offset) * 37 + x / 9 * 11) & 0xff;
        pixels[y * width + x] = 0xff000000 | v << 16 | (255 - v) << 8 | 0x40;
      }
    }
    return pixels;
  }

  @Test
  public void eachPictureIsAnsweredWithItsOwnUnit() {
    assumeH264();
    try (ScreenVideo video = new ScreenVideo(ffmpeg)) {
      ScreenVideo.Unit first = video.encode(screen(201, 301, 0), 201, 301, false);
      assertTrue(first.key());
      // The parameter sets, then the picture: a decoder starts from this alone.
      assertArrayEquals(new byte[] {0, 0, 0, 1}, java.util.Arrays.copyOf(first.data(), 4));
      assertEquals(7, first.data()[4] & 0x1f);
      for (int n = 1; n < 8; n++) {
        ScreenVideo.Unit next = video.encode(screen(201, 301, n * 30), 201, 301, false);
        assertNotNull(next);
        assertFalse(next.key());
        assertTrue(next.data().length < first.data().length / 2);
      }
      assertEquals(1, starts);
    }
  }

  @Test
  public void aKeyUnitIsMadeWhenAskedForAndAtANewSize() {
    assumeH264();
    try (ScreenVideo video = new ScreenVideo(ffmpeg)) {
      assertTrue(video.encode(screen(200, 300, 0), 200, 300, false).key());
      assertTrue(video.encode(screen(200, 300, 1), 200, 300, true).key());
      assertTrue(video.encode(screen(300, 200, 1), 300, 200, false).key());
      assertFalse(video.encode(screen(300, 200, 2), 300, 200, false).key());
      assertEquals(3, starts);
    }
  }

  @Test
  public void anEncoderWithNothingToDoEndsAndTheNextPictureStartsAnother() throws Exception {
    assumeH264();
    try (ScreenVideo video = new ScreenVideo(ffmpeg, 50, 5_000)) {
      video.encode(screen(200, 300, 0), 200, 300, false);
      long deadline = System.nanoTime() + 5_000_000_000L;
      while (video.running() && System.nanoTime() < deadline) Thread.sleep(10);
      assertFalse(video.running());
      assertTrue(video.encode(screen(200, 300, 1), 200, 300, false).key());
    }
  }

  @Test
  public void anEncoderThatCannotRunIsGivenUp() {
    ScreenVideo.Ffmpeg none =
        arguments -> {
          starts++;
          throw new IOException("no ffmpeg");
        };
    try (ScreenVideo video = new ScreenVideo(none)) {
      for (int n = 0; n < 10; n++) assertNull(video.encode(screen(20, 30, n), 20, 30, false));
      assertEquals(3, starts);
    }
  }

  @Test(timeout = 30_000)
  public void aHungEncoderIsEndedWhileIdleCleanupWaits() throws Exception {
    assumeH264();
    ScreenVideo.Ffmpeg hung = arguments -> new ProcessBuilder("sleep", "60").start();
    try (ScreenVideo busy = new ScreenVideo(ffmpeg, 50, 5_000);
        ScreenVideo stuck = new ScreenVideo(hung, 50, 500)) {
      synchronized (busy) {
        assertNotNull(busy.encode(screen(200, 300, 0), 200, 300, false));
        Thread.sleep(200); // Its cleanup is due, and waits for this lock.
        assertNull(stuck.encode(screen(200, 300, 0), 200, 300, false));
      }
    }
  }

  @Test
  public void transparentPixelsAreDrawnOverBlack() throws Exception {
    assumeH264();
    int[] pixels = new int[64 * 64];
    java.util.Arrays.fill(pixels, 0x00ffffff);
    byte[] unit;
    try (ScreenVideo video = new ScreenVideo(ffmpeg)) {
      unit = video.encode(pixels, 64, 64, false).data();
    }
    Process p = ffmpeg(List.of("-f", "h264", "-i", "pipe:0", "-f", "rawvideo", "-pix_fmt", "rgb24", "pipe:1"));
    p.getOutputStream().write(unit);
    p.getOutputStream().close();
    byte[] rgb = p.getInputStream().readAllBytes();
    assertEquals(64 * 64 * 3, rgb.length);
    for (byte b : rgb) assertTrue((b & 0xff) < 4);
  }
}

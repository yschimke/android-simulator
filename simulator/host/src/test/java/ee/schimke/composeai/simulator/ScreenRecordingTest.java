package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import org.junit.Test;

public class ScreenRecordingTest {

  private static BufferedImage solid(int w, int h, int argb) {
    BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
    int[] px = new int[w * h];
    Arrays.fill(px, argb);
    img.setRGB(0, 0, w, h, px, 0, w);
    return img;
  }

  private static void offer(ScreenRecording r, int w, int h, int argb) {
    int[] px = new int[w * h];
    Arrays.fill(px, argb);
    r.frame(px, w, h);
  }

  @Test
  public void extensionFollowsTheFormat() {
    assertEquals("a.gif", ScreenRecording.withExtension(new File("/x/a.mp4"), "gif").getName());
    assertEquals("a.MP4", ScreenRecording.withExtension(new File("/x/a.MP4"), "mp4").getName());
    assertEquals("demo.gif", ScreenRecording.withExtension(new File("/x/demo"), "gif").getName());
  }

  @Test
  public void gifHoldsEachScreenAndFitsAResize() throws Exception {
    File dir = Files.createTempDirectory("screenrecord-").toFile();
    try {
      ScreenRecording r =
          ScreenRecording.start(
              new File(dir, "out.mp4"), "gif", 20, 0, 0, solid(101, 60, 0xFFFF0000));
      assertEquals(ScreenRecording.Format.GIF, r.format);
      assertEquals("out.gif", r.file.getName());
      // Odd sizes are made even.
      assertEquals(100, r.width());
      assertEquals(60, r.height());
      Thread.sleep(150);
      offer(r, 101, 60, 0xFF00FF00);
      Thread.sleep(150);
      // Rotated: fitted into the first frame's size.
      offer(r, 60, 101, 0xFF0000FF);
      Thread.sleep(150);
      assertFalse(r.expired());
      File out = r.stop();
      assertTrue(out.isFile());
      assertEquals(3, frameCount(out));
      BufferedImage last = readFrame(out, 2);
      assertEquals(100, last.getWidth());
      // Letterboxed: black at the side, blue in the middle.
      assertEquals(0x000000, last.getRGB(2, 30) & 0xFFFFFF);
      assertEquals(0x0000FF, last.getRGB(50, 30) & 0xFFFFFF);
    } finally {
      for (File f : dir.listFiles()) f.delete();
      dir.delete();
    }
  }

  @Test
  public void aGifPathAsksForAGif() throws Exception {
    File dir = Files.createTempDirectory("screenrecord-").toFile();
    try {
      ScreenRecording r =
          ScreenRecording.start(new File(dir, "c.gif"), "auto", 0, 0, 0, solid(8, 8, -1));
      assertEquals(ScreenRecording.Format.GIF, r.format);
      assertEquals(10, r.fps);
      r.stop();
    } finally {
      for (File f : dir.listFiles()) f.delete();
      dir.delete();
    }
  }

  @Test
  public void gifDelaysFollowTheTimelineAtAnyRate() {
    for (int fps : new int[] {10, 15, 24, 30, 60}) {
      long cs = 0;
      long written = 0;
      // A frame changing every tick for 3 seconds: dropped frames hand their time on.
      for (long tick = 1; tick <= 3L * fps; tick++) {
        int delay = ScreenRecording.gifDelay(tick, written, fps);
        if (delay >= ScreenRecording.GIF_MIN_DELAY_CS) {
          written += delay;
          cs += delay;
        }
      }
      assertEquals("fps " + fps, 300, cs);
    }
  }

  @Test
  public void timeLimitExpires() throws Exception {
    File dir = Files.createTempDirectory("screenrecord-").toFile();
    try {
      ScreenRecording r =
          ScreenRecording.start(new File(dir, "t.gif"), "gif", 10, 0, 50, solid(8, 8, -1));
      Thread.sleep(80);
      assertTrue(r.expired());
      r.stop();
    } finally {
      for (File f : dir.listFiles()) f.delete();
      dir.delete();
    }
  }

  @Test
  public void mp4ThroughFfmpeg() throws Exception {
    assumeNotNull(ScreenRecording.ffmpeg());
    File dir = Files.createTempDirectory("screenrecord-").toFile();
    try {
      ScreenRecording r =
          ScreenRecording.start(new File(dir, "v"), "auto", 15, 0, 0, solid(64, 48, 0xFF336699));
      assertEquals(ScreenRecording.Format.MP4, r.format);
      Thread.sleep(300);
      offer(r, 64, 48, 0xFFFFFFFF);
      Thread.sleep(300);
      File out = r.stop();
      assertEquals("v.mp4", out.getName());
      assertTrue(out.length() > 0);
      assertTrue(r.written() >= 5);
    } finally {
      for (File f : dir.listFiles()) f.delete();
      dir.delete();
    }
  }

  /**
   * Detailed frames that take longer to encode than a frame period still play as long as they were
   * recorded: the timeline is the wall clock, not one tick per encode.
   */
  @Test
  public void aSlowEncodeKeepsItsTime() throws Exception {
    File dir = Files.createTempDirectory("screenrecord-").toFile();
    try {
      for (String format : new String[] {"gif", "mp4"}) {
        if (format.equals("mp4") && ScreenRecording.ffmpeg() == null) continue;
        java.util.Random random = new java.util.Random(1);
        int side = 720;
        int[] px = new int[side * side];
        long started = System.nanoTime();
        ScreenRecording r =
            ScreenRecording.start(
                new File(dir, "slow." + format), format, 30, 0, 0, solid(side, side, -1));
        while (System.nanoTime() - started < 2_000_000_000L) {
          for (int i = 0; i < px.length; i++) px[i] = 0xFF000000 | random.nextInt();
          r.frame(px, side, side);
          Thread.sleep(10);
        }
        File out = r.stop();
        long recordedMs = (System.nanoTime() - started) / 1_000_000;
        long playedMs =
            format.equals("gif") ? gifDelaysCs(out) * 10L : r.written() * 1000L / r.fps;
        assertTrue(
            format + " played " + playedMs + " ms of " + recordedMs,
            playedMs > recordedMs * 8 / 10 && playedMs < recordedMs * 12 / 10);
      }
    } finally {
      for (File f : dir.listFiles()) f.delete();
      dir.delete();
    }
  }

  private static long gifDelaysCs(File gif) throws Exception {
    try (ImageInputStream in = ImageIO.createImageInputStream(gif)) {
      ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
      reader.setInput(in);
      long cs = 0;
      for (int i = 0, n = reader.getNumImages(true); i < n; i++) {
        org.w3c.dom.Node root =
            reader.getImageMetadata(i).getAsTree("javax_imageio_gif_image_1.0");
        for (org.w3c.dom.Node c = root.getFirstChild(); c != null; c = c.getNextSibling()) {
          if (c.getNodeName().equals("GraphicControlExtension")) {
            cs += Integer.parseInt(c.getAttributes().getNamedItem("delayTime").getNodeValue());
          }
        }
      }
      return cs;
    }
  }

  private static int frameCount(File gif) throws Exception {
    try (ImageInputStream in = ImageIO.createImageInputStream(gif)) {
      ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
      reader.setInput(in);
      return reader.getNumImages(true);
    }
  }

  private static BufferedImage readFrame(File gif, int index) throws Exception {
    try (ImageInputStream in = ImageIO.createImageInputStream(gif)) {
      ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
      reader.setInput(in);
      return reader.read(index);
    }
  }
}

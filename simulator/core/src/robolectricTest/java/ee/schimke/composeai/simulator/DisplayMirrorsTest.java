package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecInfo.VideoCapabilities;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Display;
import android.view.Surface;
import ee.schimke.composeai.simulator.media.HostCodecs;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowDisplayManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowMediaCodec;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowVirtualDisplay;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** {@link DisplayMirrors}: a display's screen, encoded as H.264 the way a mirroring server does. */
@RunWith(RobolectricTestRunner.class)
@Config(
    sdk = 35,
    shadows = {
      SimulatorShadowMediaCodec.class,
      SimulatorShadowDisplayManager.class,
      SimulatorShadowVirtualDisplay.class
    })
public class DisplayMirrorsTest {

  private static final int WIDTH = 64;
  private static final int HEIGHT = 96;

  @Rule public final TemporaryFolder folder = new TemporaryFolder();

  private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
  private final ByteArrayOutputStream stream = new ByteArrayOutputStream();
  private MediaCodec codec;
  private VirtualDisplay virtual;

  @Before
  public void setUp() throws Exception {
    Assume.assumeNotNull("ffmpeg with libx264 required", HostCodecs.videoEncoder());
    mirror(null, null);
  }

  private void mirror(MediaCodec.Callback callback, Handler handler) throws Exception {
    codec = MediaCodec.createEncoderByType("video/avc");
    MediaFormat format = MediaFormat.createVideoFormat("video/avc", WIDTH, HEIGHT);
    format.setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000);
    format.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);
    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface);
    if (callback != null) codec.setCallback(callback, handler);
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    Surface surface = codec.createInputSurface();
    virtual =
        (VirtualDisplay)
            DisplayManager.class
                .getMethod(
                    "createVirtualDisplay",
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    Surface.class)
                .invoke(null, "mirror", WIDTH, HEIGHT, Display.DEFAULT_DISPLAY, surface);
    codec.start();
  }

  @After
  public void tearDown() {
    if (virtual != null) virtual.release();
    if (codec != null) codec.release();
  }

  /** Shows one [color] on the display, once it is asked for. */
  private void show(int color, int width, int height) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    List<DisplayMirrors.Mirror> due = DisplayMirrors.due();
    while (due.isEmpty() && System.nanoTime() < deadline) {
      Thread.sleep(5);
      due = DisplayMirrors.due();
    }
    assertEquals(1, due.size());
    int[] pixels = new int[width * height];
    Arrays.fill(pixels, color);
    due.get(0).frame(pixels, width, height);
    due.get(0).done();
  }

  /** The flags of the next buffer, whose bytes are added to {@link #stream}. */
  private int next() {
    int index = codec.dequeueOutputBuffer(info, 10_000_000);
    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
      assertNotNull(codec.getOutputFormat().getByteBuffer("csd-0"));
      index = codec.dequeueOutputBuffer(info, 10_000_000);
    }
    assertTrue("no output: " + index, index >= 0);
    ByteBuffer buffer = codec.getOutputBuffer(index);
    byte[] bytes = new byte[info.size];
    buffer.get(bytes);
    stream.writeBytes(bytes);
    codec.releaseOutputBuffer(index, false);
    return info.flags;
  }

  /** The middle pixel of each frame of {@link #stream}, as a player shows them. */
  private int[] decoded() throws Exception {
    File h264 = folder.newFile();
    Files.write(h264.toPath(), stream.toByteArray());
    ProcessBuilder builder =
        new ProcessBuilder(
                HostCodecs.ffmpegPath(), "-v", "error", "-f", "h264", "-i", h264.getPath(),
                "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "rgb24", "pipe:1")
            .redirectError(ProcessBuilder.Redirect.INHERIT);
    byte[] raw = builder.start().getInputStream().readAllBytes();
    int size = WIDTH * HEIGHT * 3;
    int[] middles = new int[raw.length / size];
    for (int i = 0; i < middles.length; i++) {
      int at = i * size + (HEIGHT / 2 * WIDTH + WIDTH / 2) * 3;
      middles[i] =
          (raw[at] & 0xff) << 16 | (raw[at + 1] & 0xff) << 8 | (raw[at + 2] & 0xff);
    }
    return middles;
  }

  private static void assertColor(int expected, int actual) {
    for (int shift = 0; shift <= 16; shift += 8) {
      int off = Math.abs((expected >> shift & 0xff) - (actual >> shift & 0xff));
      assertTrue(Integer.toHexString(actual), off < 12);
    }
  }

  @Test
  public void eachScreenIsAFrameAsSoonAsItIsShown() throws Exception {
    show(0xffff0000, WIDTH, HEIGHT);
    assertEquals(MediaCodec.BUFFER_FLAG_CODEC_CONFIG, next());
    // Before another is shown: a viewer sees the last one too.
    assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME, next());
    long first = info.presentationTimeUs;
    show(0xff0000ff, WIDTH, HEIGHT);
    assertEquals(0, next());
    assertTrue(info.presentationTimeUs > first);
    int[] frames = decoded();
    assertEquals(2, frames.length);
    assertColor(0xff0000, frames[0]);
    assertColor(0x0000ff, frames[1]);
  }

  @Test
  public void aScreenOfAnotherSizeIsFitted() throws Exception {
    show(0xff00ff00, WIDTH * 3, HEIGHT);
    next();
    next();
    assertColor(0x00ff00, decoded()[0]);
  }

  @Test
  public void theStreamEndsWhenItsInputDoes() throws Exception {
    show(0xffffffff, WIDTH, HEIGHT);
    codec.signalEndOfInputStream();
    assertEquals(MediaCodec.BUFFER_FLAG_CODEC_CONFIG, next());
    assertEquals(MediaCodec.BUFFER_FLAG_KEY_FRAME, next());
    assertEquals(MediaCodec.BUFFER_FLAG_END_OF_STREAM, next());
  }

  @Test
  public void aCallbackSetBeforeItIsConfiguredHearsOfEachFrame() throws Exception {
    tearDown();
    HandlerThread thread = new HandlerThread("codec");
    thread.start();
    BlockingQueue<String> heard = new LinkedBlockingQueue<>();
    MediaCodec.Callback callback =
        new MediaCodec.Callback() {
          @Override
          public void onInputBufferAvailable(MediaCodec codec, int index) {
            heard.add("input");
          }

          @Override
          public void onOutputBufferAvailable(
              MediaCodec codec, int index, MediaCodec.BufferInfo info) {
            heard.add("output " + info.flags);
            codec.releaseOutputBuffer(index, false);
          }

          @Override
          public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
            heard.add("format");
          }

          @Override
          public void onError(MediaCodec codec, MediaCodec.CodecException e) {
            heard.add("error");
          }
        };
    try {
      mirror(callback, new Handler(thread.getLooper()));
      show(0xffff0000, WIDTH, HEIGHT);
      assertEquals("format", heard.poll(10, TimeUnit.SECONDS));
      assertEquals(
          "output " + MediaCodec.BUFFER_FLAG_CODEC_CONFIG, heard.poll(10, TimeUnit.SECONDS));
      assertEquals("output " + MediaCodec.BUFFER_FLAG_KEY_FRAME, heard.poll(10, TimeUnit.SECONDS));
    } finally {
      thread.quit();
    }
  }

  @Test
  public void aClientThatFallsBehindMissesScreensButNotTheLast() throws Exception {
    for (int i = 0; i < 20; i++) show(0xff000000 | i * 5, WIDTH, HEIGHT);
    show(0xffff0000, WIDTH, HEIGHT);
    assertEquals(MediaCodec.BUFFER_FLAG_CODEC_CONFIG, next());
    int[] frames;
    int count = 0;
    do {
      next();
      count++;
      assertTrue("frames " + count, count < 15);
      frames = decoded();
    } while ((frames[frames.length - 1] >> 16) < 200);
  }

  @Test
  public void configuredAgainItReportsItsFormatAgain() throws Exception {
    show(0xffff0000, WIDTH, HEIGHT);
    assertEquals(MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, codec.dequeueOutputBuffer(info, 10_000_000));
    codec.stop();
    MediaFormat format = MediaFormat.createVideoFormat("video/avc", WIDTH * 2, HEIGHT);
    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface);
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    virtual.setSurface(codec.createInputSurface());
    codec.start();
    show(0xff0000ff, WIDTH, HEIGHT);
    assertEquals(MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, codec.dequeueOutputBuffer(info, 10_000_000));
    assertEquals(WIDTH * 2, codec.getOutputFormat().getInteger(MediaFormat.KEY_WIDTH));
  }

  @Test
  public void aReleasedMirrorAsksForNothing() {
    virtual.release();
    assertTrue(DisplayMirrors.due().isEmpty());
  }

  @Test
  public void theEncoderSaysWhatItCanDo() {
    assertEquals("c2.simulator.avc.encoder", codec.getCodecInfo().getName());
    VideoCapabilities video =
        codec.getCodecInfo().getCapabilitiesForType("video/avc").getVideoCapabilities();
    assertEquals(2, video.getWidthAlignment());
    assertTrue(video.isSizeSupported(1080, 2400));
  }
}

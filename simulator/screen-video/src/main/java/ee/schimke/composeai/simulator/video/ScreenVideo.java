package ee.schimke.composeai.simulator.video;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * One display's screen as H.264, for a viewer that streams it: {@link #encode} gives each picture's
 * access unit before it returns. Each unit but a {@linkplain Unit#key() key} one needs all those
 * since the last key one.
 *
 * <p>The encoder is an {@code ffmpeg} of its own, started by the first picture and by each that must
 * be a key one ({@code ffmpeg} takes no such request while it runs), and ended once no picture has
 * come for {@link #IDLE_MILLIS}, so a screen at rest holds no memory for it.
 */
public final class ScreenVideo implements AutoCloseable {

  /** Starts the host's {@code ffmpeg}, one with {@code libx264}, with these arguments. */
  public interface Ffmpeg {
    Process start(List<String> arguments) throws IOException;
  }

  /**
   * A picture's H.264 access unit in Annex B, its parameter sets in front when {@code key}. An odd
   * width or height is one more in the video, whose last column or row repeats the one before it.
   */
  public record Unit(byte[] data, boolean key) {}

  static final long IDLE_MILLIS = 10_000;

  /** An encoder that takes this long over one picture hangs, and is ended. */
  private static final long STUCK_MILLIS = 5_000;

  /** After this many pictures in a row that could not be encoded, no more are tried. */
  private static final int MAX_FAILURES = 3;

  /**
   * Ends encoders that hang. It takes no lock, and must not wait behind {@link #IDLE}: a picture
   * holds its display's lock for as long as its encoder hangs.
   */
  private static final ScheduledExecutorService WATCHDOG = timer("screen-video-watchdog");

  /** Ends encoders with nothing to do, each under its display's lock. */
  private static final ScheduledExecutorService IDLE = timer("screen-video-idle");

  private static ScheduledExecutorService timer(String name) {
    return Executors.newSingleThreadScheduledExecutor(
        r -> {
          Thread t = new Thread(r, name);
          t.setDaemon(true);
          return t;
        });
  }

  private final Ffmpeg ffmpeg;
  private final long idleMillis;
  private final long stuckMillis;
  private H264Encoder encoder;
  private ScheduledFuture<?> idle;
  private int failures;

  public ScreenVideo(Ffmpeg ffmpeg) {
    this(ffmpeg, IDLE_MILLIS, STUCK_MILLIS);
  }

  ScreenVideo(Ffmpeg ffmpeg, long idleMillis, long stuckMillis) {
    this.ffmpeg = ffmpeg;
    this.idleMillis = idleMillis;
    this.stuckMillis = stuckMillis;
  }

  /**
   * The unit of {@code pixels} (0xAARRGGBB, drawn over black), which is a key one when {@code key},
   * when the size changed, and when the encoder had ended. Null when it cannot be encoded: the
   * caller sends an image instead.
   */
  public synchronized Unit encode(int[] pixels, int width, int height, boolean key) {
    if (failures >= MAX_FAILURES || width < 2 || height < 2) return null;
    if (idle != null) idle.cancel(false);
    try {
      if (encoder != null && (key || !encoder.takes(width, height))) end();
      if (encoder == null) encoder = new H264Encoder(ffmpeg, width, height);
      H264Encoder current = encoder;
      ScheduledFuture<?> stuck =
          WATCHDOG.schedule(current::kill, stuckMillis, TimeUnit.MILLISECONDS);
      Unit unit;
      try {
        unit = current.encode(pixels);
      } finally {
        stuck.cancel(false);
      }
      failures = 0;
      idle = IDLE.schedule(() -> endIfStill(current), idleMillis, TimeUnit.MILLISECONDS);
      return unit;
    } catch (IOException e) {
      failures++;
      end();
      return null;
    }
  }

  synchronized boolean running() {
    return encoder != null;
  }

  private synchronized void endIfStill(H264Encoder which) {
    // A picture that came as the timer fired has set a timer of its own.
    if (encoder == which && idle != null && idle.getDelay(TimeUnit.MILLISECONDS) <= 0) end();
  }

  private void end() {
    if (encoder != null) encoder.kill();
    encoder = null;
  }

  @Override
  public synchronized void close() {
    if (idle != null) idle.cancel(false);
    failures = MAX_FAILURES;
    end();
  }
}

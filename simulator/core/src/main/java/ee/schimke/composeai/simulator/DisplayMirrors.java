package ee.schimke.composeai.simulator;

import android.hardware.display.VirtualDisplay;
import android.view.Surface;
import ee.schimke.composeai.simulator.media.HostVideoEncoder;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Virtual displays that show another display's screen, as a screen mirroring server makes one
 * ({@code DisplayManager.createVirtualDisplay} with a display to mirror). They are not displays of
 * the simulator's: each only passes on what the other shows, to the surface of a video encoder
 * ({@link HostVideoEncoder}).
 *
 * <p>A headless simulator draws nothing by itself, so the main loop asks what is {@link #due} and
 * gives it the screen ({@link Mirror#frame}).
 */
public final class DisplayMirrors {

  private DisplayMirrors() {}

  private static final Map<VirtualDisplay, Mirror> MIRRORS = new ConcurrentHashMap<>();

  public static void add(VirtualDisplay virtual, int display, Surface surface) {
    MIRRORS.put(virtual, DeviceProcesses.own(new Mirror(display, surface)));
  }

  /** The mirror [virtual] is, or null for any other virtual display. */
  public static Mirror of(VirtualDisplay virtual) {
    return MIRRORS.get(virtual);
  }

  public static void remove(VirtualDisplay virtual) {
    MIRRORS.remove(virtual);
  }

  /** The mirrors that want the screen now. */
  static List<Mirror> due() {
    if (MIRRORS.isEmpty()) return List.of();
    long now = System.nanoTime();
    List<Mirror> due = new ArrayList<>();
    for (Mirror mirror : MIRRORS.values()) if (mirror.due(now)) due.add(mirror);
    return due;
  }

  /** One display shown on one surface. */
  public static final class Mirror implements Closeable {
    final int display;
    private volatile Surface surface;
    private long nextNanos = System.nanoTime();
    private long askedNanos;

    private Mirror(int display, Surface surface) {
      this.display = display;
      this.surface = surface;
    }

    /** The process that made it has ended. */
    @Override
    public void close() {
      MIRRORS.values().remove(this);
    }

    public void surface(Surface surface) {
      this.surface = surface;
    }

    private boolean due(long now) {
      if (now - nextNanos < 0 || HostVideoEncoder.of(surface) == null) return false;
      askedNanos = now;
      return true;
    }

    /** The screen, as ARGB pixels of the display's size, which this keeps. */
    void frame(int[] pixels, int width, int height) {
      HostVideoEncoder encoder = HostVideoEncoder.of(surface);
      if (encoder != null) encoder.frame(pixels, width, height);
    }

    /**
     * The screen was drawn, or could not be: the next is due after a frame's time, or three times
     * what drawing this one took, which leaves the app most of its main thread.
     */
    void done() {
      HostVideoEncoder encoder = HostVideoEncoder.of(surface);
      long period = 1_000_000_000L / (encoder == null ? 1 : encoder.fps());
      long now = System.nanoTime();
      nextNanos = Math.max(askedNanos + period, now + 2 * (now - askedNanos));
    }
  }
}

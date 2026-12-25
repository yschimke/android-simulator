package ee.schimke.composeai.simulator;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;

/**
 * A recording of a display, as {@code adb shell screenrecord} makes one: the {@code screenrecord}
 * command. An MP4 through the host's {@code ffmpeg} when it has one with {@code libx264}, else an
 * animated GIF, which the JDK writes itself.
 *
 * <p>The device draws only when something changes, and a headless simulator captures nothing per
 * draw, so the recording keeps its own clock: the main thread offers it the screen at most {@link
 * #fps} times a second ({@link #due}, {@link #frame}), and a ticker writes the latest frame that
 * often, again while the screen holds still (MP4), or for longer (GIF). The size is the first
 * frame's, at most {@link Format#maxSide} across and even; a later frame of another size (a
 * rotation, a resize) is fitted into it, letterboxed.
 */
final class ScreenRecording {

  enum Format {
    MP4("mp4", 15, 1920),
    GIF("gif", 10, 720);

    final String extension;
    final int defaultFps;
    final int maxSide;

    Format(String extension, int defaultFps, int maxSide) {
      this.extension = extension;
      this.defaultFps = defaultFps;
      this.maxSide = maxSide;
    }

    static Format parse(String name) {
      for (Format f : values()) {
        if (f.extension.equalsIgnoreCase(name)) return f;
      }
      throw new IllegalArgumentException("format must be mp4, gif or auto, not " + name);
    }
  }

  final File file;
  final Format format;
  final int fps;
  final int display;
  final long maxMillis;
  private final long startedNanos = System.nanoTime();
  private final BufferedImage canvas;
  private final Object lock = new Object();
  private final Thread ticker;
  private long version;
  private long offered;
  private long nextDueNanos;
  private long written;
  private volatile boolean stopped;
  private volatile Throwable failure;
  private Process process;
  private OutputStream pipe;
  private GifWriter gif;

  private ScreenRecording(
      File file, Format format, int fps, int display, long maxMillis, BufferedImage first)
      throws IOException {
    this.file = file;
    this.format = format;
    this.fps = fps;
    this.display = display;
    this.maxMillis = maxMillis;
    double fit = Math.min(1.0, format.maxSide / (double) Math.max(first.getWidth(), first.getHeight()));
    // Even sizes: H.264 with 4:2:0 chroma needs them.
    int w = Math.max(2, (int) Math.round(first.getWidth() * fit) & ~1);
    int h = Math.max(2, (int) Math.round(first.getHeight() * fit) & ~1);
    canvas = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
    draw(first);
    File parent = file.getAbsoluteFile().getParentFile();
    if (parent != null) parent.mkdirs();
    if (format == Format.MP4) {
      ProcessBuilder builder =
          new ProcessBuilder(
                  ffmpeg(),
                  "-hide_banner",
                  "-loglevel",
                  "error",
                  "-y",
                  "-f",
                  "rawvideo",
                  "-pix_fmt",
                  "bgra",
                  "-s",
                  w + "x" + h,
                  "-r",
                  Integer.toString(fps),
                  "-i",
                  "-",
                  "-c:v",
                  "libx264",
                  "-preset",
                  "veryfast",
                  "-crf",
                  "20",
                  "-pix_fmt",
                  "yuv420p",
                  "-movflags",
                  "+faststart",
                  file.getPath())
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .redirectError(ProcessBuilder.Redirect.DISCARD);
      if (ffmpegWithoutLibraryPath) builder.environment().remove("LD_LIBRARY_PATH");
      process = builder.start();
      pipe = new BufferedOutputStream(process.getOutputStream(), w * h * 4);
    } else {
      gif = new GifWriter(ImageIO.createImageOutputStream(file));
    }
    nextDueNanos = startedNanos + 1_000_000_000L / fps;
    ticker = new Thread(this::tick, "screenrecord");
    ticker.setDaemon(true);
    ticker.start();
  }

  /**
   * Starts recording into {@code path} from {@code first}, the screen now. {@code format} is
   * {@code auto} (a GIF for a {@code .gif} path, else MP4 where the host can encode one, else GIF),
   * {@code mp4} or {@code gif}; the file's extension is made to match.
   */
  static ScreenRecording start(
      File path, String format, int fps, int display, long maxMillis, BufferedImage first)
      throws IOException {
    Format chosen;
    String named = path.getName().toLowerCase(Locale.ROOT);
    if ((format == null || format.isEmpty() || format.equalsIgnoreCase("auto"))
        && named.endsWith(".gif")) {
      // A .gif asks for one, whatever the host could encode.
      chosen = Format.GIF;
    } else if (format == null || format.isEmpty() || format.equalsIgnoreCase("auto")) {
      chosen = ffmpeg() != null ? Format.MP4 : Format.GIF;
    } else {
      chosen = Format.parse(format);
      if (chosen == Format.MP4 && ffmpeg() == null) {
        throw new IllegalStateException(
            "an MP4 needs ffmpeg with libx264 on the PATH; use format gif, or auto");
      }
    }
    int rate = fps > 0 ? Math.min(fps, 60) : chosen.defaultFps;
    return new ScreenRecording(
        withExtension(path, chosen.extension), chosen, rate, display, maxMillis, first);
  }

  /** {@code path} with {@code extension} in place of its own (or added). */
  static File withExtension(File path, String extension) {
    String name = path.getName();
    int dot = name.lastIndexOf('.');
    String stem = dot > 0 ? name.substring(0, dot) : name;
    if (dot > 0 && name.substring(dot + 1).equalsIgnoreCase(extension)) return path;
    return new File(path.getAbsoluteFile().getParentFile(), stem + "." + extension);
  }

  /** Whether the main thread should offer a frame now: {@link #fps} times a second at most. */
  boolean due() {
    if (stopped) return false;
    long now = System.nanoTime();
    if (now < nextDueNanos) return false;
    nextDueNanos = now + 1_000_000_000L / fps;
    return true;
  }

  /** Whether the recording has run for its time limit. */
  boolean expired() {
    return maxMillis > 0 && elapsedMillis() >= maxMillis;
  }

  long elapsedMillis() {
    return (System.nanoTime() - startedNanos) / 1_000_000;
  }

  /** The frames the main thread has offered. */
  long frames() {
    synchronized (lock) {
      return offered;
    }
  }

  /** The frames written to the file, held frames counted each time (MP4) or once (GIF). */
  long written() {
    return written;
  }

  int width() {
    return canvas.getWidth();
  }

  int height() {
    return canvas.getHeight();
  }

  /** The screen now, as ARGB pixels; copied, so the caller may reuse {@code pixels}. */
  void frame(int[] pixels, int width, int height) {
    if (stopped) return;
    BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
    image.setRGB(0, 0, width, height, pixels, 0, width);
    draw(image);
  }

  private void draw(BufferedImage image) {
    synchronized (lock) {
      Graphics2D g = canvas.createGraphics();
      try {
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, canvas.getWidth(), canvas.getHeight());
        double fit =
            Math.min(
                canvas.getWidth() / (double) image.getWidth(),
                canvas.getHeight() / (double) image.getHeight());
        int w = (int) Math.round(image.getWidth() * fit);
        int h = (int) Math.round(image.getHeight() * fit);
        if (fit != 1.0) {
          g.setRenderingHint(
              RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        }
        g.drawImage(
            image, (canvas.getWidth() - w) / 2, (canvas.getHeight() - h) / 2, w, h, null);
      } finally {
        g.dispose();
      }
      version++;
      offered++;
    }
  }

  private void tick() {
    long period = 1_000_000_000L / fps;
    long start = System.nanoTime();
    long next = start;
    long writtenVersion = -1;
    BufferedImage held = null;
    // The recording's timeline is the wall clock: an iteration that runs long (a slow encode)
    // loses none of its time. For a GIF: ticks elapsed, and centiseconds of delay written so far.
    long ticks = 0;
    long csWritten = 0;
    ByteBuffer bytes =
        ByteBuffer.allocate(canvas.getWidth() * canvas.getHeight() * 4)
            .order(ByteOrder.LITTLE_ENDIAN);
    try {
      while (!stopped) {
        if (format == Format.MP4) {
          synchronized (lock) {
            if (version != writtenVersion) {
              bytes.clear();
              bytes.asIntBuffer().put(((DataBufferInt) canvas.getRaster().getDataBuffer()).getData());
              writtenVersion = version;
            }
          }
          // One frame for each period since the last write: a slow write repeats the screen
          // rather than shortening the video, up to a second's worth at a time.
          long due = (System.nanoTime() - start) / period + 1;
          for (long n = Math.min(fps, Math.max(1, due - written)); n > 0; n--) {
            pipe.write(bytes.array());
            written++;
          }
        } else {
          ticks = Math.round((System.nanoTime() - start) / (double) period);
          BufferedImage changed = null;
          synchronized (lock) {
            if (version != writtenVersion) {
              writtenVersion = version;
              changed = copy(canvas);
            }
          }
          if (changed != null) {
            if (held != null) {
              int cs = gifDelay(ticks, csWritten, fps);
              // A frame shorter than a GIF's shortest delay is dropped: its time goes to the next.
              if (cs >= GIF_MIN_DELAY_CS) {
                gif.write(held, cs);
                csWritten += cs;
                written++;
              }
            }
            held = changed;
          }
        }
        next += period;
        long wait = next - System.nanoTime();
        if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
        else next = System.nanoTime();
      }
    } catch (InterruptedException e) {
      // Stopping: the held frame is written below.
    } catch (Throwable e) {
      failure = e;
    }
    ticks = Math.round((System.nanoTime() - start) / (double) period);
    if (held != null && gif != null && failure == null) {
      try {
        gif.write(held, Math.max(GIF_MIN_DELAY_CS, gifDelay(ticks, csWritten, fps)));
        written++;
      } catch (IOException e) {
        failure = e;
      }
    }
  }

  /** The shortest delay players honour: browsers play 0 and 1 cs as 10 cs. */
  static final int GIF_MIN_DELAY_CS = 2;

  /**
   * The delay, in centiseconds, of a frame held until tick {@code ticks} when {@code csWritten}
   * have been written before it: from the timeline, not per frame, so rounding never accumulates
   * and the GIF plays as long as it recorded.
   */
  static int gifDelay(long ticks, long csWritten, int fps) {
    return (int) Math.min(65_535, Math.round(ticks * 100.0 / fps) - csWritten);
  }

  /** Stops, finishes the file and returns it; throws when it could not be written. */
  File stop() throws Exception {
    if (stopped) return file;
    stopped = true;
    ticker.join(5_000);
    if (gif != null) gif.close();
    if (pipe != null) {
      try {
        pipe.close();
      } catch (IOException ignored) {
        // ffmpeg exited first: its exit code says why.
      }
    }
    if (process != null) {
      if (!process.waitFor(60, TimeUnit.SECONDS)) process.destroyForcibly();
      else if (failure == null && process.exitValue() != 0) {
        failure = new IllegalStateException("ffmpeg exited " + process.exitValue());
      }
    }
    Throwable f = failure;
    if (f instanceof Exception e) throw e;
    if (f != null) throw new IllegalStateException(f);
    return file;
  }

  boolean stopped() {
    return stopped;
  }

  private static BufferedImage copy(BufferedImage image) {
    BufferedImage out =
        new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
    Graphics2D g = out.createGraphics();
    g.drawImage(image, 0, 0, null);
    g.dispose();
    return out;
  }

  private static volatile String ffmpeg;
  private static volatile boolean ffmpegLooked;

  /**
   * Whether {@link #ffmpeg} runs only without the JVM's {@code LD_LIBRARY_PATH}: a JDK from Nix
   * sets one for its own libraries, which a system {@code ffmpeg} then loads in place of its own.
   */
  private static volatile boolean ffmpegWithoutLibraryPath;

  /** {@code ffmpeg} on the {@code PATH} with {@code libx264}, looked for once; null for none. */
  static String ffmpeg() {
    if (ffmpegLooked) return ffmpeg;
    synchronized (ScreenRecording.class) {
      if (ffmpegLooked) return ffmpeg;
      String override = System.getenv("ANDROID_SIMULATOR_FFMPEG");
      String exe =
          System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
              ? "ffmpeg.exe"
              : "ffmpeg";
      File found = null;
      if ("none".equals(override)) {
        found = null;
      } else if (override != null && !override.isEmpty()) {
        found = new File(override);
      } else {
        String path = System.getenv("PATH");
        if (path != null) {
          for (String dir : path.split(File.pathSeparator)) {
            File f = new File(dir, exe);
            if (f.isFile() && f.canExecute()) {
              found = f;
              break;
            }
          }
        }
      }
      if (found != null) {
        if (hasLibx264(found, false)) {
          ffmpeg = found.getPath();
        } else if (System.getenv("LD_LIBRARY_PATH") != null && hasLibx264(found, true)) {
          ffmpeg = found.getPath();
          ffmpegWithoutLibraryPath = true;
        }
      }
      ffmpegLooked = true;
      return ffmpeg;
    }
  }

  /** Starts {@link #ffmpeg} with {@code arguments}, for what streams the screen as video. */
  static Process startFfmpeg(List<String> arguments) throws IOException {
    String exe = ffmpeg();
    if (exe == null) throw new IOException("no ffmpeg with libx264");
    List<String> command = new ArrayList<>(arguments);
    command.add(0, exe);
    ProcessBuilder builder =
        new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
    if (ffmpegWithoutLibraryPath) builder.environment().remove("LD_LIBRARY_PATH");
    return builder.start();
  }

  private static boolean hasLibx264(File ffmpeg, boolean withoutLibraryPath) {
    try {
      ProcessBuilder builder =
          new ProcessBuilder(ffmpeg.getPath(), "-hide_banner", "-encoders").redirectErrorStream(true);
      if (withoutLibraryPath) builder.environment().remove("LD_LIBRARY_PATH");
      Process p = builder.start();
      String out = new String(p.getInputStream().readAllBytes());
      p.waitFor(10, TimeUnit.SECONDS);
      return out.contains("libx264");
    } catch (Exception e) {
      return false;
    }
  }

  /** An animated GIF, looping, each frame with its own delay. */
  private static final class GifWriter {
    private final ImageOutputStream out;
    private final ImageWriter writer = ImageIO.getImageWritersByFormatName("gif").next();
    private boolean started;

    GifWriter(ImageOutputStream out) {
      this.out = out;
      writer.setOutput(out);
    }

    void write(BufferedImage image, int delayCs) throws IOException {
      if (!started) {
        writer.prepareWriteSequence(null);
        started = true;
      }
      ImageTypeSpecifier type = ImageTypeSpecifier.createFromRenderedImage(image);
      IIOMetadata meta = writer.getDefaultImageMetadata(type, null);
      String format = meta.getNativeMetadataFormatName();
      IIOMetadataNode root = (IIOMetadataNode) meta.getAsTree(format);
      IIOMetadataNode control = child(root, "GraphicControlExtension");
      control.setAttribute("disposalMethod", "none");
      control.setAttribute("userInputFlag", "FALSE");
      control.setAttribute("transparentColorFlag", "FALSE");
      control.setAttribute(
          "delayTime", Integer.toString(Math.max(GIF_MIN_DELAY_CS, Math.min(65_535, delayCs))));
      control.setAttribute("transparentColorIndex", "0");
      IIOMetadataNode apps = child(root, "ApplicationExtensions");
      if (apps.getLength() == 0) {
        IIOMetadataNode loop = new IIOMetadataNode("ApplicationExtension");
        loop.setAttribute("applicationID", "NETSCAPE");
        loop.setAttribute("authenticationCode", "2.0");
        loop.setUserObject(new byte[] {1, 0, 0});
        apps.appendChild(loop);
      }
      meta.setFromTree(format, root);
      writer.writeToSequence(new IIOImage(image, null, meta), null);
    }

    private static IIOMetadataNode child(IIOMetadataNode root, String name) {
      for (int i = 0; i < root.getLength(); i++) {
        if (root.item(i).getNodeName().equalsIgnoreCase(name)) {
          return (IIOMetadataNode) root.item(i);
        }
      }
      IIOMetadataNode node = new IIOMetadataNode(name);
      root.appendChild(node);
      return node;
    }

    void close() throws IOException {
      if (started) writer.endWriteSequence();
      writer.dispose();
      out.close();
    }
  }
}

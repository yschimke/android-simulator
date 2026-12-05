package ee.schimke.composeai.simulator.media;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A video's frames, decoded once by the host's {@code ffmpeg} into JPEGs at {@link #FPS} a second
 * (at most {@link #MAX_SECONDS} of it), so a camera filming it shows the frame for any moment.
 */
public final class VideoFrames {

  /** Frames a second kept: twice the camera's, so each of its frames finds one close in time. */
  public static final int FPS = 30;

  /** The longest stretch kept; a longer video is cut, and loops at that point. */
  public static final int MAX_SECONDS = 60;

  /** The largest width kept: the cameras' largest frame. */
  private static final int MAX_WIDTH = 1280;

  private final List<byte[]> frames;

  private VideoFrames(List<byte[]> frames) {
    this.frames = frames;
  }

  public int count() {
    return frames.size();
  }

  /** How long the frames last, in milliseconds. */
  public long durationMs() {
    return frames.size() * 1000L / FPS;
  }

  /** Frame [index] as a JPEG. */
  public byte[] jpeg(int index) {
    return frames.get(index);
  }

  /**
   * The frame showing [elapsedMs] into the video: from the start again past its end when
   * [loop], or else its last frame.
   */
  public int index(long elapsedMs, boolean loop) {
    long frame = Math.max(0, elapsedMs) * FPS / 1000;
    if (loop) return (int) (frame % frames.size());
    return (int) Math.min(frame, frames.size() - 1);
  }

  /** [path]'s video frames; fails when there is no {@code ffmpeg} or no video in it. */
  public static VideoFrames decode(String path) throws IOException {
    String ffmpeg = HostCodecs.ffmpegPath();
    if (ffmpeg == null) throw new IOException("a video scene needs ffmpeg on the host");
    List<String> cmd =
        List.of(
            ffmpeg,
            "-hide_banner",
            "-loglevel",
            "error",
            "-nostdin",
            "-i",
            path,
            "-an",
            "-t",
            "" + MAX_SECONDS,
            "-vf",
            String.format(Locale.ROOT, "fps=%d,scale='min(%d,iw)':-2", FPS, MAX_WIDTH),
            "-q:v",
            "4",
            "-f",
            "mpjpeg",
            "pipe:1");
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.environment().remove("LD_LIBRARY_PATH");
    pb.environment().remove("DYLD_LIBRARY_PATH");
    pb.redirectErrorStream(false);
    Process process = pb.start();
    ByteArrayOutputStream errors = new ByteArrayOutputStream();
    Thread drain =
        new Thread(
            () -> {
              try (InputStream err = process.getErrorStream()) {
                err.transferTo(errors);
              } catch (IOException ignored) {
                // The process ended.
              }
            },
            "video-frames-stderr");
    drain.setDaemon(true);
    drain.start();
    List<byte[]> frames = new ArrayList<>();
    try (DataInputStream in = new DataInputStream(process.getInputStream())) {
      byte[] frame;
      while ((frame = nextPart(in)) != null) frames.add(frame);
    } finally {
      try {
        process.waitFor();
        drain.join(1_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (frames.isEmpty()) {
      String why = errors.toString(StandardCharsets.UTF_8).trim();
      throw new IOException("no video frames in " + path + (why.isEmpty() ? "" : ": " + why));
    }
    return new VideoFrames(frames);
  }

  /**
   * The next part of an {@code ffmpeg -f mpjpeg} stream (a boundary line, headers with its {@code
   * Content-length}, a blank line, then that many bytes), or null at its end.
   */
  public static byte[] nextPart(DataInputStream in) throws IOException {
    int length = -1;
    boolean headers = false;
    while (true) {
      String line = line(in);
      if (line == null) return null;
      if (line.isEmpty()) {
        if (headers) break;
        continue;
      }
      if (line.startsWith("--")) {
        headers = true;
        continue;
      }
      int colon = line.indexOf(':');
      if (colon > 0
          && line.substring(0, colon).trim().equalsIgnoreCase("Content-length")) {
        length = Integer.parseInt(line.substring(colon + 1).trim());
      }
    }
    if (length < 0) throw new IOException("an mpjpeg part without a Content-length");
    byte[] bytes = new byte[length];
    try {
      in.readFully(bytes);
    } catch (EOFException e) {
      return null;
    }
    return bytes;
  }

  /** A CRLF- or LF-ended line of ASCII, or null at the end of [in]. */
  private static String line(InputStream in) throws IOException {
    StringBuilder line = new StringBuilder();
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\n') {
        int end = line.length();
        if (end > 0 && line.charAt(end - 1) == '\r') line.setLength(end - 1);
        return line.toString();
      }
      if (line.length() > 1024) throw new IOException("not an mpjpeg stream");
      line.append((char) b);
    }
    return line.length() == 0 ? null : line.toString();
  }
}

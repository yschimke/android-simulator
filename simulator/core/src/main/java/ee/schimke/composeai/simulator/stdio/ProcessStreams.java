package ee.schimke.composeai.simulator.stdio;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * The process's stdout and stderr as they were when the simulator started, so an app's native code
 * redirecting file descriptors 1 and 2 later does not take the control channel or the log with it.
 *
 * <p>gomobile's runtime ({@code libgojni.so}, Status's) points both descriptors at pipes it reads
 * and forwards to {@code __android_log_write}. A stream on {@link FileDescriptor#out} then wrote the
 * control channel's JSON into that pipe, where the CLI never sees it. Each stream here is a second
 * open of what the descriptor named at startup ({@code /proc/self/fd/N}), which a later {@code
 * dup2} leaves alone; without {@code /proc} it falls back to the descriptor itself.
 *
 * <p>Outside the sandbox (its package is not acquired), so the launcher, which opens these first,
 * and the sandbox share one copy.
 */
public final class ProcessStreams {

  /** The control channel's stdout. */
  public static final PrintStream OUT = open(1, FileDescriptor.out);

  /** The simulator's log. */
  public static final PrintStream ERR = open(2, FileDescriptor.err);

  private ProcessStreams() {}

  /** Opens both streams now, before an app's native code can move the descriptors. */
  public static void capture() {}

  private static PrintStream open(int fd, FileDescriptor fallback) {
    OutputStream stream = null;
    File proc = new File("/proc/self/fd/" + fd);
    if (proc.exists()) {
      try {
        stream = new FileOutputStream(proc, true);
      } catch (IOException | SecurityException e) {
        // A socket, or no access: the descriptor itself.
      }
    }
    if (stream == null) stream = new FileOutputStream(fallback);
    return new PrintStream(stream, true, StandardCharsets.UTF_8);
  }
}

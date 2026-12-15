package ee.schimke.composeai.simulator.apksim;

import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * A stream that writes each line to logcat under [tag]: the shared Data Layer reports on {@code
 * System.out} and {@code System.err}, which apksim's app process does not show, and its log is
 * what {@code apksim-bridge} forwards to {@code simulator_logs}.
 */
final class LogStream extends OutputStream {
  private final int priority;
  private final String tag;
  private final ByteArrayOutputStream line = new ByteArrayOutputStream();

  private LogStream(int priority, String tag) {
    this.priority = priority;
    this.tag = tag;
  }

  static PrintStream of(int priority, String tag) {
    return new PrintStream(new LogStream(priority, tag), true);
  }

  @Override
  public synchronized void write(int b) {
    if (b == '\n') {
      flushLine();
    } else {
      line.write(b);
    }
  }

  @Override
  public synchronized void flush() {
    if (line.size() > 0) flushLine();
  }

  private void flushLine() {
    Log.println(priority, tag, new String(line.toByteArray(), StandardCharsets.UTF_8));
    line.reset();
  }
}

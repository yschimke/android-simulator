package ee.schimke.composeai.simulator.net;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Wireshark's command-line {@code tshark}, used when it is installed and never required: a capture
 * is written without it, and only a summary asked for ({@code pcap} {@code "summary":true}) runs
 * it. Found on the {@code PATH}, or at {@code composeai.simulator.tshark}.
 */
public final class Tshark {

  /** An explicit {@code tshark} to use instead of the one on the {@code PATH}. */
  public static final String PROPERTY = "composeai.simulator.tshark";

  static final long TIMEOUT_SECONDS = 30;
  static final int MAX_OUTPUT = 64 * 1024;
  static final List<String> LOADER_VARIABLES =
      List.of("LD_LIBRARY_PATH", "LD_PRELOAD", "DYLD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES");

  private Tshark() {}

  /** The {@code tshark} to run, or null when there is none. */
  public static File find() {
    String explicit = System.getProperty(PROPERTY);
    if (explicit != null && !explicit.isBlank()) {
      File file = new File(explicit);
      return file.canExecute() ? file : null;
    }
    String path = System.getenv("PATH");
    if (path == null) return null;
    boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
    for (String dir : path.split(File.pathSeparator)) {
      if (dir.isEmpty()) continue;
      File candidate = new File(dir, windows ? "tshark.exe" : "tshark");
      if (candidate.isFile() && candidate.canExecute()) return candidate;
    }
    return null;
  }

  /**
   * {@code tshark -n -r [capture] [args]}, with the dynamic loader's variables removed: the
   * simulator's own (its host native libraries' paths) would load the wrong libraries into a system
   * binary. Null when {@code tshark} is not installed.
   */
  public static ProcessBuilder command(File capture, String... args) {
    File tshark = find();
    if (tshark == null) return null;
    List<String> command = new ArrayList<>();
    command.add(tshark.getPath());
    command.add("-n");
    command.add("-r");
    command.add(capture.getPath());
    command.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(command);
    for (String name : LOADER_VARIABLES) builder.environment().remove(name);
    return builder;
  }

  /**
   * {@code tshark}'s summary of [capture]: its TCP conversations and HTTP requests. Null when
   * {@code tshark} is not installed; its error output when it fails.
   */
  public static String summary(File capture) throws IOException {
    if (find() == null) return null;
    Process process =
        command(capture, "-q", "-z", "conv,tcp", "-z", "http,tree")
            .redirectErrorStream(true)
            .start();
    process.getOutputStream().close();
    byte[] output = process.getInputStream().readNBytes(MAX_OUTPUT);
    try {
      if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        return "tshark did not finish in " + TIMEOUT_SECONDS + " s";
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
    }
    return new String(output, StandardCharsets.UTF_8).strip();
  }
}

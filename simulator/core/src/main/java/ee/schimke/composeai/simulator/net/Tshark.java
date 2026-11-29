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

  /** How long a summary may take before tshark is stopped; tests shorten it. */
  static volatile long timeoutSeconds = 30;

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
    // A named pipe has no end until its writer stops: tshark would read it for as long.
    if (!capture.isFile()) return capture + " is not a file tshark can read to its end (a pipe?)";
    Process process =
        command(capture, "-q", "-z", "conv,tcp", "-z", "http,tree")
            .redirectErrorStream(true)
            .start();
    process.getOutputStream().close();
    // Read on a thread of its own, so the timeout below holds even when tshark writes nothing
    // and never exits; past MAX_OUTPUT the rest is drained, so tshark never blocks writing it.
    java.util.concurrent.CompletableFuture<byte[]> output =
        new java.util.concurrent.CompletableFuture<>();
    Thread reader =
        new Thread(
            () -> {
              try (java.io.InputStream in = process.getInputStream()) {
                byte[] kept = in.readNBytes(MAX_OUTPUT);
                in.transferTo(java.io.OutputStream.nullOutputStream());
                output.complete(kept);
              } catch (IOException e) {
                output.complete(new byte[0]);
              }
            },
            "tshark-output");
    reader.setDaemon(true);
    reader.start();
    long timeout = timeoutSeconds;
    try {
      if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        return "tshark did not finish in " + timeout + " s";
      }
      return new String(output.get(timeout, TimeUnit.SECONDS), StandardCharsets.UTF_8).strip();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
      return "tshark was interrupted";
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      process.destroyForcibly();
      return "tshark's output did not end: " + e;
    }
  }
}

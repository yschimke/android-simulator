package ee.schimke.composeai.renderrun;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The JVM RenderRunTest runs in the guest: one command per stdin line, one answer per stdout line.
 * Written in Java so its classpath is one directory, without the Kotlin standard library.
 */
public final class EchoChild {
  public static void main(String[] args) throws Exception {
    BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    String line;
    while ((line = in.readLine()) != null) {
      String[] parts = line.split(" ", 2);
      String arg = parts.length > 1 ? parts[1] : "";
      switch (parts[0]) {
        case "write": {
          File file = new File("renders", arg).getAbsoluteFile();
          file.getParentFile().mkdirs();
          Files.write(file.toPath(), ("frame " + arg).getBytes(StandardCharsets.UTF_8));
          System.out.println("wrote " + file.getPath());
          break;
        }
        case "read":
          try {
            System.out.println("read " + new String(Files.readAllBytes(new File(arg).toPath()), StandardCharsets.UTF_8));
          } catch (Exception e) {
            System.out.println("unreadable " + e.getClass().getSimpleName());
          }
          break;
        case "tamper":
          try {
            Files.write(new File(arg).toPath(), "tampered".getBytes(StandardCharsets.UTF_8));
            System.out.println("tampered");
          } catch (Exception e) {
            System.out.println("untouched " + e.getClass().getSimpleName());
          }
          break;
        case "net":
          try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(arg, 80), 2000);
            System.out.println("connected");
          } catch (Exception e) {
            System.out.println("offline " + e.getClass().getSimpleName());
          }
          break;
        case "env":
          System.out.println("env " + (System.getenv(arg) == null ? "absent" : "present"));
          break;
        case "cwd":
          System.out.println("cwd " + new File(".").getCanonicalPath());
          break;
        case "symlink": {
          String[] ends = arg.split(" ", 2);
          Files.createSymbolicLink(new File(ends[0]).toPath(), new File(ends[1]).toPath());
          System.out.println("linked");
          break;
        }
        case "fifo": {
          Process mkfifo = new ProcessBuilder("mkfifo", arg).inheritIO().start();
          System.out.println("fifo " + mkfifo.waitFor());
          break;
        }
        case "die":
          System.err.println("dying: " + arg);
          System.err.flush();
          System.exit(3);
          break;
        case "exit":
          System.out.flush();
          System.exit(Integer.parseInt(arg));
          break;
        default:
          System.out.println("unknown " + parts[0]);
      }
      System.out.flush();
    }
  }
}

package ee.schimke.composeai.simulator.net;

import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * A JVM that captures [args[1]] bursts of 4 KiB on one connection to [args[0]], then calls
 * System.exit with the capture still running, as the simulator ends: {@link PcapCaptureTest} checks
 * that every packet reached the file.
 */
public final class PcapExitMain {
  private PcapExitMain() {}

  public static void main(String[] args) throws Exception {
    PcapCapture.start(new File(args[0]));
    InetSocketAddress remote = new InetSocketAddress(InetAddress.getLoopbackAddress(), 8080);
    PcapCapture.Flow flow = PcapCapture.flow(null, () -> null, remote, "localhost");
    byte[] burst = new byte[4096];
    for (int i = 0; i < Integer.parseInt(args[1]); i++) flow.sent(burst, 0, burst.length);
    System.exit(0);
  }
}

package ee.schimke.composeai.simulator;

import org.json.JSONObject;

/**
 * apksim's stand-in for the simulator's network model, which the shared Data Layer tells about
 * its peers. apksim has the host's network as it is, so this node shares both internet and
 * Bluetooth, and a peer's network beacons change nothing here.
 */
public final class NetworkSim {
  private NetworkSim() {}

  public static void addListener(Runnable listener) {}

  public static boolean sharesInternet() {
    return true;
  }

  public static boolean sharesBluetooth() {
    return true;
  }

  public static void peerNetwork(String node, Boolean internet) {}

  public static void peerFrame(String node, JSONObject frame) {}

  public static void forgetPeers() {}
}

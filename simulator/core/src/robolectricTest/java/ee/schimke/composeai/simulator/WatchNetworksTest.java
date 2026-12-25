package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** A watch's own choice of network (`wear`), as its apps' callbacks hear it. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class WatchNetworksTest {

  private static final String PHONE = "phone";

  private final List<String> heard = new ArrayList<>();
  private NetworkSim sim;

  @BeforeEach
  public void setUp() {
    System.setProperty("composeai.simulator.network", "wear,lte");
    NetworkSim.connect(RuntimeEnvironment.getApplication());
    sim = NetworkSim.get();
  }

  @AfterEach
  public void tearDown() {
    NetworkSim.peerNetwork(PHONE, null);
    System.clearProperty("composeai.simulator.network");
  }

  private String transport() {
    return sim.state().optString("default");
  }

  @Test
  public void movesToThePhoneWhenItJoinsAndBackWhenItGoes() {
    sim.register(new Callback(), null, NetworkSim.Kind.DEFAULT);
    sim.cycle();
    assertEquals("wifi", transport());
    NetworkSim.peerNetwork(PHONE, true);
    sim.cycle();
    assertEquals("bluetooth", transport());
    // The phone goes offline: its Bluetooth is no network then.
    NetworkSim.peerNetwork(PHONE, false);
    sim.cycle();
    assertEquals("wifi", transport());
    assertEquals(List.of("available", "lost", "available", "lost", "available"), heard);
  }

  @Test
  public void usesLteOutOfReachOfWifi() throws Exception {
    sim.command(new JSONObject().put("wifi", false));
    assertEquals("cellular", transport());
    sim.command(new JSONObject().put("mobile", "off"));
    assertEquals(false, sim.state().getBoolean("connected"));
  }

  @Test
  public void turnsWifiOnWhileAnAppRequestsIt() throws Exception {
    NetworkSim.peerNetwork(PHONE, true);
    sim.cycle();
    assertEquals(1, sim.state().getJSONArray("networks").length());
    Callback callback = new Callback();
    NetworkRequest wifi =
        new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
    sim.register(callback, wifi, NetworkSim.Kind.REQUEST);
    sim.cycle();
    assertEquals(List.of("available"), heard);
    assertEquals(2, sim.state().getJSONArray("networks").length());
    // The app's other traffic stays on the phone's Bluetooth.
    assertEquals("bluetooth", transport());
    sim.unregister(callback);
    sim.cycle();
    assertEquals(1, sim.state().getJSONArray("networks").length());
  }

  private final class Callback extends ConnectivityManager.NetworkCallback {
    @Override
    public void onAvailable(Network network) {
      heard.add("available");
    }

    @Override
    public void onLost(Network network) {
      heard.add("lost");
    }
  }
}

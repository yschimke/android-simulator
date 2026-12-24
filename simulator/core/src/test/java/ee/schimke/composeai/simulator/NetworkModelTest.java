package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.NetworkModel.Mode;
import ee.schimke.composeai.simulator.NetworkModel.Transport;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class NetworkModelTest {

  @Test
  public void aWatchOnBluetoothReachesTheInternetOnlyThroughItsPhone() {
    NetworkModel m = new NetworkModel();
    assertTrue(m.onLan());
    m.mode(Mode.BLUETOOTH);
    // No phone connected: no link at all.
    assertNull(m.defaultTransport());
    assertFalse(m.internet());
    // The phone connects, but is offline itself: connected, nothing reachable.
    m.phoneConnected = true;
    assertEquals(Transport.BLUETOOTH, m.defaultTransport());
    assertFalse(m.internet());
    m.phoneInternet = true;
    assertEquals(Transport.BLUETOOTH, m.defaultTransport());
    assertTrue(m.internet());
    assertFalse(m.onLan());
    assertFalse(m.isMetered(Transport.BLUETOOTH));
    assertEquals(Mode.BLUETOOTH, Mode.of("bluetooth"));
    // The radio off: the phone is out of reach.
    m.bluetoothRadio = false;
    assertNull(m.defaultTransport());
    m.bluetoothRadio = true;
    m.airplane(true);
    assertNull(m.defaultTransport());
    m.airplane(false);
    m.mode(Mode.CELLULAR);
    assertFalse(m.onLan());
    m.mode(Mode.VPN);
    assertTrue(m.onLan());
  }

  /** A paired watch whose phone is connected and online. */
  private static NetworkModel watch() {
    NetworkModel m = new NetworkModel();
    m.mode(Mode.of("wear"));
    m.phoneConnected = true;
    m.phoneInternet = true;
    return m;
  }

  @Test
  public void aWatchPrefersItsPhoneThenWifiThenLte() {
    NetworkModel m = watch();
    m.mobile = NetworkModel.Mobile.AUTO;
    // The other radios rest while the phone is there.
    assertEquals(List.of(Transport.BLUETOOTH), m.networks());
    assertFalse(m.onLan());
    m.phoneConnected = false;
    assertEquals(List.of(Transport.WIFI), m.networks());
    assertTrue(m.internet());
    // Out of reach of Wi-Fi, or with it switched off.
    m.wifiConnected = false;
    assertEquals(List.of(Transport.CELLULAR), m.networks());
    assertTrue(m.isMetered(Transport.CELLULAR));
    m.wifiConnected = true;
    m.wifiRadio = false;
    assertEquals(List.of(Transport.CELLULAR), m.networks());
    m.phoneConnected = true;
    assertEquals(List.of(Transport.BLUETOOTH), m.networks());
  }

  @Test
  public void aWatchStartedWithoutItsPhoneIsOnWifi() {
    NetworkModel m = new NetworkModel();
    m.mode(Mode.WEAR);
    assertEquals(Transport.WIFI, m.defaultTransport());
    assertTrue(m.internet());
  }

  @Test
  public void aPhoneWithoutInternetOrBluetoothIsNoNetwork() {
    NetworkModel m = watch();
    m.phoneInternet = false;
    assertEquals(List.of(Transport.WIFI), m.networks());
    m.phoneInternet = true;
    m.bluetoothRadio = false;
    assertEquals(List.of(Transport.WIFI), m.networks());
    // Without LTE nothing is left.
    m.wifiRadio = false;
    assertNull(m.defaultTransport());
    assertFalse(m.internet());
  }

  @Test
  public void aWatchTurnsOnARadioAnAppRequests() {
    NetworkModel m = watch();
    m.wifiRequested = true;
    m.cellularRequested = true;
    // No LTE in this watch.
    assertEquals(List.of(Transport.WIFI, Transport.BLUETOOTH), m.networks());
    m.mobile = NetworkModel.Mobile.AUTO;
    assertEquals(
        List.of(Transport.CELLULAR, Transport.WIFI, Transport.BLUETOOTH), m.networks());
    m.mobile = NetworkModel.Mobile.OFF;
    m.wifiRequested = false;
    assertEquals(List.of(Transport.BLUETOOTH), m.networks());
    m.mobile = NetworkModel.Mobile.ON;
    m.cellularRequested = false;
    assertEquals(List.of(Transport.CELLULAR, Transport.BLUETOOTH), m.networks());
    m.airplane(true);
    assertNull(m.defaultTransport());
  }

  @Test
  public void aChargingWatchPrefersWifiOnlyWhenAsked() {
    NetworkModel m = watch();
    m.charging = true;
    assertEquals(Transport.BLUETOOTH, m.defaultTransport());
    m.wifiWhenCharging = true;
    assertEquals(List.of(Transport.BLUETOOTH, Transport.WIFI), m.networks());
    m.charging = false;
    assertEquals(List.of(Transport.BLUETOOTH), m.networks());
  }

  @Test
  public void wifiByDefault() {
    NetworkModel m = new NetworkModel();
    assertEquals(Transport.WIFI, m.defaultTransport());
    assertTrue(m.internet());
    assertFalse(m.isMetered(Transport.WIFI));
  }

  @Test
  public void airplaneTakesWifiAndCellularAndRestoresWifi() {
    NetworkModel m = new NetworkModel();
    m.airplane(true);
    assertNull(m.defaultTransport());
    assertFalse(m.internet());
    // Wi-Fi back on in airplane mode, as a user can.
    m.wifiRadio = true;
    assertEquals(Transport.WIFI, m.defaultTransport());
    m.airplane(false);
    assertTrue(m.wifiRadio);

    m.mode(Mode.CELLULAR);
    assertEquals(Transport.CELLULAR, m.defaultTransport());
    assertTrue(m.isMetered(Transport.CELLULAR));
    m.airplane(true);
    assertNull(m.defaultTransport());
    m.airplane(false);
    assertEquals(Transport.CELLULAR, m.defaultTransport());
  }

  @Test
  public void wifiOffBeforeAirplaneStaysOffAfter() {
    NetworkModel m = new NetworkModel();
    m.wifiRadio = false;
    m.airplane(true);
    m.airplane(false);
    assertFalse(m.wifiRadio);
    assertNull(m.defaultTransport());
  }

  @Test
  public void vpnSitsOverWifiAndCaptiveHasNoInternet() {
    NetworkModel m = new NetworkModel();
    m.mode(Mode.VPN);
    assertEquals(Arrays.asList(Transport.WIFI, Transport.VPN), m.networks());
    m.mode(Mode.CAPTIVE);
    assertEquals(Transport.WIFI, m.defaultTransport());
    assertFalse(m.internet());
    m.mode(Mode.ETHERNET);
    m.airplane(true);
    assertEquals(Transport.ETHERNET, m.defaultTransport());
  }

  @Test
  public void mobileDataSwitchAndMeteredOverride() {
    NetworkModel m = new NetworkModel();
    m.mode(Mode.CELLULAR);
    m.data = false;
    assertNull(m.defaultTransport());
    m.mode(Mode.WIFI);
    m.metered = true;
    assertTrue(m.isMetered(Transport.WIFI));
    assertEquals(Mode.CAPTIVE, Mode.of("no-internet"));
    assertEquals(Mode.OFFLINE, Mode.of("offline"));
  }
}

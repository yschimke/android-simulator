package ee.schimke.composeai.simulator;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The simulated device's radios and what it is connected through, without Android: which networks
 * exist for a given mode, Wi-Fi switch, mobile-data switch and airplane mode, as a phone decides
 * it. {@link NetworkSim} turns the answer into {@code ConnectivityManager} state.
 *
 * <p>Airplane mode turns the Wi-Fi radio (and Bluetooth, which {@link BluetoothSim} owns) off and
 * takes cellular away; either radio can be switched back on while it lasts, and turning it off
 * restores what was on before. Ethernet is wired, and stays.
 */
public final class NetworkModel {

  /** What the device is connected through, when its radios let it. */
  enum Mode {
    /** In range of nothing: no network at all. */
    OFFLINE,
    /** A validated, unmetered Wi-Fi network. */
    WIFI,
    /** Mobile data: metered, with a {@code TelephonyManager} network type. */
    CELLULAR,
    ETHERNET,
    /** A VPN over Wi-Fi: the VPN is the default network, Wi-Fi beneath it. */
    VPN,
    /** Wi-Fi behind a captive portal: connected, never validated, no internet. */
    CAPTIVE,
    /**
     * A watch's Bluetooth link to its phone, the phone proxying its traffic: up while the phone is
     * connected, with internet only while the phone has it, and never the home network's names,
     * which the watch's own DNS does not resolve.
     */
    BLUETOOTH,
    /**
     * A watch's own choice between Bluetooth through its phone, Wi-Fi and LTE, as Wear OS makes it
     * ({@link NetworkModel#wearNetworks}).
     */
    WEAR;

    String id() {
      return name().toLowerCase(Locale.ROOT);
    }

    boolean usesWifi() {
      return this == WIFI || this == VPN || this == CAPTIVE || this == WEAR;
    }

    static Mode of(String id) {
      try {
        return valueOf(id.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
      } catch (IllegalArgumentException e) {
        if (id.equalsIgnoreCase("no-internet") || id.equalsIgnoreCase("noInternet")) return CAPTIVE;
        if (id.equalsIgnoreCase("mobile") || id.equalsIgnoreCase("data")) return CELLULAR;
        if (id.equalsIgnoreCase("none")) return OFFLINE;
        throw new IllegalArgumentException(
            "network mode is offline, wifi, cellular, ethernet, vpn, captive, bluetooth or wear, not "
                + id);
      }
    }
  }

  /** One network's transport, in the order a device ranks them for the default. */
  enum Transport {
    BLUETOOTH,
    CELLULAR,
    WIFI,
    ETHERNET,
    VPN
  }

  /** A watch's cellular radio, in {@link Mode#WEAR}: the watch's Mobile setting. */
  enum Mobile {
    /** A watch without LTE. */
    NONE,
    OFF,
    /** On while neither Bluetooth nor Wi-Fi has a network, or an app asks for cellular. */
    AUTO,
    /** Always on. */
    ON;

    String id() {
      return name().toLowerCase(Locale.ROOT);
    }

    static Mobile of(String id) {
      try {
        return valueOf(id.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("mobile is none, off, auto or on, not " + id);
      }
    }
  }

  Mode mode = Mode.WIFI;
  Mobile mobile = Mobile.NONE;

  /**
   * Whether a charging watch prefers Wi-Fi to its phone's Bluetooth, as Wear OS does. Off by
   * default: a simulated device starts on a charger, and a watch is mostly used off one.
   */
  boolean wifiWhenCharging;

  /** Whether the device is on a charger, for {@link #wifiWhenCharging}. */
  boolean charging;

  /** Whether an app's {@code requestNetwork} asks for Wi-Fi: a watch turns it on for that. */
  boolean wifiRequested;

  /** Whether an app's {@code requestNetwork} asks for cellular. */
  boolean cellularRequested;

  boolean airplane;
  boolean wifiRadio = true;

  /** Mobile data, the user's switch. */
  public boolean data = true;

  /** Whether the Wi-Fi radio is associated with an access point. */
  boolean wifiConnected = true;

  /** Overrides each network's own metering; null leaves it (cellular metered, the rest not). */
  Boolean metered;

  /**
   * Whether the Wi-Fi radio was on when airplane mode went on: turning it off restores it. The
   * device's, so it travels with the rest of its networks ({@code NetworkSim.devicePart}).
   */
  boolean wifiBeforeAirplane = true;

  /** Whether a phone is connected over the Data Layer: the far end of {@link Mode#BLUETOOTH}. */
  boolean phoneConnected;

  /** Whether that phone's own default network reaches the internet. */
  boolean phoneInternet;

  /** Whether this device's Bluetooth radio is on: {@link Mode#BLUETOOTH} rides it. */
  boolean bluetoothRadio = true;

  /** Switches to [mode]; Wi-Fi associates when the mode is over Wi-Fi, and drops otherwise. */
  void mode(Mode mode) {
    this.mode = mode;
    wifiConnected = mode.usesWifi();
    if (mode.usesWifi()) wifiRadio = true;
    if (mode == Mode.CELLULAR) data = true;
  }

  /** Airplane mode on saves and switches off the Wi-Fi radio; off restores it. */
  void airplane(boolean on) {
    if (on == airplane) return;
    airplane = on;
    if (on) {
      wifiBeforeAirplane = wifiRadio;
      wifiRadio = false;
    } else {
      wifiRadio = wifiRadio || wifiBeforeAirplane;
    }
  }

  /** The networks up, default last. */
  List<Transport> networks() {
    List<Transport> up = new ArrayList<>();
    switch (mode) {
      case WIFI:
      case CAPTIVE:
        if (wifiRadio && wifiConnected) up.add(Transport.WIFI);
        break;
      case VPN:
        if (wifiRadio && wifiConnected) {
          up.add(Transport.WIFI);
          up.add(Transport.VPN);
        }
        break;
      case CELLULAR:
        if (!airplane && data) up.add(Transport.CELLULAR);
        break;
      case ETHERNET:
        up.add(Transport.ETHERNET);
        break;
      case BLUETOOTH:
        if (!airplane && bluetoothRadio && phoneConnected) up.add(Transport.BLUETOOTH);
        break;
      case WEAR:
        return wearNetworks();
      case OFFLINE:
        break;
    }
    return up;
  }

  /**
   * The networks a watch has up, default last, as Wear OS's connectivity service decides (its
   * {@code WearWifiMediator}, {@code WearCellularMediator} and proxy network scores, published with
   * the Android 9 and 10 SDK sources). Bluetooth through the phone is preferred, and is a network
   * only while the phone has internet. While it is up the other radios stay off, unless an app
   * requests one. Without it Wi-Fi comes up, then LTE where Wi-Fi has nothing to join. On a charger
   * Wi-Fi comes up too and outranks Bluetooth ({@link #wifiWhenCharging}).
   */
  private List<Transport> wearNetworks() {
    boolean proxy = !airplane && bluetoothRadio && phoneConnected && phoneInternet;
    boolean onCharger = wifiWhenCharging && charging;
    boolean wifi = wifiRadio && wifiConnected && (!proxy || wifiRequested || onCharger);
    boolean cellular =
        !airplane
            && data
            && (mobile == Mobile.ON
                || (mobile == Mobile.AUTO && (cellularRequested || (!proxy && !wifi))));
    List<Transport> up = new ArrayList<>();
    if (cellular) up.add(Transport.CELLULAR);
    if (proxy && onCharger) up.add(Transport.BLUETOOTH);
    if (wifi) up.add(Transport.WIFI);
    if (proxy && !onCharger) up.add(Transport.BLUETOOTH);
    return up;
  }

  Transport defaultTransport() {
    List<Transport> up = networks();
    return up.isEmpty() ? null : up.get(up.size() - 1);
  }

  /** Whether the default network reaches the internet (and so passes validation). */
  boolean internet() {
    if (defaultTransport() == null || mode == Mode.CAPTIVE) return false;
    return mode != Mode.BLUETOOTH || phoneInternet;
  }

  /**
   * Whether the default network is the home network, whose DNS answers its own names ({@code
   * homeassistant.local}): Wi-Fi (a captive portal's too), Ethernet, or a VPN over Wi-Fi. Cellular
   * and a watch's Bluetooth proxy are not.
   */
  boolean onLan() {
    Transport t = defaultTransport();
    return t == Transport.WIFI || t == Transport.ETHERNET || t == Transport.VPN;
  }

  /** {@code BluetoothAdapter.STATE_OFF} / {@code STATE_ON}. */
  static final int BLUETOOTH_OFF = 10;

  static final int BLUETOOTH_ON = 12;

  /**
   * The Bluetooth adapter's state at startup: off in airplane mode ({@code launch --network
   * airplane}), else on. Robolectric's adapter starts in no state at all (0), which BLE libraries
   * reject.
   */
  static int bluetoothAtStartup(int robolectricState, boolean airplane) {
    if (airplane) return BLUETOOTH_OFF;
    return robolectricState == 0 ? BLUETOOTH_ON : robolectricState;
  }

  boolean isMetered(Transport transport) {
    if (metered != null) return metered;
    return transport == Transport.CELLULAR;
  }
}

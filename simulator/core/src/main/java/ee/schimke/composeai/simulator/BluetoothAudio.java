package ee.schimke.composeai.simulator;

import android.app.Application;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.ParcelUuid;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.AudioDeviceInfoBuilder;
import org.robolectric.shadows.ShadowAudioManager;
import org.robolectric.shadows.ShadowBluetoothA2dp;
import org.robolectric.shadows.ShadowBluetoothAdapter;
import org.robolectric.shadows.ShadowBluetoothDevice;
import org.robolectric.shadows.ShadowBluetoothHeadset;
import org.robolectric.util.ReflectionHelpers;

/**
 * Classic Bluetooth audio devices — headphones, earbuds, a car kit — connecting and disconnecting,
 * as the Bluetooth stack and the audio service report it to apps:
 *
 * <ul>
 *   <li>the A2DP and HEADSET (HFP) profile proxies {@code BluetoothAdapter.getProfileProxy}
 *       hands out, whose {@code getConnectedDevices()} and {@code getConnectionState} follow;
 *   <li>the broadcasts, in a device's order: {@code ACL_CONNECTED}, then each profile's {@code
 *       CONNECTION_STATE_CHANGED} (connecting, connected) and the adapter's; on a disconnect, {@code
 *       AUDIO_BECOMING_NOISY} first (media apps pause on it), then each profile's (disconnecting,
 *       disconnected), the adapter's and {@code ACL_DISCONNECTED};
 *   <li>the device itself: bonded, a headphones {@code BluetoothClass}, the profiles' service
 *       UUIDs, its battery level ({@code BATTERY_LEVEL_CHANGED});
 *   <li>{@code AudioManager}'s output devices: a {@code TYPE_BLUETOOTH_A2DP} (and {@code
 *       TYPE_BLUETOOTH_SCO} for HFP) device while connected, with the {@code AudioDeviceCallback}s
 *       told.
 * </ul>
 */
final class BluetoothAudio {

  /** {@code BluetoothDevice.ACTION_BATTERY_LEVEL_CHANGED}, hidden. */
  static final String ACTION_BATTERY_LEVEL_CHANGED =
      "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED";

  static final String EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL";

  /** Audio/video, headphones, with the audio and rendering service bits: what headphones report. */
  static final int HEADPHONES_CLASS = 0x240418;

  private static final String A2DP_SINK = "0000110b-0000-1000-8000-00805f9b34fb";
  private static final String HANDS_FREE = "0000111e-0000-1000-8000-00805f9b34fb";
  private static final String AVRCP = "0000110e-0000-1000-8000-00805f9b34fb";

  private final Application app;
  private final Navigator navigator;
  private final Protocol protocol;
  private final BluetoothA2dp a2dp;
  private final BluetoothHeadset headset;

  /** Connected devices: address → the profiles connected ({@code a2dp}, {@code hfp}). */
  private final Map<String, Set<String>> connected = new LinkedHashMap<>();

  private final Map<String, List<AudioDeviceInfo>> outputs = new LinkedHashMap<>();

  private final Map<String, Integer> batteries = new LinkedHashMap<>();

  /** The battery level last reported for [address], or null. */
  Integer batteryOf(String address) {
    return batteries.get(address);
  }

  BluetoothAudio(Application app, Navigator navigator, Protocol protocol, ShadowBluetoothAdapter adapter) {
    this.app = app;
    this.navigator = navigator;
    this.protocol = protocol;
    // The proxies the profile services hand out; instrumented framework classes construct without
    // their binder plumbing, and Robolectric's shadows keep the connected devices.
    this.a2dp = ReflectionHelpers.callConstructor(BluetoothA2dp.class);
    this.headset = ReflectionHelpers.callConstructor(BluetoothHeadset.class);
    adapter.setProfileProxy(BluetoothProfile.A2DP, a2dp);
    adapter.setProfileProxy(BluetoothProfile.HEADSET, headset);
  }

  /**
   * {@code bluetooth connect}: [device] connects with [c]'s {@code profiles} (default {@code
   * ["a2dp", "hfp"]}); {@code battery}? its level.
   */
  void connect(BluetoothDevice device, JSONObject c, ShadowBluetoothAdapter adapter)
      throws JSONException {
    Set<String> profiles = new LinkedHashSet<>();
    JSONArray requested = c.optJSONArray("profiles");
    if (requested == null) {
      profiles.add("a2dp");
      profiles.add("hfp");
    } else {
      for (int i = 0; i < requested.length(); i++) {
        String p = requested.getString(i).toLowerCase(Locale.ROOT);
        if (!p.equals("a2dp") && !p.equals("hfp")) {
          throw new IllegalArgumentException("profiles are a2dp and hfp, not " + p);
        }
        profiles.add(p);
      }
    }
    ShadowBluetoothDevice shadow = Shadow.extract(device);
    if (!c.has("deviceClass")) {
      try {
        shadow.setBluetoothClass(
            android.bluetooth.BluetoothClass.class
                .getDeclaredConstructor(int.class)
                .newInstance(HEADPHONES_CLASS));
      } catch (ReflectiveOperationException e) {
        // Left unset.
      }
    }
    List<ParcelUuid> uuids = new ArrayList<>();
    JSONArray extra = c.optJSONArray("uuids");
    for (int i = 0; extra != null && i < extra.length(); i++) {
      uuids.add(ParcelUuid.fromString(AdvertisingData.uuid(extra.getString(i)).toString()));
    }
    if (profiles.contains("a2dp")) {
      uuids.add(ParcelUuid.fromString(A2DP_SINK));
      uuids.add(ParcelUuid.fromString(AVRCP));
    }
    if (profiles.contains("hfp")) uuids.add(ParcelUuid.fromString(HANDS_FREE));
    shadow.setUuids(uuids.toArray(new ParcelUuid[0]));

    String address = device.getAddress();
    boolean firstConnection = connected.isEmpty();
    Set<String> already = connected.get(address);
    if (already == null) {
      shadow.setConnected(true);
      send(new Intent(BluetoothDevice.ACTION_ACL_CONNECTED), device);
      already = new LinkedHashSet<>();
      connected.put(address, already);
    }
    for (String profile : profiles) {
      if (!already.add(profile)) continue;
      profileState(device, profile, BluetoothProfile.STATE_DISCONNECTED, BluetoothProfile.STATE_CONNECTING);
      if (profile.equals("a2dp")) {
        shadowA2dp().addDevice(device, BluetoothProfile.STATE_CONNECTED);
      } else {
        shadowHeadset().addDevice(device, BluetoothProfile.STATE_CONNECTED);
      }
      profileState(device, profile, BluetoothProfile.STATE_CONNECTING, BluetoothProfile.STATE_CONNECTED);
      adapter.setProfileConnectionState(profileId(profile), BluetoothProfile.STATE_CONNECTED);
      addOutput(address, profile);
    }
    // The adapter's state is the aggregate: connected with its first device, not again per device.
    if (firstConnection) {
      adapterConnectionState(device, BluetoothAdapter.STATE_DISCONNECTED, BluetoothAdapter.STATE_CONNECTED);
    }
    if (c.has("battery")) battery(device, c.getInt("battery"));
    protocol.event(
        "bluetooth",
        new Protocol.Json()
            .put("state", "connected")
            .put("address", address)
            .put("name", device.getName())
            .put("profiles", new JSONArray(already))
            .object());
  }

  /** The device's battery level changed: {@code getBatteryLevel()}, and its broadcast. */
  void battery(BluetoothDevice device, int level) {
    ShadowBluetoothDevice shadow = Shadow.extract(device);
    shadow.setBatteryLevel(level);
    batteries.put(device.getAddress(), level);
    navigator.broadcast(
        new Intent(ACTION_BATTERY_LEVEL_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(EXTRA_BATTERY_LEVEL, level));
  }

  /** Whether [proxy] is the A2DP or HEADSET proxy this provides. */
  boolean provides(BluetoothProfile proxy) {
    return proxy == a2dp || proxy == headset;
  }

  /** Whether [device] is connected for audio. */
  boolean isConnected(BluetoothDevice device) {
    return connected.containsKey(device.getAddress());
  }

  /** [device] disconnects (the user turned the headphones off, or walked away). */
  void disconnect(BluetoothDevice device, ShadowBluetoothAdapter adapter) {
    Set<String> profiles = connected.remove(device.getAddress());
    if (profiles == null) return;
    if (profiles.contains("a2dp")) {
      // AudioService sends it as the route leaves the headphones, before the profile reports.
      navigator.broadcast(new Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }
    for (String profile : profiles) {
      profileState(device, profile, BluetoothProfile.STATE_CONNECTED, BluetoothProfile.STATE_DISCONNECTING);
      if (profile.equals("a2dp")) {
        shadowA2dp().removeDevice(device);
      } else {
        shadowHeadset().removeDevice(device);
      }
      profileState(device, profile, BluetoothProfile.STATE_DISCONNECTING, BluetoothProfile.STATE_DISCONNECTED);
      boolean anyLeft = false;
      for (Set<String> others : connected.values()) anyLeft |= others.contains(profile);
      if (!anyLeft) {
        adapter.setProfileConnectionState(profileId(profile), BluetoothProfile.STATE_DISCONNECTED);
      }
    }
    removeOutputs(device.getAddress());
    // Disconnected only when the last device goes.
    if (connected.isEmpty()) {
      adapterConnectionState(device, BluetoothAdapter.STATE_CONNECTED, BluetoothAdapter.STATE_DISCONNECTED);
    }
    ShadowBluetoothDevice shadow = Shadow.extract(device);
    shadow.setConnected(false);
    send(new Intent(BluetoothDevice.ACTION_ACL_DISCONNECTED), device);
    protocol.event(
        "bluetooth",
        new Protocol.Json()
            .put("state", "disconnected")
            .put("address", device.getAddress())
            .put("profiles", new JSONArray(profiles))
            .object());
  }

  /** The audio connections, for the {@code bluetooth} command's state. */
  JSONArray describe() {
    JSONArray out = new JSONArray();
    for (Map.Entry<String, Set<String>> e : connected.entrySet()) {
      out.put(
          new Protocol.Json()
              .put("address", e.getKey())
              .put("profiles", new JSONArray(e.getValue()))
              .object());
    }
    return out;
  }

  Set<String> profilesOf(String address) {
    Set<String> profiles = connected.get(address);
    return profiles == null ? Set.of() : profiles;
  }

  // ---------------------------------------------------------------------------------------------

  private void profileState(BluetoothDevice device, String profile, int from, int to) {
    String action =
        profile.equals("a2dp")
            ? BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED
            : BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED;
    navigator.broadcast(
        new Intent(action)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, from)
            .putExtra(BluetoothProfile.EXTRA_STATE, to));
  }

  private void adapterConnectionState(BluetoothDevice device, int from, int to) {
    navigator.broadcast(
        new Intent(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothAdapter.EXTRA_PREVIOUS_CONNECTION_STATE, from)
            .putExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, to));
  }

  private void send(Intent intent, BluetoothDevice device) {
    navigator.broadcast(
        intent
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            // BluetoothDevice.TRANSPORT_BREDR: a classic link.
            .putExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_BREDR));
  }

  private void addOutput(String address, String profile) {
    int type =
        profile.equals("a2dp")
            ? AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            : AudioDeviceInfo.TYPE_BLUETOOTH_SCO;
    AudioDeviceInfo info = AudioDeviceInfoBuilder.newBuilder().setType(type).build();
    outputs.computeIfAbsent(address, a -> new ArrayList<>()).add(info);
    try {
      audio().addOutputDevice(info, true);
    } catch (RuntimeException e) {
      // An SDK without AudioDeviceInfo callbacks: the profiles still report.
    }
    if (profile.equals("a2dp")) {
      updateMediaRouterBluetooth(nameForAddress(address));
    }
  }

  private void removeOutputs(String address) {
    List<AudioDeviceInfo> infos = outputs.remove(address);
    if (infos == null) return;
    boolean hadA2dp = false;
    for (AudioDeviceInfo info : infos) {
      if (info.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) hadA2dp = true;
      try {
        audio().removeOutputDevice(info, true);
      } catch (RuntimeException e) {
        // As above.
      }
    }
    if (hadA2dp) {
      String remaining = null;
      for (Map.Entry<String, Set<String>> e : connected.entrySet()) {
        if (e.getValue().contains("a2dp")) {
          remaining = nameForAddress(e.getKey());
          break;
        }
      }
      updateMediaRouterBluetooth(remaining);
    }
  }

  private String nameForAddress(String address) {
    for (BluetoothDevice d : a2dp.getConnectedDevices()) {
      if (address.equals(d.getAddress()) && d.getName() != null && !d.getName().isEmpty()) {
        return d.getName();
      }
    }
    return "Bluetooth Headphones";
  }

  /** Updates platform {@code MediaRouter}'s Bluetooth A2DP route so AndroidX MediaRouter sees it. */
  private void updateMediaRouterBluetooth(String deviceName) {
    try {
      android.media.MediaRouter router = app.getSystemService(android.media.MediaRouter.class);
      if (router == null) return;
      org.robolectric.shadows.ShadowMediaRouter shadow = Shadow.extract(router);
      if (deviceName == null) {
        shadow.removeBluetoothRoute();
        return;
      }
      // Same AudioRoutesInfo dispatch as ShadowMediaRouter.addBluetoothRoute, carrying the real
      // connected device's name instead of Robolectric's placeholder string.
      android.os.Parcel parcel = android.os.Parcel.obtain();
      try {
        android.text.TextUtils.writeToParcel(deviceName, parcel, 0);
        parcel.setDataPosition(0);
        Object routesInfo =
            ReflectionHelpers.callInstanceMethod(
                ReflectionHelpers.getStaticField(
                    Class.forName("android.media.AudioRoutesInfo"), "CREATOR"),
                "createFromParcel",
                ReflectionHelpers.ClassParameter.from(android.os.Parcel.class, parcel));
        Object sStatic =
            ReflectionHelpers.getStaticField(android.media.MediaRouter.class, "sStatic");
        if (sStatic != null) {
          ReflectionHelpers.callInstanceMethod(
              sStatic,
              "updateAudioRoutes",
              ReflectionHelpers.ClassParameter.from(routesInfo.getClass(), routesInfo));
          android.media.MediaRouter.RouteInfo bt =
              ReflectionHelpers.getField(sStatic, "mBluetoothA2dpRoute");
          if (bt != null) {
            router.selectRoute(android.media.MediaRouter.ROUTE_TYPE_LIVE_AUDIO, bt);
          }
        }
      } finally {
        parcel.recycle();
      }
    } catch (ReflectiveOperationException | RuntimeException e) {
      // Best effort: AudioManager output devices are already updated.
    }
  }

  private ShadowAudioManager audio() {
    return Shadow.extract(app.getSystemService(AudioManager.class));
  }

  private ShadowBluetoothA2dp shadowA2dp() {
    return Shadow.extract(a2dp);
  }

  private ShadowBluetoothHeadset shadowHeadset() {
    return Shadow.extract(headset);
  }

  private static int profileId(String profile) {
    return profile.equals("a2dp") ? BluetoothProfile.A2DP : BluetoothProfile.HEADSET;
  }
}

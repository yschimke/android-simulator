package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.XmlResourceParser;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Parcelable;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowUsbManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * USB devices plugged into the simulated phone, as the USB host service presents them: {@code
 * UsbManager.getDeviceList()} lists each, and the attach and detach are the system's broadcasts
 * ({@code USB_DEVICE_ATTACHED} with {@code EXTRA_DEVICE}, {@code USB_DEVICE_DETACHED}) to the
 * app's runtime and manifest receivers.
 *
 * <p>As a device does, an attach that an activity's {@code USB_DEVICE_ATTACHED} filter and its
 * {@code usb-device} filter resource match is offered to that activity: the system's "Open … to
 * handle …?" dialog, answered by the {@code accept} policy (the default: the activity starts with
 * the attach intent and the app is granted the device), {@code reject}, or {@code ask} (a {@code
 * usb} event waits for {@code answer}). {@code UsbManager.requestPermission} is the permission
 * dialog, answered the same way, its {@code PendingIntent} sent with {@code
 * EXTRA_PERMISSION_GRANTED}.
 *
 * <p>A device attached with {@code storage} is a mass-storage device the phone mounts: a removable
 * volume ({@link RemovableVolumes}) backed by a host directory, announced with {@code
 * MEDIA_MOUNTED}; its detach ejects and unmounts it first ({@code MEDIA_EJECT}, {@code
 * MEDIA_UNMOUNTED}), and its documents stop opening.
 */
public final class UsbSim {

  private static UsbSim current;

  private final Application app;
  private final Protocol protocol;
  private final Navigator navigator;
  private final Map<String, Attached> attached = new LinkedHashMap<>();
  private final List<Request> pending = new ArrayList<>();
  private String policy = "accept";
  private int nextDevice = 2;
  private int nextRequest = 1;

  private static final class Attached {
    final UsbDevice device;
    final JSONObject spec;
    String volume;

    Attached(UsbDevice device, JSONObject spec) {
      this.device = device;
      this.spec = spec;
    }
  }

  private static final class Request {
    final int id;
    final String kind; // "open" (the attach dialog) or "permission"
    final UsbDevice device;
    final ActivityInfo handler;
    final PendingIntent reply;

    Request(int id, String kind, UsbDevice device, ActivityInfo handler, PendingIntent reply) {
      this.id = id;
      this.kind = kind;
      this.device = device;
      this.handler = handler;
      this.reply = reply;
    }
  }

  UsbSim(Application app, Protocol protocol, Navigator navigator) {
    this.app = app;
    this.protocol = protocol;
    this.navigator = navigator;
    current = this;
  }

  public static UsbSim current() {
    return current;
  }

  /**
   * The {@code usb} command: {@code op} {@code status} (the default), {@code attach} ({@code
   * vendorId}, {@code productId}, {@code manufacturer}?, {@code product}?, {@code serial}?, {@code
   * deviceClass}?, {@code permission}?, {@code storage}? {@code {label, dir?, uuid?}}), {@code
   * detach} ({@code device} (its name), or {@code vendorId} / {@code productId}; else the last
   * attached), or {@code request} ({@code policy}? {@code accept} / {@code reject} / {@code ask},
   * {@code answer}? {@code accept} / {@code reject}, {@code requestId}?).
   */
  JSONObject command(JSONObject c) throws JSONException, IOException {
    String op = c.optString("op", "status");
    switch (op) {
      case "status":
        break;
      case "attach":
        return attach(c);
      case "detach":
        return detach(c);
      case "request":
        if (c.has("policy")) {
          String p = c.getString("policy");
          if (!p.equals("accept") && !p.equals("reject") && !p.equals("ask")) {
            throw new IllegalArgumentException("policy is accept, reject or ask, not " + p);
          }
          policy = p;
          if (!p.equals("ask")) {
            for (Request r : new ArrayList<>(pending)) answer(r, p.equals("accept"));
          }
        }
        if (c.has("answer")) {
          Request target = null;
          for (Request r : pending) {
            if (!c.has("requestId") || c.getInt("requestId") == r.id) {
              target = r;
              break;
            }
          }
          if (target == null) throw new IllegalStateException("no USB request is waiting");
          answer(target, c.getString("answer").equals("accept"));
        }
        break;
      default:
        throw new IllegalArgumentException(
            "usb op is status, attach, detach or request, not " + op);
    }
    return state();
  }

  // ---------------------------------------------------------------------------------------------
  // Attach and detach

  private JSONObject attach(JSONObject c) throws JSONException, IOException {
    int vendorId = id(c.get("vendorId"));
    int productId = id(c.get("productId"));
    String name = String.format(Locale.ROOT, "/dev/bus/usb/001/%03d", nextDevice++);
    JSONObject storage = c.optJSONObject("storage");
    int deviceClass = c.optInt("deviceClass", 0);
    UsbDevice device =
        device(
            name,
            vendorId,
            productId,
            deviceClass,
            c.optString("manufacturer", null),
            c.optString("product", storage != null ? storage.optString("label", null) : null),
            c.optString("version", "1.00"),
            c.optString("serial", String.format(Locale.ROOT, "SIM%08X", name.hashCode())));
    usbManager().addOrUpdateUsbDevice(device, c.optBoolean("permission", false));
    Attached entry = new Attached(device, c);
    attached.put(name, entry);
    event("attached", device);
    navigator.broadcast(
        new Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device));
    offerToHandlers(device);
    if (storage != null) entry.volume = mount(entry, storage);
    return state();
  }

  private JSONObject detach(JSONObject c) throws JSONException {
    Attached entry = find(c);
    if (entry == null) throw new IllegalArgumentException("no USB device attached matches " + c);
    if (entry.volume != null) unmount(entry);
    attached.remove(entry.device.getDeviceName());
    pending.removeIf(r -> r.device == entry.device);
    usbManager().removeUsbDevice(entry.device);
    event("detached", entry.device);
    navigator.broadcast(
        new Intent(UsbManager.ACTION_USB_DEVICE_DETACHED)
            .putExtra(UsbManager.EXTRA_DEVICE, entry.device));
    return state();
  }

  private Attached find(JSONObject c) throws JSONException {
    if (c.has("device")) return attached.get(c.getString("device"));
    Attached match = null;
    for (Attached a : attached.values()) {
      if (c.has("vendorId") && a.device.getVendorId() != id(c.get("vendorId"))) continue;
      if (c.has("productId") && a.device.getProductId() != id(c.get("productId"))) continue;
      match = a;
    }
    return match;
  }

  /** A mass-storage device's volume: mounted, then announced, as vold does after the attach. */
  private String mount(Attached entry, JSONObject storage) throws IOException {
    String label = storage.optString("label", "USB drive");
    String uuid = storage.optString("uuid", RemovableVolumes.uuidFor(entry.device.getSerialNumber()));
    String dir = storage.optString("dir", null);
    File root =
        dir != null
            ? new File(dir)
            : new File(app.getCacheDir().getParentFile().getParentFile(), "usb/" + uuid);
    RemovableVolumes.Volume volume = RemovableVolumes.mount(uuid, label, root);
    mediaBroadcast(Intent.ACTION_MEDIA_MOUNTED, volume.dir, false);
    protocol.event(
        "storage",
        new Protocol.Json()
            .put("state", "mounted")
            .put("uuid", volume.uuid)
            .put("label", volume.label)
            .put("dir", volume.dir.getAbsolutePath())
            .put("device", entry.device.getDeviceName())
            .object());
    return volume.uuid;
  }

  /** Unplugged: the system ejects the volume and it is unmounted, then gone. */
  private void unmount(Attached entry) {
    RemovableVolumes.Volume volume = RemovableVolumes.byUuid(entry.volume);
    if (volume == null) return;
    mediaBroadcast(Intent.ACTION_MEDIA_EJECT, volume.dir, false);
    RemovableVolumes.unmount(volume.uuid);
    mediaBroadcast(Intent.ACTION_MEDIA_UNMOUNTED, volume.dir, false);
    protocol.event(
        "storage",
        new Protocol.Json()
            .put("state", "unmounted")
            .put("uuid", volume.uuid)
            .put("label", volume.label)
            .put("device", entry.device.getDeviceName())
            .object());
    entry.volume = null;
  }

  private void mediaBroadcast(String action, File dir, boolean readOnly) {
    Intent intent = new Intent(action, Uri.fromFile(dir));
    if (action.equals(Intent.ACTION_MEDIA_MOUNTED)) intent.putExtra("read-only", readOnly);
    navigator.broadcast(intent);
  }

  // ---------------------------------------------------------------------------------------------
  // The attach dialog and the permission dialog

  /**
   * The activities whose {@code USB_DEVICE_ATTACHED} filter and {@code usb-device} filter resource
   * match [device]; the system offers the attach to the first ("Open … to handle …?").
   */
  private void offerToHandlers(UsbDevice device) {
    List<ActivityInfo> handlers = handlers(device);
    if (handlers.isEmpty()) return;
    Request request = new Request(nextRequest++, "open", device, handlers.get(0), null);
    announce(request);
    if (policy.equals("ask")) {
      pending.add(request);
    } else {
      answer(request, policy.equals("accept"));
    }
  }

  /** From {@code SimulatorShadowUsbManager}: the app asked for permission to use [device]. */
  public void requestPermission(UsbDevice device, PendingIntent reply) {
    Request request = new Request(nextRequest++, "permission", device, null, reply);
    if (usbManager().hasPermissionForPackage(device, app.getPackageName())) {
      // Already granted: a device answers at once, without a dialog.
      send(request, true);
      return;
    }
    announce(request);
    if (policy.equals("ask")) {
      pending.add(request);
    } else {
      answer(request, policy.equals("accept"));
    }
  }

  private void announce(Request request) {
    protocol.event(
        "usb",
        describe(request.device)
            .put("state", "waiting")
            .put("request", request.kind)
            .put("requestId", request.id)
            .put("activity", request.handler == null ? null : request.handler.name)
            .put("policy", policy)
            .object());
  }

  private void answer(Request request, boolean accepted) {
    pending.remove(request);
    if (accepted) usbManager().addOrUpdateUsbDevice(request.device, true);
    if (request.kind.equals("open")) {
      if (accepted) {
        navigator.startActivity(
            new Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                .setClassName(request.handler.packageName, request.handler.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(UsbManager.EXTRA_DEVICE, request.device),
            -1);
      }
    } else {
      send(request, accepted);
    }
    protocol.event(
        "usb",
        describe(request.device)
            .put("state", "answered")
            .put("request", request.kind)
            .put("requestId", request.id)
            .put("answer", accepted ? "accept" : "reject")
            .object());
  }

  private void send(Request request, boolean granted) {
    if (request.reply == null) return;
    try {
      request.reply.send(
          app,
          0,
          new Intent()
              .putExtra(UsbManager.EXTRA_DEVICE, request.device)
              .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, granted));
    } catch (PendingIntent.CanceledException e) {
      // The app cancelled its PendingIntent: nobody to tell.
    }
  }

  private List<ActivityInfo> handlers(UsbDevice device) {
    List<ActivityInfo> out = new ArrayList<>();
    Intent probe =
        new Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).setPackage(app.getPackageName());
    List<ResolveInfo> found =
        app.getPackageManager().queryIntentActivities(probe, PackageManager.GET_META_DATA);
    for (ResolveInfo info : found) {
      ActivityInfo activity = info.activityInfo;
      if (activity == null) continue;
      if (matchesFilter(activity, device)) out.add(activity);
    }
    return out;
  }

  /**
   * Whether [activity]'s {@code android.hardware.usb.action.USB_DEVICE_ATTACHED} meta-data filter
   * matches [device], as {@code UsbProfileGroupSettingsManager} reads it: any {@code usb-device}
   * whose given attributes (vendor-id, product-id, class, subclass, protocol, manufacturer-name,
   * product-name, serial-number) all match. No filter resource matches nothing.
   */
  private boolean matchesFilter(ActivityInfo activity, UsbDevice device) {
    android.os.Bundle meta = activity.metaData;
    if (meta == null) {
      try {
        meta =
            app.getPackageManager()
                .getActivityInfo(
                    new android.content.ComponentName(activity.packageName, activity.name),
                    PackageManager.GET_META_DATA)
                .metaData;
      } catch (PackageManager.NameNotFoundException e) {
        return false;
      }
    }
    if (meta == null) return false;
    int resource = meta.getInt(UsbManager.ACTION_USB_DEVICE_ATTACHED, 0);
    if (resource == 0) return false;
    try (XmlResourceParser parser = app.getResources().getXml(resource)) {
      for (int type = parser.next(); type != XmlResourceParser.END_DOCUMENT; type = parser.next()) {
        if (type != XmlResourceParser.START_TAG || !parser.getName().equals("usb-device")) continue;
        Map<String, String> attributes = new LinkedHashMap<>();
        for (int i = 0; i < parser.getAttributeCount(); i++) {
          attributes.put(parser.getAttributeName(i), parser.getAttributeValue(i));
        }
        int[][] classes = new int[1 + device.getInterfaceCount()][];
        classes[0] =
            new int[] {device.getDeviceClass(), device.getDeviceSubclass(), device.getDeviceProtocol()};
        for (int i = 0; i < device.getInterfaceCount(); i++) {
          android.hardware.usb.UsbInterface intf = device.getInterface(i);
          classes[i + 1] =
              new int[] {
                intf.getInterfaceClass(), intf.getInterfaceSubclass(), intf.getInterfaceProtocol()
              };
        }
        if (UsbFilters.matches(
            attributes,
            device.getVendorId(),
            device.getProductId(),
            classes,
            device.getManufacturerName(),
            device.getProductName(),
            device.getSerialNumber())) {
          return true;
        }
      }
    } catch (Exception e) {
      System.err.println("usb: cannot read " + activity.name + "'s device filter: " + e);
    }
    return false;
  }

  // ---------------------------------------------------------------------------------------------

  JSONObject state() {
    JSONArray devices = new JSONArray();
    for (Attached a : attached.values()) {
      devices.put(
          describe(a.device)
              .put("permission", usbManager().hasPermissionForPackage(a.device, app.getPackageName()))
              .put("volume", a.volume)
              .object());
    }
    JSONArray volumes = new JSONArray();
    for (RemovableVolumes.Volume v : RemovableVolumes.mounted()) {
      volumes.put(
          new Protocol.Json()
              .put("uuid", v.uuid)
              .put("label", v.label)
              .put("dir", v.dir.getAbsolutePath())
              .object());
    }
    JSONArray requests = new JSONArray();
    for (Request r : pending) {
      requests.put(
          describe(r.device).put("requestId", r.id).put("request", r.kind).object());
    }
    return new Protocol.Json()
        .put("devices", devices)
        .put("volumes", volumes)
        .put("policy", policy)
        .put("pendingRequests", requests)
        .object();
  }

  private void event(String state, UsbDevice device) {
    protocol.event("usb", describe(device).put("state", state).object());
  }

  private static Protocol.Json describe(UsbDevice device) {
    return new Protocol.Json()
        .put("device", device.getDeviceName())
        .put("vendorId", hex(device.getVendorId()))
        .put("productId", hex(device.getProductId()))
        .put("manufacturer", device.getManufacturerName())
        .put("product", device.getProductName());
  }

  private static String hex(int id) {
    return String.format(Locale.ROOT, "%04X", id);
  }

  /** A vendor or product id: a number, or a hex string ({@code "05E3"}, {@code "0x05e3"}). */
  static int id(Object value) {
    if (value instanceof Number) return ((Number) value).intValue();
    String s = String.valueOf(value).trim();
    if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
    return Integer.parseInt(s, 16);
  }

  private ShadowUsbManager usbManager() {
    return Shadow.extract(app.getSystemService(UsbManager.class));
  }

  /**
   * A {@code UsbDevice} as the host service builds one, its fields set directly: the hidden
   * builder's constructor changes between API levels. One configuration with one interface of
   * [deviceClass] (mass storage, 8, for a drive), so {@code getInterface(0)} answers.
   */
  private static UsbDevice device(
      String name,
      int vendorId,
      int productId,
      int deviceClass,
      String manufacturer,
      String product,
      String version,
      String serial) {
    UsbDevice device = ReflectionHelpers.callConstructor(UsbDevice.class);
    setField(device, "mName", name);
    setField(device, "mVendorId", vendorId);
    setField(device, "mProductId", productId);
    setField(device, "mClass", deviceClass);
    setField(device, "mSubclass", 0);
    setField(device, "mProtocol", 0);
    setField(device, "mManufacturerName", manufacturer);
    setField(device, "mProductName", product);
    setField(device, "mVersion", version);
    setField(device, "mSerialNumberReader", serialReader(serial));
    setField(device, "mConfigurations", configurations(deviceClass == 0 ? 8 : deviceClass));
    return device;
  }

  private static Parcelable[] configurations(int interfaceClass) {
    try {
      Class<?> configurationType = android.hardware.usb.UsbConfiguration.class;
      Object configuration =
          ReflectionHelpers.callConstructor(
              configurationType,
              ClassParameter.from(int.class, 1),
              ClassParameter.from(String.class, null),
              ClassParameter.from(int.class, 0x80),
              ClassParameter.from(int.class, 250));
      Object usbInterface =
          ReflectionHelpers.callConstructor(
              android.hardware.usb.UsbInterface.class,
              ClassParameter.from(int.class, 0),
              ClassParameter.from(int.class, 0),
              ClassParameter.from(String.class, null),
              ClassParameter.from(int.class, interfaceClass),
              ClassParameter.from(int.class, interfaceClass == 8 ? 6 : 0),
              ClassParameter.from(int.class, interfaceClass == 8 ? 0x50 : 0));
      ReflectionHelpers.setField(
          usbInterface, "mEndpoints", new Parcelable[0]);
      ReflectionHelpers.callInstanceMethod(
          configuration,
          "setInterfaces",
          ClassParameter.from(Parcelable[].class, new Parcelable[] {(Parcelable) usbInterface}));
      android.hardware.usb.UsbConfiguration[] array = {
        (android.hardware.usb.UsbConfiguration) configuration
      };
      return array;
    } catch (RuntimeException e) {
      return new android.hardware.usb.UsbConfiguration[0];
    }
  }

  /** {@code IUsbSerialReader}: the serial number, readable once permission is granted. */
  private static Object serialReader(String serial) {
    try {
      Class<?> type =
          Class.forName(
              "android.hardware.usb.IUsbSerialReader", false, UsbDevice.class.getClassLoader());
      android.os.Binder binder = new android.os.Binder();
      return Proxy.newProxyInstance(
          type.getClassLoader(),
          new Class<?>[] {type},
          (proxy, method, args) -> {
            switch (method.getName()) {
              case "getSerial":
                return serial;
              case "asBinder":
                return binder;
              case "hashCode":
                return System.identityHashCode(proxy);
              case "equals":
                return proxy == args[0];
              default:
                return null;
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private static void setField(Object target, String name, Object value) {
    try {
      ReflectionHelpers.setField(target, name, value);
    } catch (RuntimeException e) {
      // Not on this API level.
    }
  }
}

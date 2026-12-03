package ee.schimke.composeai.simulator.gms.home;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.Navigator;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Stateful simulation engine for Google Play services Home / Matter commissioning ({@code
 * com.google.android.gms.home.matter}) and Thread Network ({@code
 * com.google.android.gms.threadnetwork}).
 *
 * <p>Controlled via the simulator {@code home} (or {@code gmsHome}) command to manage virtual
 * Matter devices, commissioning outcomes, and Thread operational dataset credentials.
 */
public final class GmsHome {

  public static final int PREFERRED_CREDENTIALS_NOT_FOUND = -1;
  public static final int PREFERRED_CREDENTIALS_NOT_MATCHED = 0;
  public static final int PREFERRED_CREDENTIALS_MATCHED = 1;

  public static final String ACTION_COMMISSION_DEVICE =
      "ee.schimke.composeai.simulator.gms.home.COMMISSION_DEVICE";
  public static final String ACTION_SHARE_DEVICE =
      "ee.schimke.composeai.simulator.gms.home.SHARE_DEVICE";
  public static final String ACTION_THREAD_PREFERRED_CREDENTIALS =
      "ee.schimke.composeai.simulator.gms.home.THREAD_PREFERRED_CREDENTIALS";

  public static final String EXTRA_DEVICE_ID = "sim_matter_device_id";
  public static final String EXTRA_DEVICE_NAME = "sim_matter_device_name";
  public static final String EXTRA_VENDOR_ID = "sim_matter_vendor_id";
  public static final String EXTRA_PRODUCT_ID = "sim_matter_product_id";
  public static final String EXTRA_ROOM_NAME = "sim_matter_room_name";
  public static final String EXTRA_TOKEN = "sim_matter_token";
  public static final String EXTRA_THREAD_DATASET = "sim_thread_dataset";

  private static final String COMMISSIONING_CLIENT =
      "com.google.android.gms.home.matter.commissioning.CommissioningClient";
  private static final String COMMISSIONING_RESULT =
      "com.google.android.gms.home.matter.commissioning.CommissioningResult";
  private static final String DEVICE_DESCRIPTOR =
      "com.google.android.gms.home.matter.common.DeviceDescriptor";
  private static final String THREAD_NETWORK_CLIENT =
      "com.google.android.gms.threadnetwork.ThreadNetworkClient";
  private static final String THREAD_INTENT_SENDER_RESULT =
      "com.google.android.gms.threadnetwork.IntentSenderResult";
  private static final String THREAD_NETWORK_CREDENTIALS =
      "com.google.android.gms.threadnetwork.ThreadNetworkCredentials";

  static {
    PlayServices.registerSimulatedApi(GmsHome::isHomeClient);
  }

  static boolean isHomeClient(Object api) {
    if (api == null) return false;
    String cls = api.getClass().getName();
    if (COMMISSIONING_CLIENT.equals(cls) || THREAD_NETWORK_CLIENT.equals(cls)) return true;
    for (Class<?> iface : api.getClass().getInterfaces()) {
      String name = iface.getName();
      if (COMMISSIONING_CLIENT.equals(name) || THREAD_NETWORK_CLIENT.equals(name)) return true;
    }
    return false;
  }

  /** Virtual Matter device tracked by the simulator. */
  public static final class MatterDevice {
    public final String deviceId;
    public final String deviceName;
    public final int vendorId;
    public final int productId;
    public final String roomName;
    public final boolean onOff;
    public final String token;

    public MatterDevice(
        String deviceId,
        String deviceName,
        int vendorId,
        int productId,
        String roomName,
        boolean onOff,
        String token) {
      this.deviceId = deviceId;
      this.deviceName = deviceName;
      this.vendorId = vendorId;
      this.productId = productId;
      this.roomName = roomName;
      this.onOff = onOff;
      this.token = token;
    }

    JSONObject toJson() throws JSONException {
      return new JSONObject()
          .put("deviceId", deviceId)
          .put("deviceName", deviceName)
          .put("vendorId", vendorId)
          .put("productId", productId)
          .put("roomName", roomName)
          .put("onOff", onOff)
          .put("token", token);
    }
  }

  /** Stored Thread operational dataset associated with a border agent ID. */
  public static final class ThreadCredential {
    public final String borderAgentIdHex;
    public final byte[] dataset;
    public final String networkName;

    public ThreadCredential(String borderAgentIdHex, byte[] dataset, String networkName) {
      this.borderAgentIdHex = borderAgentIdHex;
      this.dataset = dataset.clone();
      this.networkName = networkName;
    }

    public byte[] datasetCopy() {
      return dataset.clone();
    }
  }

  private static volatile GmsHome active;

  private final Application app;
  private final Executor main;
  private volatile Navigator navigator;

  private final Object lock = new Object();
  private final Map<String, MatterDevice> devices = new LinkedHashMap<>();
  private final Map<String, ThreadCredential> threadCredentials = new LinkedHashMap<>();
  private final AtomicInteger deviceSeq = new AtomicInteger(1);
  private final AtomicInteger pendingIntentSeq = new AtomicInteger(1);

  private volatile String commissionOutcome = "ok"; // ok, canceled, error
  private volatile MatterDevice lastCommissionedDevice;
  private volatile int shareCount;
  private byte[] preferredThreadDataset;

  private GmsHome(Application app, Executor main) {
    this.app = app;
    this.main = main;
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("gmsHome");

  public static GmsHome install(Application app) {
    return install(app, (Navigator) null);
  }

  /**
   * Installs {@link GmsHome} and registers a {@link Navigator.SystemUi} handler so launching an
   * {@link IntentSender} returned by Matter commissioning, device sharing, or Thread preferred
   * credentials delivers a synthetic activity result back to the caller.
   */
  public static GmsHome install(Application app, Navigator navigator) {
    GmsHome engine = installEngine(app);
    if (navigator != null && engine.navigator != navigator) {
      engine.navigator = navigator;
      navigator.addSystemUi(
          (intent, requestCode, requester) ->
              engine.handleSystemUi(intent, requestCode, requester, navigator::deliverResult));
    }
    return engine;
  }

  /** Installs {@link GmsHome} and registers its system-UI handler through {@code context}. */
  public static GmsHome install(
      Application app, ee.schimke.composeai.simulator.plugin.PluginSessionContext context) {
    GmsHome engine = installEngine(app);
    if (context != null) {
      context.addSystemUiHandler(
          (intent, requestCode, requester) ->
              engine.handleSystemUi(
                  intent, requestCode, requester, context::deliverActivityResult));
    }
    return engine;
  }

  private static GmsHome installEngine(Application app) {
    GmsHome existing = active;
    if (existing != null && existing.app == app) return existing;
    Handler handler = new Handler(Looper.getMainLooper());
    GmsHome engine = new GmsHome(app, handler::post);
    active = engine;
    return engine;
  }

  @FunctionalInterface
  private interface ResultDeliverer {
    void deliver(Activity requester, int requestCode, int resultCode, Intent data);
  }

  private boolean handleSystemUi(
      Intent intent, int requestCode, Activity requester, ResultDeliverer deliverer) {
    if (intent == null) return false;
    String action = intent.getAction();
    if (!ACTION_COMMISSION_DEVICE.equals(action)
        && !ACTION_SHARE_DEVICE.equals(action)
        && !ACTION_THREAD_PREFERRED_CREDENTIALS.equals(action)) {
      return false;
    }
    if (requester != null) {
      int resultCode =
          "canceled".equals(commissionOutcome) ? Activity.RESULT_CANCELED : Activity.RESULT_OK;
      Intent resultData = new Intent(intent);
      deliverer.deliver(requester, requestCode, resultCode, resultData);
    }
    return true;
  }

  static GmsHome installForTest(Executor main) {
    GmsHome engine = new GmsHome(null, main);
    active = engine;
    return engine;
  }

  public static GmsHome current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static GmsHome getOrCreate() {
    GmsHome cur = active;
    if (cur != null) return cur;
    GmsHome created = new GmsHome(null, defaultMainExecutor());
    active = created;
    return created;
  }

  private static Executor defaultMainExecutor() {
    try {
      Looper mainLooper = Looper.getMainLooper();
      if (mainLooper != null) {
        Handler h = new Handler(mainLooper);
        return h::post;
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    return Runnable::run;
  }

  /**
   * Returns {@code true} when a {@code home} control command carries Matter/Thread control fields
   * rather than the bare launcher/watchface navigation {@code home} command.
   */
  public static boolean isHomeControlPayload(JSONObject c) {
    return GmsHomePlugin.isHomeControlPayload(c);
  }

  public String commissionOutcome() {
    return commissionOutcome;
  }

  /** The app has asked Home for a commissioning or Thread network client. */
  private volatile boolean used;

  /** Whether the app has used Google Home this session: its control panel's "in use". */
  public boolean inUse() {
    return used;
  }

  public int shareCount() {
    return shareCount;
  }

  public List<MatterDevice> devicesSnapshot() {
    synchronized (lock) {
      return new ArrayList<>(devices.values());
    }
  }

  public Map<String, ThreadCredential> threadCredentialsSnapshot() {
    synchronized (lock) {
      return new LinkedHashMap<>(threadCredentials);
    }
  }

  public byte[] preferredThreadDatasetCopy() {
    synchronized (lock) {
      return preferredThreadDataset == null ? null : preferredThreadDataset.clone();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Matter Commissioning
  // ---------------------------------------------------------------------------------------------

  /** Creates a simulated {@code CommissioningClient} proxy for the app's class loader. */
  public Object createCommissioningClient(ClassLoader loader) {
    used = true;
    try {
      Class<?> iface = Class.forName(COMMISSIONING_CLIENT, false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = args == null ? new Object[0] : args;
            switch (name) {
              case "toString":
                return "SimulatedCommissioningClient";
              case "hashCode":
                return System.identityHashCode(p);
              case "equals":
                return safeArgs.length == 1 && p == safeArgs[0];
              case "commissionDevice":
                return handleCommissionDevice(loader, safeArgs.length > 0 ? safeArgs[0] : null);
              case "shareDevice":
                return handleShareDevice(loader, safeArgs.length > 0 ? safeArgs[0] : null);
              default:
                return defaultReturn(method.getReturnType(), loader);
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  Object handleCommissionDevice(ClassLoader loader, Object request) {
    Exception psErr = GmsHomeTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsHomeTasks.deferredFailure(loader, main, psErr);
    }
    switch (commissionOutcome) {
      case "canceled":
        return GmsHomeTasks.deferredFailure(
            loader,
            main,
            GmsHomeTasks.apiException(
                loader, GmsHomeTasks.STATUS_CANCELED, "Matter commissioning canceled"));
      case "error":
        return GmsHomeTasks.deferredFailure(
            loader,
            main,
            GmsHomeTasks.apiException(
                loader, GmsHomeTasks.STATUS_ERROR, "Matter commissioning error"));
      default:
        MatterDevice device = recordCommissionedDevice(request);
        IntentSender sender = buildCommissionIntentSender(device);
        return GmsHomeTasks.deferredResult(loader, main, sender);
    }
  }

  Object handleShareDevice(ClassLoader loader, Object request) {
    Exception psErr = GmsHomeTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsHomeTasks.deferredFailure(loader, main, psErr);
    }
    switch (commissionOutcome) {
      case "canceled":
        return GmsHomeTasks.deferredFailure(
            loader,
            main,
            GmsHomeTasks.apiException(
                loader, GmsHomeTasks.STATUS_CANCELED, "Matter device sharing canceled"));
      case "error":
        return GmsHomeTasks.deferredFailure(
            loader,
            main,
            GmsHomeTasks.apiException(
                loader, GmsHomeTasks.STATUS_ERROR, "Matter device sharing error"));
      default:
        shareCount++;
        IntentSender sender = buildActionIntentSender(ACTION_SHARE_DEVICE, null);
        return GmsHomeTasks.deferredResult(loader, main, sender);
    }
  }

  private MatterDevice recordCommissionedDevice(Object request) {
    int seq = deviceSeq.getAndIncrement();
    String deviceId = "matter-device-" + seq;
    String deviceName = invokeString(request, "getDeviceNameHint");
    if (deviceName == null || deviceName.isEmpty()) {
      deviceName = "Matter Device " + seq;
    }
    int vendorId = 0xFFF1;
    int productId = 0x8000;
    Object deviceInfo = invokeObject(request, "getDeviceInfo");
    if (deviceInfo != null) {
      Integer v = invokeInt(deviceInfo, "getVendorId");
      Integer p = invokeInt(deviceInfo, "getProductId");
      if (v != null && v != 0) vendorId = v;
      if (p != null && p != 0) productId = p;
    }
    String token = "sim-matter-token-" + seq;
    MatterDevice device =
        new MatterDevice(deviceId, deviceName, vendorId, productId, "Living Room", false, token);
    synchronized (lock) {
      devices.put(deviceId, device);
      lastCommissionedDevice = device;
    }
    return device;
  }

  private IntentSender buildCommissionIntentSender(MatterDevice device) {
    if (app == null) return null;
    try {
      Intent intent = new Intent(ACTION_COMMISSION_DEVICE);
      intent.putExtra(EXTRA_DEVICE_ID, device.deviceId);
      intent.putExtra(EXTRA_DEVICE_NAME, device.deviceName);
      intent.putExtra(EXTRA_VENDOR_ID, device.vendorId);
      intent.putExtra(EXTRA_PRODUCT_ID, device.productId);
      intent.putExtra(EXTRA_ROOM_NAME, device.roomName);
      intent.putExtra(EXTRA_TOKEN, device.token);
      PendingIntent pi =
          PendingIntent.getActivity(
              app,
              pendingIntentSeq.getAndIncrement(),
              intent,
              PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
      return pi != null ? pi.getIntentSender() : null;
    } catch (RuntimeException | LinkageError ignored) {
      return null;
    }
  }

  private IntentSender buildActionIntentSender(String action, byte[] threadDataset) {
    if (app == null) return null;
    try {
      Intent intent = new Intent(action);
      if (threadDataset != null) {
        intent.putExtra(EXTRA_THREAD_DATASET, threadDataset);
      }
      PendingIntent pi =
          PendingIntent.getActivity(
              app,
              pendingIntentSeq.getAndIncrement(),
              intent,
              PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
      return pi != null ? pi.getIntentSender() : null;
    } catch (RuntimeException | LinkageError ignored) {
      return null;
    }
  }

  /**
   * Builds a {@code CommissioningResult} from a simulated activity result ({@code
   * CommissioningResult.fromIntentSenderResult(int, Intent)}).
   */
  public Object fromIntentSenderResult(ClassLoader loader, int resultCode, Intent data)
      throws Exception {
    Exception psErr = GmsHomeTasks.playServicesError(loader);
    if (psErr != null) {
      throw psErr;
    }
    if (resultCode != Activity.RESULT_OK) {
      int code =
          "error".equals(commissionOutcome)
              ? GmsHomeTasks.STATUS_ERROR
              : GmsHomeTasks.STATUS_CANCELED;
      throw GmsHomeTasks.apiException(
          loader, code, "Matter commissioning failed with resultCode=" + resultCode);
    }

    MatterDevice fallback = lastCommissionedDevice;
    if (fallback == null) {
      synchronized (lock) {
        for (MatterDevice d : devices.values()) {
          fallback = d;
        }
      }
    }

    String deviceName = fallback != null ? fallback.deviceName : "Matter Device";
    int vendorId = fallback != null ? fallback.vendorId : 0xFFF1;
    int productId = fallback != null ? fallback.productId : 0x8000;
    String roomName = fallback != null ? fallback.roomName : "Living Room";
    String token = fallback != null ? fallback.token : "sim-matter-token";

    if (data != null) {
      try {
        String extraName = data.getStringExtra(EXTRA_DEVICE_NAME);
        if (extraName != null && !extraName.isEmpty()) deviceName = extraName;
        int extraVendor = data.getIntExtra(EXTRA_VENDOR_ID, -1);
        if (extraVendor >= 0) vendorId = extraVendor;
        int extraProduct = data.getIntExtra(EXTRA_PRODUCT_ID, -1);
        if (extraProduct >= 0) productId = extraProduct;
        String extraRoom = data.getStringExtra(EXTRA_ROOM_NAME);
        if (extraRoom != null) roomName = extraRoom;
        String extraToken = data.getStringExtra(EXTRA_TOKEN);
        if (extraToken != null) token = extraToken;
      } catch (RuntimeException | LinkageError ignored) {
      }
    }

    Object result = buildCommissioningResult(loader, vendorId, productId, deviceName, roomName, token);
    if (result == null) {
      throw GmsHomeTasks.apiException(
          loader, GmsHomeTasks.STATUS_ERROR, "Unable to construct CommissioningResult");
    }
    return result;
  }

  private static Object buildCommissioningResult(
      ClassLoader loader,
      int vendorId,
      int productId,
      String deviceName,
      String roomName,
      String token) {
    try {
      Object descriptor = buildDeviceDescriptor(loader, vendorId, productId);
      Class<?> resultCls = Class.forName(COMMISSIONING_RESULT, false, loader);

      // Try CommissioningResult.builder() pattern (standard in play-services-home).
      try {
        Method builderMethod = resultCls.getMethod("builder");
        Object builder = builderMethod.invoke(null);
        Class<?> bCls = builder.getClass();
        invokeOptional(bCls, builder, "setDeviceName", String.class, deviceName);
        invokeOptional(bCls, builder, "setRoomName", String.class, roomName);
        invokeOptional(bCls, builder, "setToken", String.class, token);
        if (descriptor != null) {
          invokeOptional(
              bCls, builder, "setCommissionedDeviceDescriptor", descriptor.getClass(), descriptor);
        }
        return bCls.getMethod("build").invoke(builder);
      } catch (NoSuchMethodException ignored) {
      }

      // Fallback: try direct constructors.
      for (Constructor<?> ctor : resultCls.getDeclaredConstructors()) {
        Class<?>[] params = ctor.getParameterTypes();
        if (params.length == 4
            && descriptor != null
            && params[0].isAssignableFrom(descriptor.getClass())
            && params[1] == String.class
            && params[2] == String.class
            && params[3] == String.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(descriptor, deviceName, roomName, token);
        }
        if (params.length == 3
            && descriptor != null
            && params[0].isAssignableFrom(descriptor.getClass())
            && params[1] == String.class
            && params[2] == String.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(descriptor, deviceName, roomName);
        }
      }
    } catch (ReflectiveOperationException ignored) {
    }
    return null;
  }

  private static Object buildDeviceDescriptor(ClassLoader loader, int vendorId, int productId) {
    try {
      Class<?> descCls = Class.forName(DEVICE_DESCRIPTOR, false, loader);
      try {
        Object builder = descCls.getMethod("builder").invoke(null);
        Class<?> bCls = builder.getClass();
        invokeOptional(bCls, builder, "setVendorId", int.class, vendorId);
        invokeOptional(bCls, builder, "setProductId", int.class, productId);
        return bCls.getMethod("build").invoke(builder);
      } catch (NoSuchMethodException ignored) {
      }
      try {
        Constructor<?> ctor = descCls.getDeclaredConstructor(int.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(vendorId, productId);
      } catch (NoSuchMethodException ignored) {
      }
    } catch (ReflectiveOperationException ignored) {
    }
    return null;
  }

  // ---------------------------------------------------------------------------------------------
  // Thread Network
  // ---------------------------------------------------------------------------------------------

  /** Creates a simulated {@code ThreadNetworkClient} proxy for the app's class loader. */
  public Object createThreadNetworkClient(ClassLoader loader) {
    used = true;
    try {
      Class<?> iface = Class.forName(THREAD_NETWORK_CLIENT, false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = args == null ? new Object[0] : args;
            switch (name) {
              case "toString":
                return "SimulatedThreadNetworkClient";
              case "hashCode":
                return System.identityHashCode(p);
              case "equals":
                return safeArgs.length == 1 && p == safeArgs[0];
              case "getPreferredCredentials":
                return handleGetPreferredCredentials(loader);
              case "addCredentials":
                return handleAddCredentials(
                    loader,
                    safeArgs.length > 0 ? safeArgs[0] : null,
                    safeArgs.length > 1 ? safeArgs[1] : null);
              case "removeCredentials":
                return handleRemoveCredentials(loader, safeArgs.length > 0 ? safeArgs[0] : null);
              case "isPreferredCredentials":
                return handleIsPreferredCredentials(
                    loader, safeArgs.length > 0 ? safeArgs[0] : null);
              case "getAllCredentials":
                return handleGetAllCredentials(loader);
              default:
                return defaultReturn(method.getReturnType(), loader);
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  Object handleGetPreferredCredentials(ClassLoader loader) {
    Exception psErr = GmsHomeTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsHomeTasks.deferredFailure(loader, main, psErr);
    }
    byte[] preferred = preferredThreadDatasetCopy();
    IntentSender sender =
        preferred != null
            ? buildActionIntentSender(ACTION_THREAD_PREFERRED_CREDENTIALS, preferred)
            : null;
    Object result = buildThreadIntentSenderResult(loader, sender);
    return GmsHomeTasks.deferredResult(loader, main, result);
  }

  Object handleAddCredentials(ClassLoader loader, Object borderAgent, Object credentials) {
    Exception psErr = GmsHomeTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsHomeTasks.deferredFailure(loader, main, psErr);
    }
    byte[] agentId = invokeBytes(borderAgent, "getId");
    byte[] dataset = invokeBytes(credentials, "getActiveOperationalDataset");
    if (agentId == null || dataset == null) {
      return GmsHomeTasks.deferredFailure(
          loader,
          main,
          GmsHomeTasks.apiException(
              loader,
              GmsHomeTasks.STATUS_DEVELOPER_ERROR,
              "Invalid ThreadBorderAgent or ThreadNetworkCredentials"));
    }
    String networkName = invokeString(credentials, "getNetworkName");
    if (networkName == null || networkName.isEmpty()) {
      networkName = "SimulatedThread";
    }
    String key = toHex(agentId);
    synchronized (lock) {
      threadCredentials.put(key, new ThreadCredential(key, dataset, networkName));
      if (preferredThreadDataset == null) {
        preferredThreadDataset = dataset.clone();
      }
    }
    return GmsHomeTasks.deferredResult(loader, main, null);
  }

  Object handleRemoveCredentials(ClassLoader loader, Object borderAgent) {
    Exception psErr = GmsHomeTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsHomeTasks.deferredFailure(loader, main, psErr);
    }
    byte[] agentId = invokeBytes(borderAgent, "getId");
    if (agentId == null) {
      return GmsHomeTasks.deferredFailure(
          loader,
          main,
          GmsHomeTasks.apiException(
              loader, GmsHomeTasks.STATUS_DEVELOPER_ERROR, "Invalid ThreadBorderAgent"));
    }
    String key = toHex(agentId);
    synchronized (lock) {
      // Removing a border agent deletes its stored entry while keeping preferred credentials
      // intact, matching the Play services Thread credential lifecycle.
      threadCredentials.remove(key);
    }
    return GmsHomeTasks.deferredResult(loader, main, null);
  }

  Object handleIsPreferredCredentials(ClassLoader loader, Object credentials) {
    Exception psErr = GmsHomeTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsHomeTasks.deferredFailure(loader, main, psErr);
    }
    byte[] dataset = invokeBytes(credentials, "getActiveOperationalDataset");
    int result;
    synchronized (lock) {
      if (preferredThreadDataset == null) {
        result = PREFERRED_CREDENTIALS_NOT_FOUND;
      } else if (dataset != null && Arrays.equals(preferredThreadDataset, dataset)) {
        result = PREFERRED_CREDENTIALS_MATCHED;
      } else {
        result = PREFERRED_CREDENTIALS_NOT_MATCHED;
      }
    }
    return GmsHomeTasks.deferredResult(loader, main, result);
  }

  /**
   * Builds a {@code ThreadNetworkCredentials} instance from a simulated preferred-credentials
   * activity result ({@code ThreadNetworkCredentials.fromIntentSenderResultData(Intent)}).
   */
  public Object fromThreadIntentSenderResultData(ClassLoader loader, Intent data) {
    if (data == null) {
      throw new IllegalArgumentException("Intent data must not be null");
    }
    byte[] dataset = data.getByteArrayExtra(EXTRA_THREAD_DATASET);
    if (dataset == null || dataset.length == 0) {
      throw new IllegalArgumentException("Intent does not contain Thread network credentials");
    }
    try {
      Class<?> credCls = Class.forName(THREAD_NETWORK_CREDENTIALS, false, loader);
      Method factory = credCls.getMethod("fromActiveOperationalDataset", byte[].class);
      Object cred = factory.invoke(null, (Object) dataset);
      if (cred != null) {
        return cred;
      }
    } catch (java.lang.reflect.InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof IllegalArgumentException) {
        throw (IllegalArgumentException) cause;
      }
      throw new IllegalArgumentException(
          "Invalid Thread operational dataset in intent result", cause);
    } catch (ReflectiveOperationException e) {
      throw new IllegalArgumentException(
          "Unable to construct ThreadNetworkCredentials from intent result", e);
    }
    throw new IllegalArgumentException(
        "Unable to construct ThreadNetworkCredentials from intent result");
  }

  Object handleGetAllCredentials(ClassLoader loader) {
    Exception psErr = GmsHomeTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsHomeTasks.deferredFailure(loader, main, psErr);
    }
    List<Object> out = new ArrayList<>();
    List<ThreadCredential> snapshot;
    synchronized (lock) {
      snapshot = new ArrayList<>(threadCredentials.values());
    }
    try {
      Class<?> credCls = Class.forName(THREAD_NETWORK_CREDENTIALS, false, loader);
      Method factory = credCls.getMethod("fromActiveOperationalDataset", byte[].class);
      for (ThreadCredential entry : snapshot) {
        Object cred = factory.invoke(null, (Object) entry.datasetCopy());
        if (cred != null) out.add(cred);
      }
    } catch (ReflectiveOperationException ignored) {
    }
    return GmsHomeTasks.deferredResult(loader, main, out);
  }

  private static Object buildThreadIntentSenderResult(ClassLoader loader, IntentSender sender) {
    try {
      Class<?> cls = Class.forName(THREAD_INTENT_SENDER_RESULT, false, loader);
      Constructor<?> ctor = cls.getDeclaredConstructor(IntentSender.class);
      ctor.setAccessible(true);
      return ctor.newInstance(sender);
    } catch (ReflectiveOperationException ignored) {
      return null;
    }
  }

  private Object defaultReturn(Class<?> returnType, ClassLoader loader) {
    if ("com.google.android.gms.tasks.Task".equals(returnType.getName())) {
      Exception psErr = GmsHomeTasks.playServicesError(loader);
      if (psErr != null) return GmsHomeTasks.deferredFailure(loader, main, psErr);
      return GmsHomeTasks.deferredResult(loader, main, null);
    }
    if (returnType == boolean.class) return false;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    return null;
  }

  // ---------------------------------------------------------------------------------------------
  // Control Command
  // ---------------------------------------------------------------------------------------------

  /**
   * Handles the simulator {@code home} (or {@code gmsHome}) control command:
   *
   * <ul>
   *   <li>{@code action: "addDevice"} — adds/updates a virtual Matter device ({@code deviceId},
   *       {@code deviceName}, {@code vendorId}, {@code productId}, {@code roomName}, {@code onOff})
   *   <li>{@code action: "removeDevice"} — removes a virtual Matter device by {@code deviceId}
   *   <li>{@code action: "commissionOutcome"} or top-level {@code commissionOutcome}: {@code ok} |
   *       {@code canceled} | {@code error}
   *   <li>{@code action: "setThreadCredentials"} — configures a Thread operational dataset ({@code
   *       dataset}/{@code datasetHex}, {@code borderAgentId}, {@code networkName}, {@code
   *       preferred})
   *   <li>{@code action: "clearThreadCredentials"} — clears all Thread credentials and preferred
   *       dataset
   *   <li>{@code action: "clear"} — resets all Matter and Thread state
   *   <li>{@code action: "state"} — returns current state snapshot
   * </ul>
   */
  public JSONObject command(JSONObject c) throws JSONException {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
    String action = c.optString("action", "").trim();

    if ("clear".equalsIgnoreCase(action)) {
      synchronized (lock) {
        devices.clear();
        threadCredentials.clear();
        preferredThreadDataset = null;
        lastCommissionedDevice = null;
        commissionOutcome = "ok";
        shareCount = 0;
        deviceSeq.set(1);
      }
      return describe();
    }

    if ("addDevice".equalsIgnoreCase(action)) {
      String deviceId = c.optString("deviceId", "").trim();
      if (deviceId.isEmpty()) {
        deviceId = "matter-device-" + deviceSeq.getAndIncrement();
      }
      String deviceName = c.optString("deviceName", "Matter Device");
      int vendorId = c.optInt("vendorId", 0xFFF1);
      int productId = c.optInt("productId", 0x8000);
      String roomName = c.optString("roomName", "");
      boolean onOff = c.optBoolean("onOff", false);
      String token = c.optString("token", "sim-matter-token-" + deviceId);
      MatterDevice device =
          new MatterDevice(deviceId, deviceName, vendorId, productId, roomName, onOff, token);
      synchronized (lock) {
        devices.put(deviceId, device);
        lastCommissionedDevice = device;
      }
    } else if ("removeDevice".equalsIgnoreCase(action)) {
      String deviceId = c.optString("deviceId", "").trim();
      if (deviceId.isEmpty()) {
        throw new IllegalArgumentException("removeDevice requires deviceId");
      }
      synchronized (lock) {
        MatterDevice removed = devices.remove(deviceId);
        if (removed != null && removed == lastCommissionedDevice) {
          lastCommissionedDevice = null;
        }
      }
    } else if ("commissionOutcome".equalsIgnoreCase(action)) {
      String value = c.optString("outcome", c.optString("commissionOutcome", c.optString("value", "")));
      setCommissionOutcome(value);
    } else if ("setThreadCredentials".equalsIgnoreCase(action)) {
      String rawDataset =
          c.has("datasetHex") ? c.getString("datasetHex") : c.optString("dataset", "");
      if (rawDataset.isEmpty()) {
        throw new IllegalArgumentException("setThreadCredentials requires dataset or datasetHex");
      }
      byte[] dataset = parseDataset(rawDataset);
      String agentHex = c.optString("borderAgentId", "0000000000000001").toLowerCase(Locale.ROOT);
      String networkName = c.optString("networkName", "SimulatedThread");
      boolean preferred = c.optBoolean("preferred", true);
      synchronized (lock) {
        threadCredentials.put(agentHex, new ThreadCredential(agentHex, dataset, networkName));
        if (preferred || preferredThreadDataset == null) {
          preferredThreadDataset = dataset.clone();
        }
      }
    } else if ("clearThreadCredentials".equalsIgnoreCase(action)) {
      synchronized (lock) {
        threadCredentials.clear();
        preferredThreadDataset = null;
      }
    } else if (!action.isEmpty() && !"state".equalsIgnoreCase(action)) {
      throw new IllegalArgumentException("Unknown home action: " + action);
    }

    if (c.has("commissionOutcome") && !"commissionOutcome".equalsIgnoreCase(action)) {
      setCommissionOutcome(c.getString("commissionOutcome"));
    }

    return describe();
  }

  private void setCommissionOutcome(String value) {
    String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    switch (normalized) {
      case "ok":
      case "success":
        commissionOutcome = "ok";
        break;
      case "canceled":
      case "cancelled":
        commissionOutcome = "canceled";
        break;
      case "error":
        commissionOutcome = "error";
        break;
      default:
        throw new IllegalArgumentException("Unknown commissionOutcome: " + normalized);
    }
  }

  public JSONObject describe() throws JSONException {
    JSONArray devicesArr = new JSONArray();
    JSONArray threadArr = new JSONArray();
    boolean hasPreferred;
    String preferredHex;
    synchronized (lock) {
      for (MatterDevice d : devices.values()) {
        devicesArr.put(d.toJson());
      }
      hasPreferred = preferredThreadDataset != null;
      preferredHex = hasPreferred ? toHex(preferredThreadDataset) : null;
      for (ThreadCredential entry : threadCredentials.values()) {
        boolean isPref =
            preferredThreadDataset != null && Arrays.equals(preferredThreadDataset, entry.dataset);
        threadArr.put(
            new JSONObject()
                .put("borderAgentId", entry.borderAgentIdHex)
                .put("datasetHex", toHex(entry.dataset))
                .put("networkName", entry.networkName)
                .put("preferred", isPref));
      }
    }
    JSONObject out =
        new JSONObject()
            .put("commissionOutcome", commissionOutcome)
            .put("devices", devicesArr)
            .put("deviceCount", devicesArr.length())
            .put("shareCount", shareCount)
            .put("threadCredentials", threadArr)
            .put("hasPreferredThreadCredentials", hasPreferred);
    if (preferredHex != null) {
      out.put("preferredThreadDatasetHex", preferredHex);
    }
    return out;
  }

  // ---------------------------------------------------------------------------------------------
  // Reflection & hex helpers
  // ---------------------------------------------------------------------------------------------

  private static void invokeOptional(
      Class<?> cls, Object target, String methodName, Class<?> paramType, Object arg) {
    try {
      Method m = cls.getMethod(methodName, paramType);
      m.invoke(target, arg);
    } catch (ReflectiveOperationException ignored) {
    }
  }

  private static Object invokeObject(Object target, String methodName) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(methodName);
      m.setAccessible(true);
      return m.invoke(target);
    } catch (ReflectiveOperationException ignored) {
      return null;
    }
  }

  private static String invokeString(Object target, String methodName) {
    Object val = invokeObject(target, methodName);
    return val instanceof String ? (String) val : null;
  }

  private static Integer invokeInt(Object target, String methodName) {
    Object val = invokeObject(target, methodName);
    return val instanceof Integer ? (Integer) val : null;
  }

  private static byte[] invokeBytes(Object target, String methodName) {
    Object val = invokeObject(target, methodName);
    return val instanceof byte[] ? (byte[]) val : null;
  }

  static String toHex(byte[] bytes) {
    StringBuilder sb = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
      sb.append(Character.forDigit(b & 0xF, 16));
    }
    return sb.toString();
  }

  static byte[] parseDataset(String raw) {
    String trimmed = raw.trim();
    if (trimmed.length() % 2 == 0 && trimmed.matches("[0-9a-fA-F]+")) {
      int len = trimmed.length() / 2;
      byte[] out = new byte[len];
      for (int i = 0; i < len; i++) {
        int hi = Character.digit(trimmed.charAt(i * 2), 16);
        int lo = Character.digit(trimmed.charAt(i * 2 + 1), 16);
        out[i] = (byte) ((hi << 4) | lo);
      }
      return out;
    }
    return trimmed.getBytes(StandardCharsets.UTF_8);
  }
}

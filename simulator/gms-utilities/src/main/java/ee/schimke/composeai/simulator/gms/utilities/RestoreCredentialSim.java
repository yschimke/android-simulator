package ee.schimke.composeai.simulator.gms.utilities;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.PlayServices;
import ee.schimke.composeai.simulator.PlayServicesData;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Google Play services' Restore Credentials ({@code
 * com.google.android.gms.auth.blockstore.restorecredential}), which androidx.credentials calls for
 * {@code CreateRestoreCredentialRequest}, {@code GetRestoreCredentialOption} and {@code
 * ClearCredentialStateRequest(TYPE_CLEAR_RESTORE_CREDENTIAL)} on every API level: the "restore key"
 * behind Google Play's zero-tap sign-in restoration.
 *
 * <p>One key per app, as on a device: a create replaces the app's key, a get returns a signed
 * assertion whose {@code userHandle} is the {@code user.id} it was created with, and a get with no
 * key is {@code NoCredentialException}. A create with {@code isCloudBackupEnabled} fails with
 * {@code RESTORE_CREDENTIAL_E2EE_UNAVAILABLE} ({@code E2eeUnavailableException}) when end-to-end
 * encrypted backup is unavailable: no screen lock, or the {@code blockstore} command's {@code
 * e2ee} off (shared with Block Store). Where the key goes when the app's data moves is {@link #save}: kept on a restart, kept on
 * a device-to-device transfer, kept on a cloud restore only when it was created for the cloud and
 * E2EE was available, and deleted by an uninstall and by {@code pm clear}.
 */
public final class RestoreCredentialSim {

  static final String CLIENT =
      "com.google.android.gms.auth.blockstore.restorecredential.RestoreCredentialClient";
  private static final String PKG = "com.google.android.gms.auth.blockstore.restorecredential.";

  static final String KEY_CREATE_REQUEST =
      "androidx.credentials.BUNDLE_KEY_CREATE_RESTORE_CREDENTIAL_REQUEST";
  static final String KEY_BACKUP_TO_CLOUD = "androidx.credentials.BUNDLE_KEY_SHOULD_BACKUP_TO_CLOUD";
  static final String KEY_CREATE_RESPONSE =
      "androidx.credentials.BUNDLE_KEY_CREATE_RESTORE_CREDENTIAL_RESPONSE";
  static final String KEY_GET_REQUEST =
      "androidx.credentials.BUNDLE_KEY_GET_RESTORE_CREDENTIAL_REQUEST";
  static final String KEY_GET_RESPONSE =
      "androidx.credentials.BUNDLE_KEY_GET_RESTORE_CREDENTIAL_RESPONSE";

  static final int STATUS_DEVELOPER_ERROR = 40200;
  static final int STATUS_INTERNAL_FAILURE = 40201;
  static final int STATUS_FIDO_FAILURE = 40202;
  static final int STATUS_E2EE_UNAVAILABLE = 40203;

  private static final String FALLBACK_PACKAGE = "default";

  static {
    PlayServices.registerSimulatedApi(RestoreCredentialSim::isClient);
  }

  static boolean isClient(Object api) {
    if (api == null) return false;
    for (Class<?> iface : api.getClass().getInterfaces()) {
      if (CLIENT.equals(iface.getName())) return true;
    }
    return false;
  }

  private static volatile RestoreCredentialSim active;

  private final Application app;
  private final Executor main;
  /** Package → its one restore key. */
  private final Map<String, RestoreKeys.Key> keys = new LinkedHashMap<>();

  /** What the last few calls asked for and got, for the {@code restoreCredential} command. */
  private final java.util.ArrayDeque<JSONObject> history = new java.util.ArrayDeque<>();

  private RestoreCredentialSim(Application app, Executor main) {
    this.app = app;
    this.main = main;
  }

  public static RestoreCredentialSim install(Application app) {
    RestoreCredentialSim existing = active;
    if (existing != null && existing.app == app) return existing;
    Handler handler = new Handler(Looper.getMainLooper());
    RestoreCredentialSim engine = new RestoreCredentialSim(app, handler::post);
    active = engine;
    PlayServicesData.register("restoreCredentials", engine.store());
    return engine;
  }

  static RestoreCredentialSim installForTest(Executor main) {
    RestoreCredentialSim engine = new RestoreCredentialSim(null, main);
    active = engine;
    return engine;
  }

  public static RestoreCredentialSim current() {
    return active;
  }

  public static RestoreCredentialSim getOrCreate() {
    RestoreCredentialSim cur = active;
    if (cur != null) return cur;
    RestoreCredentialSim created =
        new RestoreCredentialSim(null, GmsUtilitiesTasks.defaultMainExecutor());
    active = created;
    return created;
  }

  public static void resetCurrent() {
    active = null;
  }

  /**
   * Whether a restore key can be backed up to the cloud: Play services' end-to-end encryption
   * (the {@code blockstore} command's {@code e2ee}) and, as the Restore Credentials guide requires,
   * a screen lock ({@code --screen-lock}, or {@code biometric} {@code secure}).
   */
  private boolean e2eeAvailable() {
    BlockStoreSim blockStore = BlockStoreSim.current();
    boolean e2ee = blockStore == null || blockStore.isEndToEndEncryptionAvailable();
    return e2ee && screenLock();
  }

  /** The device's screen lock; a plain-JVM test has no keyguard, and counts as locked. */
  private boolean screenLock() {
    if (app == null) return true;
    try {
      android.app.KeyguardManager keyguard =
          app.getSystemService(android.app.KeyguardManager.class);
      return keyguard != null && keyguard.isDeviceSecure();
    } catch (RuntimeException e) {
      return false;
    }
  }

  private String defaultPackage() {
    if (app != null) {
      try {
        String pkg = app.getPackageName();
        if (pkg != null && !pkg.isEmpty()) return pkg;
      } catch (RuntimeException ignored) {
      }
    }
    return FALLBACK_PACKAGE;
  }

  private String normalize(String pkg) {
    return pkg == null || pkg.isEmpty() ? defaultPackage() : pkg;
  }

  // --- The engine, without Bundles ---------------------------------------------------------------

  /** Outcome of a call: a result or a Play services status code. */
  static final class Outcome {
    final String json;
    final int status;
    final String message;

    private Outcome(String json, int status, String message) {
      this.json = json;
      this.status = status;
      this.message = message;
    }

    static Outcome ok(String json) {
      return new Outcome(json, 0, null);
    }

    static Outcome error(int status, String message) {
      return new Outcome(null, status, message);
    }
  }

  synchronized Outcome create(String pkg, String requestJson, boolean cloud, String origin) {
    pkg = normalize(pkg);
    if (cloud && !e2eeAvailable()) {
      record("create", pkg, "E2EE_UNAVAILABLE");
      return Outcome.error(
          STATUS_E2EE_UNAVAILABLE,
          "E2ee is not available on the device. Check whether the backup and screen lock are"
              + " enabled.");
    }
    try {
      RestoreKeys.Created created = RestoreKeys.create(requestJson, cloud, origin);
      keys.put(pkg, created.key);
      record("create", pkg, cloud ? "created (cloud)" : "created (device transfer only)");
      return Outcome.ok(created.responseJson);
    } catch (IllegalArgumentException e) {
      record("create", pkg, "FIDO_FAILURE: " + e.getMessage());
      return Outcome.error(STATUS_FIDO_FAILURE, e.getMessage());
    } catch (Exception e) {
      record("create", pkg, "INTERNAL_FAILURE: " + e);
      return Outcome.error(STATUS_INTERNAL_FAILURE, String.valueOf(e));
    }
  }

  /** The assertion, or an OK outcome with null JSON when the app has no key. */
  synchronized Outcome get(String pkg, String requestJson, String origin) {
    pkg = normalize(pkg);
    RestoreKeys.Key key = keys.get(pkg);
    if (key == null) {
      record("get", pkg, "no restore credential");
      return Outcome.ok(null);
    }
    try {
      String json = RestoreKeys.assert_(key, requestJson, origin);
      record("get", pkg, json == null ? "no restore credential for that rpId" : "returned");
      return Outcome.ok(json);
    } catch (IllegalArgumentException e) {
      record("get", pkg, "FIDO_FAILURE: " + e.getMessage());
      return Outcome.error(STATUS_FIDO_FAILURE, e.getMessage());
    } catch (Exception e) {
      record("get", pkg, "INTERNAL_FAILURE: " + e);
      return Outcome.error(STATUS_INTERNAL_FAILURE, String.valueOf(e));
    }
  }

  synchronized boolean clear(String pkg) {
    pkg = normalize(pkg);
    boolean removed = keys.remove(pkg) != null;
    record("clear", pkg, removed ? "cleared" : "nothing to clear");
    return removed;
  }

  /** {@code pm clear} of [pkg]: Android deletes the app's restore key with its data. */
  public synchronized void appDataCleared(String pkg) {
    keys.remove(normalize(pkg));
  }

  private void record(String op, String pkg, String outcome) {
    try {
      history.addLast(new JSONObject().put("op", op).put("package", pkg).put("outcome", outcome));
    } catch (JSONException ignored) {
    }
    while (history.size() > 20) history.removeFirst();
  }

  // --- Moving with the app's data ----------------------------------------------------------------

  PlayServicesData.Store store() {
    return new PlayServicesData.Store() {
      @Override
      public JSONObject save(PlayServicesData.Move move) throws JSONException {
        return RestoreCredentialSim.this.save(move);
      }

      @Override
      public void load(JSONObject saved) throws JSONException {
        RestoreCredentialSim.this.load(saved);
      }
    };
  }

  synchronized JSONObject save(PlayServicesData.Move move) throws JSONException {
    JSONObject out = new JSONObject();
    for (Map.Entry<String, RestoreKeys.Key> entry : keys.entrySet()) {
      RestoreKeys.Key key = entry.getValue();
      boolean goes;
      switch (move) {
        case DEVICE:
        case DEVICE_TRANSFER:
          goes = true;
          break;
        case CLOUD:
          goes = key.cloudBackup;
          break;
        default: // REINSTALL: the uninstall deleted it.
          goes = false;
      }
      if (goes) out.put(entry.getKey(), key.toJson());
    }
    return out;
  }

  synchronized void load(JSONObject saved) throws JSONException {
    keys.clear();
    for (java.util.Iterator<String> it = saved.keys(); it.hasNext(); ) {
      String pkg = it.next();
      keys.put(pkg, RestoreKeys.Key.fromJson(saved.getJSONObject(pkg)));
    }
  }

  // --- The Play services client ------------------------------------------------------------------

  /** A simulated {@code RestoreCredentialClient}, for [packageName]. */
  public Object createClient(ClassLoader loader, String packageName) {
    String pkg = normalize(packageName);
    try {
      Class<?> iface = Class.forName(CLIENT, false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (proxy, method, args) -> {
            Object arg = args != null && args.length > 0 ? args[0] : null;
            switch (method.getName()) {
              case "toString":
                return "SimulatedRestoreCredentialClient(" + pkg + ")";
              case "hashCode":
                return System.identityHashCode(proxy);
              case "equals":
                return arg == proxy;
              case "createRestoreCredential":
                return onCreate(loader, pkg, arg);
              case "getRestoreCredential":
                return onGet(loader, pkg, arg);
              case "clearRestoreCredential":
                return onClear(loader, pkg);
              default:
                return null;
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object onCreate(ClassLoader loader, String pkg, Object request) {
    Exception unavailable = GmsUtilitiesTasks.playServicesError(loader);
    if (unavailable != null) return GmsUtilitiesTasks.deferredFailure(loader, main, unavailable);
    Bundle data = bundle(request, "getRequestBundle");
    String json = data == null ? null : data.getString(KEY_CREATE_REQUEST);
    boolean cloud = data != null && data.getBoolean(KEY_BACKUP_TO_CLOUD, false);
    return finish(loader, create(pkg, json, cloud, origin(pkg)), "CreateRestoreCredentialResponse",
        KEY_CREATE_RESPONSE);
  }

  private Object onGet(ClassLoader loader, String pkg, Object request) {
    Exception unavailable = GmsUtilitiesTasks.playServicesError(loader);
    if (unavailable != null) return GmsUtilitiesTasks.deferredFailure(loader, main, unavailable);
    Bundle data = bundle(request, "getRequestBundle");
    String json = data == null ? null : data.getString(KEY_GET_REQUEST);
    return finish(loader, get(pkg, json, origin(pkg)), "GetRestoreCredentialResponse",
        KEY_GET_RESPONSE);
  }

  private Object onClear(ClassLoader loader, String pkg) {
    Exception unavailable = GmsUtilitiesTasks.playServicesError(loader);
    if (unavailable != null) return GmsUtilitiesTasks.deferredFailure(loader, main, unavailable);
    clear(pkg);
    // Play services answers true whether or not there was a key to clear.
    return GmsUtilitiesTasks.deferredResult(loader, main, Boolean.TRUE);
  }

  private Object finish(ClassLoader loader, Outcome outcome, String responseClass, String key) {
    if (outcome.status != 0) {
      return GmsUtilitiesTasks.deferredFailure(
          loader, main, GmsUtilitiesTasks.apiException(loader, outcome.status, outcome.message));
    }
    try {
      Bundle bundle = new Bundle();
      if (outcome.json != null) bundle.putString(key, outcome.json);
      Constructor<?> ctor =
          Class.forName(PKG + responseClass, false, loader).getDeclaredConstructor(Bundle.class);
      ctor.setAccessible(true);
      return GmsUtilitiesTasks.deferredResult(loader, main, ctor.newInstance(bundle));
    } catch (ReflectiveOperationException e) {
      return GmsUtilitiesTasks.deferredFailure(
          loader,
          main,
          GmsUtilitiesTasks.apiException(loader, STATUS_INTERNAL_FAILURE, String.valueOf(e)));
    }
  }

  private static Bundle bundle(Object request, String getter) {
    if (request == null) return null;
    try {
      Method method = request.getClass().getMethod(getter);
      Object value = method.invoke(request);
      return value instanceof Bundle ? (Bundle) value : null;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  /** The app's WebAuthn origin, from its signing certificate as the PackageManager reports it. */
  @SuppressWarnings("deprecation")
  private String origin(String pkg) {
    try {
      if (app == null) return RestoreKeys.apkKeyHashOrigin(null);
      PackageInfo info =
          app.getPackageManager().getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
      Signature[] signatures = info.signatures;
      return RestoreKeys.apkKeyHashOrigin(
          signatures != null && signatures.length > 0 ? signatures[0].toByteArray() : null);
    } catch (Exception e) {
      return "android:apk-key-hash:";
    }
  }

  // --- The control command -----------------------------------------------------------------------

  /**
   * The {@code restoreCredential} command: without {@code action} (or {@code state}), each
   * package's key and the recent calls; {@code clear} deletes the app's key ({@code package}
   * another's), as an uninstall does.
   */
  public synchronized JSONObject command(JSONObject c) throws JSONException {
    String action = c.optString("action", "state").trim().toLowerCase(Locale.ROOT);
    switch (action) {
      case "clear":
        keys.remove(normalize(c.optString("package", null)));
        break;
      case "state":
      case "":
        break;
      default:
        throw new IllegalArgumentException("restoreCredential action is state or clear, not " + action);
    }
    JSONObject packages = new JSONObject();
    for (Map.Entry<String, RestoreKeys.Key> entry : keys.entrySet()) {
      RestoreKeys.Key key = entry.getValue();
      packages.put(
          entry.getKey(),
          new JSONObject()
              .put("credentialId", key.credentialId)
              .put("rpId", key.rpId)
              .put("userId", key.userId)
              .put("userName", key.userName)
              .put("cloudBackup", key.cloudBackup)
              .put("signCount", key.signCount));
    }
    return new JSONObject()
        .put("e2eeAvailable", e2eeAvailable())
        .put("screenLock", screenLock())
        .put("packages", packages)
        .put("history", new org.json.JSONArray(history));
  }
}

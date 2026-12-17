package ee.schimke.composeai.simulator.gms.utilities;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.LaunchState;
import ee.schimke.composeai.simulator.PlayServices;
import ee.schimke.composeai.simulator.PlayServicesData;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import org.json.JSONArray;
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
 *
 * <p>A create checks the {@code rp.id}'s Digital Asset Links ({@link AssetLinks}) for the app's
 * package and signing certificate, as {@code --asset-links} says: {@code report} (the default)
 * records the result and creates the key anyway, {@code enforce} fails the create as Play services
 * fails a request it cannot validate, and {@code off} does not check.
 *
 * <p>Every key holds a {@code largeBlob} (up to 16 KiB) that a get writes and reads ({@link
 * RestoreKeys}), as Play services 26.48.32 does on an emulator; a create reports {@code supported}
 * when it asks. The
 * command's {@code largeBlob: false} plays an older Play services, which ignores the extension.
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
  /** {@code CommonStatusCodes.CONNECTION_SUSPENDED_DURING_CALL}: Play services dropped the call. */
  static final int STATUS_CONNECTION_SUSPENDED = 20;

  static final String FIDO_FAILURE = "RESTORE_CREDENTIAL_FIDO_FAILURE";
  static final String CONNECTION_SUSPENDED =
      "The connection to Google Play services was lost due to service disconnection.";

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

  /** {@code --asset-links}: {@code report}, {@code enforce} or {@code off}. */
  private volatile String assetLinksMode = AssetLinks.MODE_REPORT;

  /**
   * Whether Play services answers the {@code largeBlob} extension (26.43 and later): the command's
   * {@code largeBlob}. Off, a create's {@code largeBlob} is ignored and a get's has no result.
   */
  private volatile boolean largeBlob = true;

  /** {@code rp.id} → the statement list a fixture supplied, read instead of the network. */
  private final Map<String, JSONArray> assetLinksFixtures = new LinkedHashMap<>();

  /** Package → its last create's asset-links result. */
  private final Map<String, JSONObject> assetLinksChecks = new LinkedHashMap<>();

  private volatile AssetLinks.Fetcher fetcher = AssetLinks.HTTP;

  /** The control channel's events ({@code restoreCredential}, {@code op: assetLinks}). */
  private volatile BiConsumer<String, JSONObject> events = (name, body) -> {};

  /** Package → how many times its key was cleared: a create from before a clear is cancelled. */
  private final Map<String, Integer> generations = new java.util.HashMap<>();

  /** A create the app's key was cleared during (its asset-links check still running). */
  static final String CLEARED_DURING_CREATE = "cancelled: the app's key was cleared during the create";

  /** The message Play services gives a request whose relying party does not vouch for the app. */
  static final String NOT_VALIDATED = "The incoming request cannot be validated";

  private RestoreCredentialSim(Application app, Executor main) {
    this.app = app;
    this.main = main;
  }

  public static RestoreCredentialSim install(Application app) {
    return install(app, null);
  }

  /**
   * Installs the engine for [app], its events going to [events]: the asset-links mode and copies
   * from the launch's system properties, then the launch state's {@code restoreCredential} entries.
   */
  public static RestoreCredentialSim install(
      Application app, BiConsumer<String, JSONObject> events) {
    RestoreCredentialSim existing = active;
    if (existing != null && existing.app == app) {
      if (events != null) existing.events = events;
      return existing;
    }
    Handler handler = new Handler(Looper.getMainLooper());
    RestoreCredentialSim engine = new RestoreCredentialSim(app, handler::post);
    if (events != null) engine.events = events;
    engine.restoreThenConfigure();
    active = engine;
    return engine;
  }

  /**
   * Registers the engine's store, which loads the keys a snapshot or backup restored, and only then
   * applies the launch's configuration: a fixture's {@code restoreCredential} {@code clear} runs
   * against the restored keys, so an explicit clear wins.
   */
  void restoreThenConfigure() {
    PlayServicesData.register(STORE_NAME, store());
    configureFromLaunch();
  }

  /** The engine's part of {@link PlayServicesData}. */
  static final String STORE_NAME = "restoreCredentials";

  /**
   * {@code --asset-links}, {@code --asset-links-file} and a fixture's {@code restoreCredential}.
   * Throws {@link IllegalArgumentException} for one that is invalid, failing the launch as an
   * invalid {@code --state} section does: a test asking for {@code enforce} must not run without
   * it.
   */
  void configureFromLaunch() {
    String property = System.getProperty(AssetLinks.MODE_PROPERTY);
    if (property != null && !property.isEmpty()) {
      String mode = AssetLinks.mode(property);
      if (mode == null) {
        throw new IllegalArgumentException(
            AssetLinks.MODE_PROPERTY + " is report, enforce or off, not " + property);
      }
      assetLinksMode = mode;
    }
    String documents = System.getProperty(AssetLinks.DOCUMENTS_PROPERTY);
    if (documents != null && !documents.isEmpty()) {
      try {
        command(new JSONObject().put("assetLinks", new JSONObject(documents)));
      } catch (JSONException | RuntimeException e) {
        throw new IllegalArgumentException(
            AssetLinks.DOCUMENTS_PROPERTY + ": " + e.getMessage(), e);
      }
    }
    for (JSONObject entry : LaunchState.take("restoreCredential")) {
      try {
        command(entry);
      } catch (JSONException | RuntimeException e) {
        throw new IllegalArgumentException(
            "state section 'restoreCredential': " + e.getMessage(), e);
      }
    }
  }

  /** For tests: what fetches {@code assetlinks.json}. */
  void fetcher(AssetLinks.Fetcher fetcher) {
    this.fetcher = fetcher;
  }

  /** For tests: where the events go. */
  void events(BiConsumer<String, JSONObject> events) {
    this.events = events;
  }

  static RestoreCredentialSim installForTest(Executor main) {
    RestoreCredentialSim engine = new RestoreCredentialSim(null, main);
    // A unit test never reaches the network: one that wants asset links sets a fetcher.
    engine.fetcher =
        url -> {
          throw new java.net.UnknownHostException("no network in a unit test: " + url);
        };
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

  Outcome create(String pkg, String requestJson, boolean cloud, String origin) {
    return create(pkg, requestJson, cloud, origin, null);
  }

  /**
   * A create for the app [pkg], whose signing certificate's SHA-256 is [fingerprint] (as {@code
   * assetlinks.json} lists it). May fetch the {@code rp.id}'s asset links: not on the main thread.
   */
  Outcome create(String pkg, String requestJson, boolean cloud, String origin, String fingerprint) {
    return create(pkg, requestJson, cloud, origin, fingerprint, generation(pkg));
  }

  /**
   * [create], for a call made when the app's keys were at [generation]: a clear of them since (the
   * app's {@code clearRestoreCredential}, {@code pm clear}, the command's {@code clear}) cancels
   * it, so a create still checking asset links cannot bring a cleared key back.
   */
  Outcome create(
      String pkg,
      String requestJson,
      boolean cloud,
      String origin,
      String fingerprint,
      int generation) {
    pkg = normalize(pkg);
    synchronized (this) {
      if (cloud && !e2eeAvailable()) {
        record("create", pkg, "E2EE_UNAVAILABLE");
        return Outcome.error(
            STATUS_E2EE_UNAVAILABLE,
            "E2ee is not available on the device. Check whether the backup and screen lock are"
                + " enabled.");
      }
    }
    JSONObject links = assetLinks(pkg, rpId(requestJson), fingerprint);
    return createChecked(pkg, requestJson, cloud, origin, links, generation);
  }

  /** The app's keys' generation: one more for each clear of them. */
  synchronized int generation(String pkg) {
    Integer generation = generations.get(normalize(pkg));
    return generation == null ? 0 : generation;
  }

  /** Clears [pkg]'s key, cancelling the creates still in flight for it. */
  private synchronized boolean removeKey(String pkg) {
    generations.put(pkg, generation(pkg) + 1);
    return keys.remove(pkg) != null;
  }

  private synchronized Outcome createChecked(
      String pkg,
      String requestJson,
      boolean cloud,
      String origin,
      JSONObject links,
      int generation) {
    if (generation != generation(pkg)) {
      // A phone's pm clear kills the app, so no answer reaches it, and Play services deletes the
      // app's key with its data: no key comes back from a call made before. A failure here, for a
      // caller that is still there (the app's own clear, the command's).
      record("create", pkg, CLEARED_DURING_CREATE);
      return Outcome.error(STATUS_INTERNAL_FAILURE, CLEARED_DURING_CREATE);
    }
    if (links != null) assetLinksChecks.put(pkg, links);
    if (links != null
        && AssetLinks.MODE_ENFORCE.equals(links.optString("mode"))
        && !links.optBoolean("ok", false)) {
      record("create", pkg, "FIDO_FAILURE: asset links " + links.optString("reason"));
      return Outcome.error(STATUS_FIDO_FAILURE, NOT_VALIDATED);
    }
    try {
      RestoreKeys.Created created = RestoreKeys.create(requestJson, cloud, origin, largeBlob);
      keys.put(pkg, created.key);
      record(
          "create",
          pkg,
          (cloud ? "created (cloud)" : "created (device transfer only)")
              + (created.key.largeBlobSupported ? ", largeBlob supported" : ""));
      return Outcome.ok(created.responseJson);
    } catch (RestoreKeys.Disconnected e) {
      record("create", pkg, "DISCONNECTED: " + e.getMessage());
      return Outcome.error(STATUS_CONNECTION_SUSPENDED, CONNECTION_SUSPENDED);
    } catch (IllegalArgumentException e) {
      // The app sees only the status's name, as from Play services; the history says what failed.
      record("create", pkg, "FIDO_FAILURE: " + e.getMessage());
      return Outcome.error(STATUS_FIDO_FAILURE, FIDO_FAILURE);
    } catch (Exception e) {
      record("create", pkg, "INTERNAL_FAILURE: " + e);
      return Outcome.error(STATUS_INTERNAL_FAILURE, String.valueOf(e));
    }
  }

  /** A request's {@code rp.id}, or null when it has none (a FIDO failure of its own). */
  private static String rpId(String requestJson) {
    if (requestJson == null) return null;
    try {
      JSONObject rp = new JSONObject(requestJson).optJSONObject("rp");
      String id = rp == null ? "" : rp.optString("id", "");
      return id.isEmpty() ? null : id;
    } catch (JSONException e) {
      return null;
    }
  }

  /** Whether a create for [requestJson] fetches asset links over the network. */
  boolean fetchesAssetLinks(String requestJson) {
    if (AssetLinks.MODE_OFF.equals(assetLinksMode)) return false;
    String rpId = rpId(requestJson);
    if (rpId == null) return false;
    synchronized (this) {
      return !assetLinksFixtures.containsKey(rpId);
    }
  }

  /**
   * The asset-links result for a create: {@code off}, without a check; else the check, recorded in
   * the history and sent as an event. Null for a request without an {@code rp.id}, which fails as
   * a FIDO request anyway.
   */
  private JSONObject assetLinks(String pkg, String rpId, String fingerprint) {
    if (rpId == null) return null;
    String mode = assetLinksMode;
    try {
      if (AssetLinks.MODE_OFF.equals(mode)) {
        return new JSONObject()
            .put("mode", mode)
            .put("checked", false)
            .put("reason", AssetLinks.OFF)
            .put("rpId", rpId)
            .put("package", pkg)
            .put("fingerprint", fingerprint == null ? JSONObject.NULL : fingerprint);
      }
      JSONArray fixture;
      synchronized (this) {
        fixture = assetLinksFixtures.get(rpId);
      }
      JSONObject result = AssetLinks.check(mode, rpId, pkg, fingerprint, fixture, fetcher);
      synchronized (this) {
        history.addLast(new JSONObject(result.toString()).put("op", "assetLinks"));
        while (history.size() > 20) history.removeFirst();
      }
      events.accept("restoreCredential", new JSONObject(result.toString()).put("op", "assetLinks"));
      System.err.println(
          "restoreCredential: asset links of "
              + rpId
              + " for "
              + pkg
              + " ("
              + mode
              + ", "
              + result.optString("source")
              + "): "
              + result.optString("reason")
              + (result.optBoolean("ok") ? "" : " " + result.optString("detail"))
              + "; this build's fingerprint "
              + fingerprint);
      return result;
    } catch (JSONException e) {
      return null;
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
      String json = RestoreKeys.assert_(key, requestJson, origin, largeBlob);
      record("get", pkg, returned(json));
      return Outcome.ok(json);
    } catch (RestoreKeys.Disconnected e) {
      record("get", pkg, "DISCONNECTED: " + e.getMessage());
      return Outcome.error(STATUS_CONNECTION_SUSPENDED, CONNECTION_SUSPENDED);
    } catch (IllegalArgumentException e) {
      // The app sees only the status's name, as from Play services; the history says what failed.
      record("get", pkg, "FIDO_FAILURE: " + e.getMessage());
      return Outcome.error(STATUS_FIDO_FAILURE, FIDO_FAILURE);
    } catch (Exception e) {
      record("get", pkg, "INTERNAL_FAILURE: " + e);
      return Outcome.error(STATUS_INTERNAL_FAILURE, String.valueOf(e));
    }
  }

  /** A returned assertion's history outcome: {@code returned}, and what its largeBlob did. */
  private static String returned(String assertionJson) {
    try {
      JSONObject result =
          new JSONObject(assertionJson)
              .getJSONObject("clientExtensionResults")
              .optJSONObject("largeBlob");
      if (result == null) return "returned";
      if (result.has("written")) {
        return result.optBoolean("written")
            ? "returned, largeBlob written"
            : "returned, largeBlob not written (no largeBlob support)";
      }
      if (!result.has("blob")) return "returned, no largeBlob";
      return "returned, largeBlob read ("
          + java.util.Base64.getUrlDecoder().decode(result.optString("blob")).length
          + " bytes)";
    } catch (JSONException e) {
      return "returned";
    }
  }

  synchronized boolean clear(String pkg) {
    pkg = normalize(pkg);
    boolean removed = removeKey(pkg);
    record("clear", pkg, removed ? "cleared" : "nothing to clear");
    return removed;
  }

  /** {@code pm clear} of [pkg]: Android deletes the app's restore key with its data. */
  public synchronized void appDataCleared(String pkg) {
    removeKey(normalize(pkg));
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
    Exception unavailable = GmsUtilitiesTasks.playServicesError(loader, "RestoreCredential.API");
    if (unavailable != null) return GmsUtilitiesTasks.deferredFailure(loader, main, unavailable);
    Bundle data = bundle(request, "getRequestBundle");
    String json = data == null ? null : data.getString(KEY_CREATE_REQUEST);
    boolean cloud = data != null && data.getBoolean(KEY_BACKUP_TO_CLOUD, false);
    byte[] certificate = signingCertificate(pkg);
    String origin = origin(certificate);
    String fingerprint = AssetLinks.fingerprint(certificate);
    if (!fetchesAssetLinks(json)) {
      return finish(
          loader,
          create(pkg, json, cloud, origin, fingerprint),
          "CreateRestoreCredentialResponse",
          KEY_CREATE_RESPONSE);
    }
    // Play services verifies over the network, off the app's thread; so does this. The command
    // waits for it (awaitCreates), so a state read after the app's call sees the call's outcome.
    // The generation is the call's, not the worker's: a clear before the worker runs cancels it.
    int generation = generation(pkg);
    beginAsyncCreate();
    return GmsUtilitiesTasks.deferredAsync(
        loader,
        main,
        "restore-credential-asset-links",
        () -> {
          Outcome outcome;
          try {
            outcome = create(pkg, json, cloud, origin, fingerprint, generation);
          } finally {
            endAsyncCreate();
          }
          return response(
              loader, outcome, "CreateRestoreCredentialResponse", KEY_CREATE_RESPONSE);
        });
  }

  /** Creates checking asset links on a thread of their own, not finished yet. */
  private final int[] creating = new int[1];

  private static final long AWAIT_CREATES_MS = 30_000;

  /** A create starts checking asset links on a thread of its own. */
  void beginAsyncCreate() {
    synchronized (creating) {
      creating[0]++;
    }
  }

  /** That create has finished. */
  void endAsyncCreate() {
    synchronized (creating) {
      creating[0]--;
      creating.notifyAll();
    }
  }

  /** Waits (a while) for the creates fetching asset links to finish. */
  void awaitCreates() {
    long deadline = System.nanoTime() + AWAIT_CREATES_MS * 1_000_000L;
    synchronized (creating) {
      while (creating[0] > 0) {
        long left = (deadline - System.nanoTime()) / 1_000_000L;
        if (left <= 0) return;
        try {
          creating.wait(left);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  private Object onGet(ClassLoader loader, String pkg, Object request) {
    Exception unavailable = GmsUtilitiesTasks.playServicesError(loader, "RestoreCredential.API");
    if (unavailable != null) return GmsUtilitiesTasks.deferredFailure(loader, main, unavailable);
    Bundle data = bundle(request, "getRequestBundle");
    String json = data == null ? null : data.getString(KEY_GET_REQUEST);
    return finish(loader, get(pkg, json, origin(signingCertificate(pkg))), "GetRestoreCredentialResponse",
        KEY_GET_RESPONSE);
  }

  private Object onClear(ClassLoader loader, String pkg) {
    Exception unavailable = GmsUtilitiesTasks.playServicesError(loader, "RestoreCredential.API");
    if (unavailable != null) return GmsUtilitiesTasks.deferredFailure(loader, main, unavailable);
    clear(pkg);
    // Play services answers true whether or not there was a key to clear.
    return GmsUtilitiesTasks.deferredResult(loader, main, Boolean.TRUE);
  }

  private Object finish(ClassLoader loader, Outcome outcome, String responseClass, String key) {
    try {
      return GmsUtilitiesTasks.deferredResult(
          loader, main, response(loader, outcome, responseClass, key));
    } catch (Exception e) {
      return GmsUtilitiesTasks.deferredFailure(loader, main, e);
    }
  }

  /** [outcome]'s Play services response, or its {@code ApiException} thrown. */
  private static Object response(
      ClassLoader loader, Outcome outcome, String responseClass, String key) throws Exception {
    if (outcome.status != 0) {
      throw GmsUtilitiesTasks.apiException(loader, outcome.status, outcome.message);
    }
    try {
      Bundle bundle = new Bundle();
      if (outcome.json != null) bundle.putString(key, outcome.json);
      Constructor<?> ctor =
          Class.forName(PKG + responseClass, false, loader).getDeclaredConstructor(Bundle.class);
      ctor.setAccessible(true);
      return ctor.newInstance(bundle);
    } catch (ReflectiveOperationException e) {
      throw GmsUtilitiesTasks.apiException(loader, STATUS_INTERNAL_FAILURE, String.valueOf(e));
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

  /**
   * The app's signing certificate as the PackageManager reports it ({@code PackageSignatures}
   * installs the APK's real one), or null.
   */
  @SuppressWarnings("deprecation")
  private byte[] signingCertificate(String pkg) {
    try {
      if (app == null) return null;
      PackageInfo info =
          app.getPackageManager().getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
      Signature[] signatures = info.signatures;
      return signatures != null && signatures.length > 0 ? signatures[0].toByteArray() : null;
    } catch (Exception e) {
      return null;
    }
  }

  /** The app's WebAuthn origin, from its signing certificate [certificate]. */
  private static String origin(byte[] certificate) {
    try {
      return RestoreKeys.apkKeyHashOrigin(certificate);
    } catch (Exception e) {
      return "android:apk-key-hash:";
    }
  }

  // --- The control command -----------------------------------------------------------------------

  private Object checkOf(String pkg) {
    JSONObject check = assetLinksChecks.get(pkg);
    return check == null ? JSONObject.NULL : check;
  }

  /**
   * The {@code restoreCredential} command: without {@code action} (or {@code state}), each
   * package's key and the recent calls; {@code clear} deletes the app's key ({@code package}
   * another's), as an uninstall does. {@code assetLinks} (an {@code rp.id} → statement list map, a
   * null removing one) supplies asset-links copies read instead of the network, {@code
   * assetLinksMode} changes {@code --asset-links}'s mode, and {@code largeBlob} whether Play
   * services answers the {@code largeBlob} extension.
   */
  public JSONObject command(JSONObject c) throws JSONException {
    // A clear takes effect at once, cancelling a create still checking asset links as the app's
    // own clear and pm clear do; only then does the reply wait, so the state it returns is settled.
    if ("clear".equals(c.optString("action", "").trim().toLowerCase(Locale.ROOT))) {
      removeKey(normalize(c.optString("package", null)));
    }
    awaitCreates();
    return commandNow(c);
  }

  private synchronized JSONObject commandNow(JSONObject c) throws JSONException {
    if (c.has("assetLinksMode")) {
      String mode = AssetLinks.mode(c.optString("assetLinksMode"));
      if (mode == null) {
        throw new IllegalArgumentException(
            "assetLinksMode is report, enforce or off, not " + c.opt("assetLinksMode"));
      }
      assetLinksMode = mode;
    }
    if (c.has("largeBlob")) {
      Object value = c.get("largeBlob");
      if (!(value instanceof Boolean)) {
        throw new IllegalArgumentException("largeBlob is true or false, not " + value);
      }
      largeBlob = (Boolean) value;
    }
    JSONObject documents = c.optJSONObject("assetLinks");
    if (c.has("assetLinks") && documents == null) {
      throw new IllegalArgumentException("assetLinks maps each rp.id to its statement list");
    }
    if (documents != null) {
      for (java.util.Iterator<String> it = documents.keys(); it.hasNext(); ) {
        String rpId = it.next();
        Object statements = documents.get(rpId);
        if (statements == JSONObject.NULL) {
          assetLinksFixtures.remove(rpId);
        } else if (statements instanceof JSONArray) {
          assetLinksFixtures.put(rpId, (JSONArray) statements);
        } else {
          throw new IllegalArgumentException(
              "assetLinks." + rpId + " is a statement list (assetlinks.json's array), or null");
        }
      }
    }
    String action = c.optString("action", "state").trim().toLowerCase(Locale.ROOT);
    switch (action) {
      case "clear":
        removeKey(normalize(c.optString("package", null)));
        break;
      case "state":
      case "":
        break;
      default:
        throw new IllegalArgumentException("restoreCredential action is state or clear, not " + action);
    }
    return state();
  }

  /**
   * The state the command replies with, read without waiting for creates still checking asset
   * links: for the control panel, which reads it every cycle on the main thread.
   */
  synchronized JSONObject describe() throws JSONException {
    return state().put("assetLinksMode", assetLinksMode);
  }

  /** Whether the app holds a restore key or has called the client: its panel's "in use". */
  synchronized boolean inUse() {
    return !keys.isEmpty() || !history.isEmpty();
  }

  private synchronized JSONObject state() throws JSONException {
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
              .put("signCount", key.signCount)
              .put("largeBlobSupported", key.largeBlobSupported)
              .put("largeBlobBytes", key.largeBlobBytes())
              .put("assetLinks", checkOf(entry.getKey())));
    }
    JSONObject last = new JSONObject();
    for (Map.Entry<String, JSONObject> entry : assetLinksChecks.entrySet()) {
      last.put(entry.getKey(), entry.getValue());
    }
    return new JSONObject()
        .put("e2eeAvailable", e2eeAvailable())
        .put("screenLock", screenLock())
        .put("largeBlob", largeBlob)
        .put(
            "assetLinks",
            new JSONObject()
                .put("mode", assetLinksMode)
                .put("fixtures", new JSONArray(assetLinksFixtures.keySet()))
                .put("last", last))
        .put("packages", packages)
        .put("history", new org.json.JSONArray(history));
  }
}

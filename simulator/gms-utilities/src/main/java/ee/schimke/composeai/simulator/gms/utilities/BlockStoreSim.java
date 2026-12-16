package ee.schimke.composeai.simulator.gms.utilities;

import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.PlayServices;
import ee.schimke.composeai.simulator.PlayServicesData;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Stateful simulation engine for Google Play services Block Store ({@code
 * com.google.android.gms.auth.blockstore}).
 *
 * <p>Maintains an in-memory per-package key-value byte store and E2EE availability flag, controlled
 * via the simulator {@code blockstore} command ({@code put}, {@code delete}, {@code e2ee}, {@code
 * clear}, {@code state}).
 */
public final class BlockStoreSim {

  public static final String DEFAULT_BYTES_DATA_KEY =
      "com.google.android.gms.auth.blockstore.DEFAULT_BYTES_DATA_KEY";
  private static final String BLOCKSTORE_CLIENT =
      "com.google.android.gms.auth.blockstore.BlockstoreClient";
  private static final String RETRIEVE_BYTES_RESPONSE =
      "com.google.android.gms.auth.blockstore.RetrieveBytesResponse";
  private static final String BLOCKSTORE_DATA =
      "com.google.android.gms.auth.blockstore.RetrieveBytesResponse$BlockstoreData";
  private static final String FALLBACK_PACKAGE = "default";

  static {
    PlayServices.registerSimulatedApi(BlockStoreSim::isBlockstoreClient);
  }

  static boolean isBlockstoreClient(Object api) {
    if (api == null) return false;
    for (Class<?> iface : api.getClass().getInterfaces()) {
      if (BLOCKSTORE_CLIENT.equals(iface.getName())) return true;
    }
    return false;
  }

  private static volatile BlockStoreSim active;

  private final Application app;
  private final Executor main;
  private final Map<String, Map<String, byte[]>> packages = new ConcurrentHashMap<>();
  /** Package → the keys stored with {@code setShouldBackupToCloud(true)}. */
  private final Map<String, java.util.Set<String>> cloudKeys = new ConcurrentHashMap<>();
  private volatile boolean e2eeAvailable = true;

  private BlockStoreSim(Application app, Executor main) {
    this.app = app;
    this.main = main;
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("blockstore");

  public static BlockStoreSim install(Application app) {
    BlockStoreSim existing = active;
    if (existing != null && existing.app == app) return existing;
    Handler handler = new Handler(Looper.getMainLooper());
    BlockStoreSim engine = new BlockStoreSim(app, handler::post);
    active = engine;
    PlayServicesData.register("blockstore", engine.store());
    return engine;
  }

  static BlockStoreSim installForTest(Executor main) {
    BlockStoreSim engine = new BlockStoreSim(null, main);
    active = engine;
    return engine;
  }

  public static BlockStoreSim current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static BlockStoreSim getOrCreate() {
    return getOrCreate(null);
  }

  /**
   * The engine, created with {@code context}'s application when the app reaches Block Store before
   * the session installs it (from {@code Application.onCreate}): so a launch-state entry without a
   * {@code package} is the app's, and the later {@link #install} keeps this engine and its data.
   */
  public static synchronized BlockStoreSim getOrCreate(android.content.Context context) {
    BlockStoreSim cur = active;
    if (cur != null) return cur;
    Application app = null;
    if (context != null) {
      android.content.Context appContext = context.getApplicationContext();
      if (appContext instanceof Application) app = (Application) appContext;
      else if (context instanceof Application) app = (Application) context;
    }
    BlockStoreSim created = new BlockStoreSim(app, GmsUtilitiesTasks.defaultMainExecutor());
    active = created;
    return created;
  }

  /** The app has asked for a Block Store client. */
  private volatile boolean used;

  /**
   * Whether the app has used Block Store this session, or the store holds entries of its own: its
   * control panel's "in use".
   */
  public boolean inUse() {
    if (used) return true;
    Map<String, byte[]> own = packages.get(defaultPackageName());
    return own != null && !own.isEmpty();
  }

  public boolean isEndToEndEncryptionAvailable() {
    return e2eeAvailable;
  }

  private String defaultPackageName() {
    if (app != null) {
      try {
        String pkg = app.getPackageName();
        if (pkg != null && !pkg.isEmpty()) return pkg;
      } catch (RuntimeException ignored) {
      }
    }
    return FALLBACK_PACKAGE;
  }

  private String normalizePackage(String pkg) {
    return pkg == null || pkg.isEmpty() ? defaultPackageName() : pkg;
  }

  private Map<String, byte[]> packageMap(String pkg) {
    return packages.computeIfAbsent(
        normalizePackage(pkg), k -> Collections.synchronizedMap(new LinkedHashMap<>()));
  }

  public void putBytes(String pkg, String key, byte[] bytes) {
    putBytes(pkg, key, bytes, false);
  }

  public void putBytes(String pkg, String key, byte[] bytes, boolean backupToCloud) {
    String effectiveKey = (key == null || key.isEmpty()) ? DEFAULT_BYTES_DATA_KEY : key;
    byte[] copy = bytes == null ? new byte[0] : Arrays.copyOf(bytes, bytes.length);
    packageMap(pkg).put(effectiveKey, copy);
    java.util.Set<String> cloud =
        cloudKeys.computeIfAbsent(normalizePackage(pkg), k -> ConcurrentHashMap.newKeySet());
    if (backupToCloud) cloud.add(effectiveKey);
    else cloud.remove(effectiveKey);
  }

  // --- Moving with the app's data ----------------------------------------------------------------

  PlayServicesData.Store store() {
    return new PlayServicesData.Store() {
      @Override
      public JSONObject save(PlayServicesData.Move move) throws JSONException {
        return BlockStoreSim.this.save(move);
      }

      @Override
      public void load(JSONObject saved) throws JSONException {
        BlockStoreSim.this.load(saved);
      }
    };
  }

  /**
   * What goes with the app's data on [move]: everything on a restart and a device-to-device
   * transfer; on a cloud restore or a reinstall (which restores from the cloud backup), only the
   * entries stored with {@code setShouldBackupToCloud(true)} while end-to-end encryption was
   * available.
   */
  JSONObject save(PlayServicesData.Move move) throws JSONException {
    JSONObject out = new JSONObject();
    boolean cloudOnly =
        move == PlayServicesData.Move.CLOUD || move == PlayServicesData.Move.REINSTALL;
    if (cloudOnly && !e2eeAvailable) return out;
    for (Map.Entry<String, Map<String, byte[]>> pkgEntry : packages.entrySet()) {
      java.util.Set<String> cloud = cloudKeys.getOrDefault(pkgEntry.getKey(), Collections.emptySet());
      JSONObject entries = new JSONObject();
      synchronized (pkgEntry.getValue()) {
        for (Map.Entry<String, byte[]> kv : pkgEntry.getValue().entrySet()) {
          if (cloudOnly && !cloud.contains(kv.getKey())) continue;
          entries.put(
              kv.getKey(),
              new JSONObject()
                  .put("base64", Base64.getEncoder().encodeToString(kv.getValue()))
                  .put("cloud", cloud.contains(kv.getKey())));
        }
      }
      if (entries.length() > 0) out.put(pkgEntry.getKey(), entries);
    }
    if (out.length() > 0) out = new JSONObject().put("packages", out).put("e2ee", e2eeAvailable);
    return out;
  }

  void load(JSONObject saved) throws JSONException {
    packages.clear();
    cloudKeys.clear();
    if (saved.has("e2ee")) e2eeAvailable = saved.getBoolean("e2ee");
    JSONObject pkgs = saved.optJSONObject("packages");
    if (pkgs == null) return;
    for (java.util.Iterator<String> it = pkgs.keys(); it.hasNext(); ) {
      String pkg = it.next();
      JSONObject entries = pkgs.getJSONObject(pkg);
      for (java.util.Iterator<String> keys = entries.keys(); keys.hasNext(); ) {
        String key = keys.next();
        JSONObject entry = entries.getJSONObject(key);
        putBytes(
            pkg,
            key,
            Base64.getDecoder().decode(entry.getString("base64")),
            entry.optBoolean("cloud", false));
      }
    }
  }

  public byte[] getBytes(String pkg, String key) {
    String effectiveKey = (key == null || key.isEmpty()) ? DEFAULT_BYTES_DATA_KEY : key;
    Map<String, byte[]> map = packages.get(normalizePackage(pkg));
    if (map == null) return null;
    byte[] val = map.get(effectiveKey);
    return val == null ? null : Arrays.copyOf(val, val.length);
  }

  /** Creates a simulated {@code com.google.android.gms.auth.blockstore.BlockstoreClient} proxy. */
  public Object createClient(ClassLoader loader, String packageName) {
    used = true;
    String pkg = normalizePackage(packageName);
    try {
      Class<?> iface = Class.forName(BLOCKSTORE_CLIENT, false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = args == null ? new Object[0] : args;
            switch (name) {
              case "toString":
                return "SimulatedBlockstoreClient(" + pkg + ")";
              case "hashCode":
                return System.identityHashCode(p);
              case "equals":
                return safeArgs.length == 1 && p == safeArgs[0];
              case "storeBytes":
                return handleStoreBytes(loader, pkg, safeArgs.length > 0 ? safeArgs[0] : null);
              case "retrieveBytes":
                if (safeArgs.length == 0) {
                  return handleRetrieveDefaultBytes(loader, pkg);
                }
                return handleRetrieveBytes(loader, pkg, safeArgs[0]);
              case "deleteBytes":
                return handleDeleteBytes(loader, pkg, safeArgs.length > 0 ? safeArgs[0] : null);
              case "isEndToEndEncryptionAvailable":
                return handleIsE2eeAvailable(loader);
              default:
                return defaultReturn(method.getReturnType(), loader);
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object handleStoreBytes(ClassLoader loader, String pkg, Object storeBytesData) {
    Exception psErr = GmsUtilitiesTasks.playServicesError(loader, "Blockstore.API");
    if (psErr != null) return GmsUtilitiesTasks.deferredFailure(loader, main, psErr);
    if (storeBytesData == null) {
      return GmsUtilitiesTasks.deferredFailure(
          loader,
          main,
          GmsUtilitiesTasks.apiException(
              loader, GmsUtilitiesTasks.STATUS_ERROR, "StoreBytesData must not be null"));
    }
    byte[] bytes = invokeBytes(storeBytesData, "getBytes");
    String key = invokeString(storeBytesData, "getKey");
    if (bytes == null) bytes = new byte[0];
    boolean cloud = invokeBoolean(storeBytesData, "shouldBackupToCloud");
    // The check and the write under the app's map lock (the synchronized map's own mutex), so two
    // concurrent stores of new keys cannot both pass the entry limit.
    synchronized (packageMap(pkg)) {
      String refused = refusal(pkg, key, bytes);
      if (refused != null) {
        int status =
            refused.startsWith("MAX_SIZE") ? STATUS_MAX_SIZE_EXCEEDED : STATUS_TOO_MANY_ENTRIES;
        return GmsUtilitiesTasks.deferredFailure(
            loader, main, GmsUtilitiesTasks.apiException(loader, status, refused));
      }
      if (bytes.length == 0) {
        // Empty bytes delete the entry, as Play services 26.48 does; the answer is still 0.
        deleteKey(pkg, key);
      } else {
        putBytes(pkg, key, bytes, cloud);
      }
    }
    return GmsUtilitiesTasks.deferredResult(loader, main, Integer.valueOf(bytes.length));
  }

  /** {@code BlockstoreStatusCodes.MAX_SIZE_EXCEEDED}. */
  static final int STATUS_MAX_SIZE_EXCEEDED = 40000;
  /** {@code BlockstoreStatusCodes.TOO_MANY_ENTRIES}. */
  static final int STATUS_TOO_MANY_ENTRIES = 40001;
  /** The most an entry holds: its key's length and its bytes together, as Play services counts. */
  static final int MAX_ENTRY_SIZE = 4096;
  /** The most entries an app keeps, the default key's among them. */
  static final int MAX_ENTRIES = 16;

  /**
   * Why Play services 26.48 refuses to store [bytes] under [key] for [pkg] (checked on an
   * emulator), or null: an explicit key's length plus the bytes over {@link #MAX_ENTRY_SIZE}
   * ("MAX_SIZE_EXCEEDED. Max size allowed: 4096"; the default key is not counted), or a new key
   * past {@link #MAX_ENTRIES} ("TOO_MANY_ENTRIES. Max entries allowed: 16").
   */
  String refusal(String pkg, String key, byte[] bytes) {
    // The client library names the default entry DEFAULT_BYTES_DATA_KEY; Play services doesn't
    // count that name.
    int keyLength =
        key == null || key.isEmpty() || DEFAULT_BYTES_DATA_KEY.equals(key) ? 0 : key.length();
    if (keyLength + bytes.length > MAX_ENTRY_SIZE) {
      return "MAX_SIZE_EXCEEDED. Max size allowed: " + MAX_ENTRY_SIZE;
    }
    String effectiveKey = keyLength == 0 ? DEFAULT_BYTES_DATA_KEY : key;
    Map<String, byte[]> entries = packageMap(pkg);
    if (bytes.length > 0 && !entries.containsKey(effectiveKey) && entries.size() >= MAX_ENTRIES) {
      return "TOO_MANY_ENTRIES. Max entries allowed: " + MAX_ENTRIES;
    }
    return null;
  }

  /** Deletes [pkg]'s entry [key] (the default key's when empty). */
  private void deleteKey(String pkg, String key) {
    String effectiveKey = (key == null || key.isEmpty()) ? DEFAULT_BYTES_DATA_KEY : key;
    packageMap(pkg).remove(effectiveKey);
    java.util.Set<String> cloud = cloudKeys.get(normalizePackage(pkg));
    if (cloud != null) cloud.remove(effectiveKey);
  }

  private Object handleRetrieveDefaultBytes(ClassLoader loader, String pkg) {
    Exception psErr = GmsUtilitiesTasks.playServicesError(loader, "Blockstore.API");
    if (psErr != null) return GmsUtilitiesTasks.deferredFailure(loader, main, psErr);
    byte[] val = getBytes(pkg, DEFAULT_BYTES_DATA_KEY);
    return GmsUtilitiesTasks.deferredResult(loader, main, val != null ? val : new byte[0]);
  }

  private Object handleRetrieveBytes(ClassLoader loader, String pkg, Object request) {
    Exception psErr = GmsUtilitiesTasks.playServicesError(loader, "Blockstore.API");
    if (psErr != null) return GmsUtilitiesTasks.deferredFailure(loader, main, psErr);

    boolean retrieveAll = invokeBoolean(request, "getRetrieveAll");
    List<String> keys = invokeStringList(request, "getKeys");

    Map<String, byte[]> matched = new LinkedHashMap<>();
    Map<String, byte[]> map = packages.get(normalizePackage(pkg));
    if (map != null) {
      synchronized (map) {
        if (retrieveAll) {
          for (Map.Entry<String, byte[]> entry : map.entrySet()) {
            matched.put(
                entry.getKey(), Arrays.copyOf(entry.getValue(), entry.getValue().length));
          }
        } else {
          for (String k : keys) {
            byte[] val = map.get(k);
            if (val != null) {
              matched.put(k, Arrays.copyOf(val, val.length));
            }
          }
        }
      }
    }

    Object response = buildRetrieveBytesResponse(loader, matched);
    if (response == null) {
      return GmsUtilitiesTasks.deferredFailure(
          loader,
          main,
          GmsUtilitiesTasks.apiException(
              loader,
              GmsUtilitiesTasks.STATUS_ERROR,
              "Failed to construct RetrieveBytesResponse"));
    }
    return GmsUtilitiesTasks.deferredResult(loader, main, response);
  }

  private Object handleDeleteBytes(ClassLoader loader, String pkg, Object request) {
    Exception psErr = GmsUtilitiesTasks.playServicesError(loader, "Blockstore.API");
    if (psErr != null) return GmsUtilitiesTasks.deferredFailure(loader, main, psErr);

    boolean deleteAll =
        invokeBoolean(request, "getDeleteAll") || invokeBoolean(request, "isDeleteAll");
    List<String> keys = invokeStringList(request, "getKeys");
    boolean deleted = false;
    Map<String, byte[]> map = packages.get(normalizePackage(pkg));
    if (map != null) {
      synchronized (map) {
        if (deleteAll) {
          deleted = !map.isEmpty();
          map.clear();
        } else {
          for (String k : keys) {
            if (map.remove(k) != null) deleted = true;
          }
        }
      }
    }
    return GmsUtilitiesTasks.deferredResult(loader, main, Boolean.valueOf(deleted));
  }

  private Object handleIsE2eeAvailable(ClassLoader loader) {
    Exception psErr = GmsUtilitiesTasks.playServicesError(loader, "Blockstore.API");
    if (psErr != null) return GmsUtilitiesTasks.deferredFailure(loader, main, psErr);
    return GmsUtilitiesTasks.deferredResult(loader, main, Boolean.valueOf(e2eeAvailable));
  }

  private static Object buildRetrieveBytesResponse(
      ClassLoader loader, Map<String, byte[]> matched) {
    try {
      Class<?> responseCls = Class.forName(RETRIEVE_BYTES_RESPONSE, false, loader);
      Class<?> dataCls = Class.forName(BLOCKSTORE_DATA, false, loader);

      List<Object> dataList = new ArrayList<>();
      Map<String, Object> dataMap = new LinkedHashMap<>();
      for (Map.Entry<String, byte[]> entry : matched.entrySet()) {
        Object blockData = newBlockstoreData(dataCls, entry.getValue(), entry.getKey());
        dataList.add(blockData);
        dataMap.put(entry.getKey(), blockData);
      }

      // Real Play services RetrieveBytesResponse(Bundle, List<BlockstoreData>)
      try {
        Constructor<?> ctor = responseCls.getDeclaredConstructor(Bundle.class, List.class);
        ctor.setAccessible(true);
        Bundle bundle = null;
        try {
          bundle = new Bundle();
        } catch (RuntimeException ignored) {
          // Plain JVM android.jar stub throws "Stub!"; pass null bundle.
        }
        return ctor.newInstance(bundle, dataList);
      } catch (NoSuchMethodException ignored) {
      }

      // Fallback RetrieveBytesResponse(Map<String, BlockstoreData>)
      Constructor<?> mapCtor = responseCls.getDeclaredConstructor(Map.class);
      mapCtor.setAccessible(true);
      return mapCtor.newInstance(dataMap);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object newBlockstoreData(Class<?> dataCls, byte[] bytes, String key)
      throws ReflectiveOperationException {
    try {
      Constructor<?> ctor = dataCls.getDeclaredConstructor(byte[].class, String.class);
      ctor.setAccessible(true);
      return ctor.newInstance(bytes, key);
    } catch (NoSuchMethodException ignored) {
      Constructor<?> ctor = dataCls.getDeclaredConstructor(byte[].class);
      ctor.setAccessible(true);
      return ctor.newInstance((Object) bytes);
    }
  }

  private static byte[] invokeBytes(Object target, String method) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(method);
      m.setAccessible(true);
      Object res = m.invoke(target);
      return res instanceof byte[] ? (byte[]) res : null;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static String invokeString(Object target, String method) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(method);
      m.setAccessible(true);
      Object res = m.invoke(target);
      return res instanceof String ? (String) res : null;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static boolean invokeBoolean(Object target, String method) {
    if (target == null) return false;
    try {
      Method m = target.getClass().getMethod(method);
      m.setAccessible(true);
      Object res = m.invoke(target);
      return res instanceof Boolean && (Boolean) res;
    } catch (ReflectiveOperationException e) {
      return false;
    }
  }

  private static List<String> invokeStringList(Object target, String method) {
    if (target == null) return Collections.emptyList();
    try {
      Method m = target.getClass().getMethod(method);
      m.setAccessible(true);
      Object res = m.invoke(target);
      if (res instanceof List<?>) {
        List<String> out = new ArrayList<>();
        for (Object item : (List<?>) res) {
          if (item instanceof String) out.add((String) item);
        }
        return out;
      }
      return Collections.emptyList();
    } catch (ReflectiveOperationException e) {
      return Collections.emptyList();
    }
  }

  private Object defaultReturn(Class<?> returnType, ClassLoader loader) {
    if ("com.google.android.gms.tasks.Task".equals(returnType.getName())) {
      Exception psErr = GmsUtilitiesTasks.playServicesError(loader, "Blockstore.API");
      if (psErr != null) return GmsUtilitiesTasks.deferredFailure(loader, main, psErr);
      return GmsUtilitiesTasks.deferredResult(loader, main, null);
    }
    if (returnType == boolean.class) return false;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    return null;
  }

  /**
   * Handles the simulator {@code blockstore} control command:
   *
   * <ul>
   *   <li>{@code action: "put"} with {@code key} (optional, defaults to {@link
   *       #DEFAULT_BYTES_DATA_KEY}), {@code value} (UTF-8) or {@code base64}, optional {@code
   *       package}
   *   <li>{@code action: "delete"} with {@code key} (or {@code all: true} / omitted key to delete
   *       all entries for the package), optional {@code package}
   *   <li>{@code action: "e2ee"} (or top-level {@code e2ee: boolean}) to toggle E2EE availability
   *   <li>{@code action: "clear"} to clear entries (for {@code package} if specified, or all
   *       packages and reset {@code e2eeAvailable = true})
   *   <li>{@code action: "state"} (or empty) to inspect stored keys and E2EE status
   * </ul>
   */
  public JSONObject command(JSONObject c) throws JSONException {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
    String action = c.optString("action", "").trim().toLowerCase(Locale.ROOT);
    String pkg = c.has("package") ? c.getString("package") : defaultPackageName();

    if (c.has("e2ee")) {
      e2eeAvailable = c.getBoolean("e2ee");
    }

    switch (action) {
      case "put":
        {
          String key = c.optString("key", DEFAULT_BYTES_DATA_KEY);
          byte[] bytes;
          if (c.has("base64")) {
            bytes = Base64.getDecoder().decode(c.getString("base64"));
          } else if (c.has("value")) {
            bytes = c.getString("value").getBytes(StandardCharsets.UTF_8);
          } else {
            bytes = new byte[0];
          }
          putBytes(pkg, key, bytes, c.optBoolean("cloud", false));
          return describe();
        }
      case "delete":
        {
          Map<String, byte[]> map = packages.get(normalizePackage(pkg));
          if (map != null) {
            if (c.optBoolean("all", false) || !c.has("key")) {
              map.clear();
            } else {
              map.remove(c.getString("key"));
            }
          }
          return describe();
        }
      case "e2ee":
        {
          if (c.has("available")) {
            e2eeAvailable = c.getBoolean("available");
          } else if (c.has("value")) {
            e2eeAvailable = c.getBoolean("value");
          }
          return describe();
        }
      case "clear":
        {
          if (c.has("package")) {
            packages.remove(normalizePackage(c.getString("package")));
          } else {
            packages.clear();
            e2eeAvailable = true;
          }
          return describe();
        }
      case "state":
      case "":
        return describe();
      default:
        throw new IllegalArgumentException("Unknown blockstore action: " + action);
    }
  }

  public JSONObject describe() throws JSONException {
    JSONObject pkgsJson = new JSONObject();
    int totalEntries = 0;
    for (Map.Entry<String, Map<String, byte[]>> pkgEntry : packages.entrySet()) {
      JSONObject entries = new JSONObject();
      Map<String, byte[]> map = pkgEntry.getValue();
      synchronized (map) {
        for (Map.Entry<String, byte[]> kv : map.entrySet()) {
          entries.put(kv.getKey(), Base64.getEncoder().encodeToString(kv.getValue()));
          totalEntries++;
        }
      }
      pkgsJson.put(pkgEntry.getKey(), entries);
    }
    return new JSONObject()
        .put("e2eeAvailable", e2eeAvailable)
        .put("entryCount", totalEntries)
        .put("packages", pkgsJson);
  }
}

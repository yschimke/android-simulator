package ee.schimke.composeai.simulator.inspect;

import android.content.Context;
import android.content.SharedPreferences;
import ee.schimke.composeai.simulator.AppFrameworks;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Control-channel inspector and live editor for an app's {@link SharedPreferences}, Jetpack
 * Preferences DataStore ({@code files/datastore/*.preferences_pb}), and Jetpack Proto DataStore
 * ({@code files/datastore/*.pb}).
 *
 * <p>Reads and mutates {@code SharedPreferences} through {@link Context#getSharedPreferences} so
 * live in-memory caches and {@link SharedPreferences.OnSharedPreferenceChangeListener}s observe
 * edits immediately. Decodes and edits Preferences DataStore {@code PreferencesProto} and arbitrary
 * Proto DataStore wire messages directly with zero external dependencies, with optional reflective
 * {@code parseFrom(byte[])} pretty-printing when {@code protoClass} is provided.
 *
 * <p>A cross-platform framework's own stores are offered only for an app built with it ({@link
 * AppFrameworks}): a React Native app's MMKV stores ({@code files/mmkv/}, {@link MmkvFiles}) are
 * listed as {@code mmkv} and read with {@code store: "mmkv"}, read-only. {@code list} names the
 * framework it found.
 */
public final class PrefsInspector {

  private PrefsInspector() {}

  public static JSONObject command(Context context, JSONObject c)
      throws IOException, JSONException {
    String op = c.optString("op", "list").trim();
    if ("list".equals(op)) {
      return list(context);
    }
    StoreKind store = resolveStore(context, c);
    switch (op) {
      case "get":
        return switch (store) {
          case SHARED_PREFS -> getPrefs(context, c);
          case PREFERENCES_DATASTORE -> getDataStore(context, c);
          case PROTO_DATASTORE -> getProtoDataStore(context, c);
          case MMKV -> getMmkv(context, c);
        };
      case "set":
        return switch (store) {
          case SHARED_PREFS -> setPref(context, c);
          case PREFERENCES_DATASTORE -> setDataStore(context, c);
          case PROTO_DATASTORE -> setProtoDataStore(context, c);
          case MMKV -> throw readOnlyMmkv();
        };
      case "remove":
        return switch (store) {
          case SHARED_PREFS -> removePref(context, c);
          case PREFERENCES_DATASTORE -> removeDataStore(context, c);
          case PROTO_DATASTORE -> removeProtoDataStore(context, c);
          case MMKV -> throw readOnlyMmkv();
        };
      case "clear":
        return switch (store) {
          case SHARED_PREFS -> clearPrefs(context, c);
          case PREFERENCES_DATASTORE -> clearDataStore(context, c);
          case PROTO_DATASTORE -> clearProtoDataStore(context, c);
          case MMKV -> throw readOnlyMmkv();
        };
      default:
        throw new IllegalArgumentException(
            "unknown prefs op: " + op + " (expected list|get|set|remove|clear)");
    }
  }

  /**
   * The {@code datastore} command: every Preferences DataStore file ({@code
   * files/datastore/*.preferences_pb}) decoded to JSON, or the one {@code name} names. Each entry is
   * a key's {@code type} and {@code value}. {@code prefs} edits them.
   */
  public static JSONObject datastore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.optString("name", "").trim();
    if (!name.isEmpty()) return getDataStore(context, new JSONObject().put("name", name));
    JSONObject all = new JSONObject();
    for (String store : dataStoreNames(context)) {
      all.put(
          store,
          getDataStore(context, new JSONObject().put("name", store)).getJSONObject("entries"));
    }
    return new JSONObject()
        .put("dataStores", all)
        .put("dir", new File(context.getFilesDir(), "datastore").getAbsolutePath());
  }

  private enum StoreKind {
    SHARED_PREFS,
    PREFERENCES_DATASTORE,
    PROTO_DATASTORE,
    /** React Native's MMKV stores, read-only; only for a React Native app. */
    MMKV,
  }

  private static StoreKind resolveStore(Context context, JSONObject c) {
    String explicit = c.optString("store", "").trim().toLowerCase(Locale.ROOT);
    if ("mmkv".equals(explicit)) return StoreKind.MMKV;
    if ("proto".equals(explicit) || "protodatastore".equals(explicit)) {
      return StoreKind.PROTO_DATASTORE;
    }
    if ("datastore".equals(explicit) || "preferencesdatastore".equals(explicit)) {
      return StoreKind.PREFERENCES_DATASTORE;
    }
    if ("sharedprefs".equals(explicit) || "sharedpreferences".equals(explicit)) {
      return StoreKind.SHARED_PREFS;
    }
    String name = c.optString("name", "").trim();
    if (name.endsWith(".preferences_pb")) return StoreKind.PREFERENCES_DATASTORE;
    if (name.endsWith(".pb") || c.has("field") || c.has("protoClass")) {
      return StoreKind.PROTO_DATASTORE;
    }
    // Auto-detect if a file with that name exists in files/datastore/
    if (!name.isEmpty()) {
      File dsDir = new File(context.getFilesDir(), "datastore");
      if (new File(dsDir, name + ".preferences_pb").isFile()) {
        return StoreKind.PREFERENCES_DATASTORE;
      }
      if (new File(dsDir, name + ".pb").isFile() || new File(dsDir, name).isFile()) {
        return StoreKind.PROTO_DATASTORE;
      }
    }
    return StoreKind.SHARED_PREFS;
  }

  private static JSONObject list(Context context) throws JSONException {
    JSONArray prefs = new JSONArray();
    for (String name : sharedPrefNames(context)) prefs.put(name);
    JSONArray ds = new JSONArray();
    for (String name : dataStoreNames(context)) ds.put(name);
    JSONArray proto = new JSONArray();
    for (String name : protoDataStoreNames(context)) proto.put(name);
    JSONObject detected = new JSONObject();
    for (Map.Entry<String, DataStoreRegistry.LiveEntry> e :
        DataStoreRegistry.allByName().entrySet()) {
      if (e.getValue().valueClass() != null) {
        detected.put(e.getKey(), e.getValue().valueClass().getName());
      }
    }
    JSONObject out = new JSONObject();
    out.put("sharedPreferences", prefs);
    out.put("dataStores", ds);
    out.put("protoDataStores", proto);
    if (detected.length() > 0) out.put("detectedSchemas", detected);
    String framework = AppFrameworks.of(context);
    if (framework != null) out.put("framework", framework);
    // A framework's own stores, only for an app built with it.
    if (AppFrameworks.REACT_NATIVE.equals(framework)) {
      JSONArray mmkv = new JSONArray();
      for (String name : MmkvFiles.names(MmkvFiles.dir(context.getFilesDir()))) mmkv.put(name);
      out.put("mmkv", mmkv);
    }
    return out;
  }

  // ---- MMKV (React Native) ----

  private static JSONObject getMmkv(Context context, JSONObject c)
      throws IOException, JSONException {
    if (!AppFrameworks.is(context, AppFrameworks.REACT_NATIVE)) {
      throw new IllegalArgumentException("prefs: MMKV stores are offered for React Native apps");
    }
    return MmkvFiles.read(MmkvFiles.dir(context.getFilesDir()), c.optString("name", "").trim());
  }

  private static IllegalArgumentException readOnlyMmkv() {
    return new IllegalArgumentException(
        "prefs: MMKV stores are read-only here (MMKV's native code has the file mapped)");
  }

  // ---- SharedPreferences ----

  private static JSONObject getPrefs(Context context, JSONObject c) throws JSONException {
    String name = c.optString("name", "").trim();
    String key = c.optString("key", "").trim();
    if (name.isEmpty()) {
      JSONObject all = new JSONObject();
      for (String prefName : sharedPrefNames(context)) {
        all.put(
            prefName, dumpSharedPrefs(context.getSharedPreferences(prefName, Context.MODE_PRIVATE)));
      }
      return new JSONObject().put("sharedPreferences", all);
    }
    SharedPreferences sp = context.getSharedPreferences(name, Context.MODE_PRIVATE);
    if (!key.isEmpty()) {
      Map<String, ?> map = sp.getAll();
      JSONObject out = new JSONObject().put("name", name).put("key", key);
      out.put("exists", map.containsKey(key));
      if (map.containsKey(key)) {
        out.put("value", toJsonValue(map.get(key)));
        out.put("type", typeOf(map.get(key)));
      }
      return out;
    }
    return new JSONObject().put("name", name).put("entries", dumpSharedPrefs(sp));
  }

  private static JSONObject setPref(Context context, JSONObject c) throws JSONException {
    String name = c.getString("name");
    String key = c.getString("key");
    if (!c.has("value") || c.isNull("value")) {
      return removePref(context, c);
    }
    Object raw = c.get("value");
    String type = c.optString("type", "").trim().toLowerCase(Locale.ROOT);
    SharedPreferences sp = context.getSharedPreferences(name, Context.MODE_PRIVATE);
    SharedPreferences.Editor ed = sp.edit();
    applySharedPrefPut(ed, key, raw, type);
    ed.commit();
    return getPrefs(context, new JSONObject().put("name", name).put("key", key));
  }

  private static JSONObject removePref(Context context, JSONObject c) throws JSONException {
    String name = c.getString("name");
    String key = c.getString("key");
    SharedPreferences sp = context.getSharedPreferences(name, Context.MODE_PRIVATE);
    sp.edit().remove(key).commit();
    return new JSONObject().put("name", name).put("removed", key);
  }

  private static JSONObject clearPrefs(Context context, JSONObject c) throws JSONException {
    String name = c.getString("name");
    SharedPreferences sp = context.getSharedPreferences(name, Context.MODE_PRIVATE);
    sp.edit().clear().commit();
    return new JSONObject().put("name", name).put("cleared", true);
  }

  private static void applySharedPrefPut(
      SharedPreferences.Editor ed, String key, Object raw, String explicitType)
      throws JSONException {
    if ("boolean".equals(explicitType)
        || "bool".equals(explicitType)
        || (explicitType.isEmpty() && raw instanceof Boolean)) {
      boolean v = raw instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(raw));
      ed.putBoolean(key, v);
    } else if ("int".equals(explicitType) || (explicitType.isEmpty() && raw instanceof Integer)) {
      int v = raw instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(raw));
      ed.putInt(key, v);
    } else if ("long".equals(explicitType) || (explicitType.isEmpty() && raw instanceof Long)) {
      long v = raw instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(raw));
      ed.putLong(key, v);
    } else if ("float".equals(explicitType)
        || (explicitType.isEmpty() && (raw instanceof Float || raw instanceof Double))) {
      float v = raw instanceof Number n ? n.floatValue() : Float.parseFloat(String.valueOf(raw));
      ed.putFloat(key, v);
    } else if ("stringset".equals(explicitType)
        || (explicitType.isEmpty() && raw instanceof JSONArray)) {
      Set<String> set = new LinkedHashSet<>();
      if (raw instanceof JSONArray arr) {
        for (int i = 0; i < arr.length(); i++) set.add(String.valueOf(arr.get(i)));
      } else {
        set.add(String.valueOf(raw));
      }
      ed.putStringSet(key, set);
    } else {
      ed.putString(key, String.valueOf(raw));
    }
  }

  private static JSONObject dumpSharedPrefs(SharedPreferences sp) throws JSONException {
    JSONObject out = new JSONObject();
    for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
      JSONObject entry = new JSONObject();
      entry.put("type", typeOf(e.getValue()));
      entry.put("value", toJsonValue(e.getValue()));
      out.put(e.getKey(), entry);
    }
    return out;
  }

  private static List<String> sharedPrefNames(Context context) {
    File dir = new File(context.getApplicationInfo().dataDir, "shared_prefs");
    File[] files = dir.listFiles((d, name) -> name.endsWith(".xml"));
    if (files == null || files.length == 0) return Collections.emptyList();
    List<String> names = new ArrayList<>(files.length);
    for (File f : files) {
      String n = f.getName();
      names.add(n.substring(0, n.length() - 4));
    }
    Collections.sort(names);
    return names;
  }

  // ---- Jetpack Preferences DataStore (.preferences_pb) ----

  private static List<String> dataStoreNames(Context context) {
    File dir = new File(context.getFilesDir(), "datastore");
    File[] files = dir.listFiles((d, name) -> name.endsWith(".preferences_pb"));
    if (files == null || files.length == 0) return Collections.emptyList();
    List<String> names = new ArrayList<>(files.length);
    for (File f : files) {
      String n = f.getName();
      names.add(n.substring(0, n.length() - ".preferences_pb".length()));
    }
    Collections.sort(names);
    return names;
  }

  private static File dataStoreFile(Context context, String name) {
    String fileName = name.endsWith(".preferences_pb") ? name : name + ".preferences_pb";
    return new File(new File(context.getFilesDir(), "datastore"), fileName);
  }

  private static JSONObject getDataStore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.getString("name");
    File file = dataStoreFile(context, name);
    Map<String, DsValue> map =
        file.isFile()
            ? decodePreferencesProto(Files.readAllBytes(file.toPath()))
            : new LinkedHashMap<>();
    JSONObject entries = new JSONObject();
    for (Map.Entry<String, DsValue> e : map.entrySet()) {
      entries.put(
          e.getKey(),
          new JSONObject()
              .put("type", e.getValue().type)
              .put("value", toJsonValue(e.getValue().value)));
    }
    return new JSONObject().put("name", name).put("store", "datastore").put("entries", entries);
  }

  private static JSONObject setDataStore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.getString("name");
    String key = c.getString("key");
    File file = dataStoreFile(context, name);
    Map<String, DsValue> map =
        file.isFile()
            ? decodePreferencesProto(Files.readAllBytes(file.toPath()))
            : new LinkedHashMap<>();
    if (!c.has("value") || c.isNull("value")) {
      map.remove(key);
    } else {
      Object raw = c.get("value");
      String explicit = c.optString("type", "").trim().toLowerCase(Locale.ROOT);
      map.put(key, toDsValue(raw, explicit));
    }
    File parent = file.getParentFile();
    if (parent != null) parent.mkdirs();
    byte[] updated = encodePreferencesProto(map);
    Files.write(file.toPath(), updated);
    boolean liveUpdated = DataStoreRegistry.tryLiveUpdate(file, updated);
    return getDataStore(context, new JSONObject().put("name", name))
        .put("liveUpdated", liveUpdated);
  }

  private static JSONObject removeDataStore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.getString("name");
    String key = c.getString("key");
    File file = dataStoreFile(context, name);
    boolean liveUpdated = false;
    if (file.isFile()) {
      Map<String, DsValue> map = decodePreferencesProto(Files.readAllBytes(file.toPath()));
      map.remove(key);
      byte[] updated = encodePreferencesProto(map);
      Files.write(file.toPath(), updated);
      liveUpdated = DataStoreRegistry.tryLiveUpdate(file, updated);
    }
    return new JSONObject()
        .put("name", name)
        .put("store", "datastore")
        .put("removed", key)
        .put("liveUpdated", liveUpdated);
  }

  private static JSONObject clearDataStore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.getString("name");
    File file = dataStoreFile(context, name);
    boolean liveUpdated = false;
    if (file.isFile()) {
      Files.write(file.toPath(), new byte[0]);
      liveUpdated = DataStoreRegistry.tryLiveUpdate(file, new byte[0]);
    }
    return new JSONObject()
        .put("name", name)
        .put("store", "datastore")
        .put("cleared", true)
        .put("liveUpdated", liveUpdated);
  }

  // ---- Jetpack Proto DataStore (.pb) ----

  private static List<String> protoDataStoreNames(Context context) {
    File dir = new File(context.getFilesDir(), "datastore");
    File[] files =
        dir.listFiles(
            (d, name) ->
                !name.endsWith(".preferences_pb")
                    && !name.endsWith(".tmp")
                    && new File(d, name).isFile());
    if (files == null || files.length == 0) return Collections.emptyList();
    List<String> names = new ArrayList<>(files.length);
    for (File f : files) names.add(f.getName());
    Collections.sort(names);
    return names;
  }

  private static File protoDataStoreFile(Context context, String name) {
    File dir = new File(context.getFilesDir(), "datastore");
    File exact = new File(dir, name);
    if (exact.isFile() || name.endsWith(".pb")) return exact;
    File withPb = new File(dir, name + ".pb");
    return withPb.isFile() ? withPb : exact;
  }

  private static JSONObject getProtoDataStore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.getString("name");
    File file = protoDataStoreFile(context, name);
    byte[] bytes = file.isFile() ? Files.readAllBytes(file.toPath()) : new byte[0];
    Class<?> protoCls = resolveProtoClass(context, file, c.optString("protoClass", "").trim());
    ProtoSchema.MessageSchema schema = protoCls != null ? ProtoSchema.introspect(protoCls) : null;

    JSONObject out = new JSONObject();
    out.put("name", file.getName());
    out.put("store", "proto");
    out.put("exists", file.isFile());
    if (protoCls != null) out.put("protoClass", protoCls.getName());
    if (schema != null) {
      out.put("proto", ProtoSchema.decodeWithSchema(bytes, schema));
    } else {
      out.put("proto", ProtoWire.decodeToJson(bytes));
    }
    if (protoCls != null && bytes.length > 0) {
      String parsed = tryReflectiveParseFrom(protoCls, bytes);
      if (parsed != null) out.put("protoToString", parsed);
    }
    return out;
  }

  private static JSONObject setProtoDataStore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.getString("name");
    String field = c.optString("field", c.optString("key", "")).trim();
    File file = protoDataStoreFile(context, name);
    Class<?> protoCls = resolveProtoClass(context, file, c.optString("protoClass", "").trim());
    ProtoSchema.MessageSchema schema = protoCls != null ? ProtoSchema.introspect(protoCls) : null;
    byte[] existing = file.isFile() ? Files.readAllBytes(file.toPath()) : new byte[0];
    byte[] updated;
    if (!c.has("value") || c.isNull("value")) {
      String numericPath = ProtoSchema.resolveNumericPath(schema, field);
      updated = ProtoWire.removeFieldPath(existing, numericPath);
    } else {
      Object val = c.get("value");
      String type = c.optString("type", "").trim();
      ProtoSchema.ResolvedEdit edit = ProtoSchema.resolveEdit(schema, field, val, type);
      updated = ProtoWire.setFieldPath(existing, edit.numericPath(), edit.coercedValue(), edit.protoType());
    }
    File parent = file.getParentFile();
    if (parent != null) parent.mkdirs();
    Files.write(file.toPath(), updated);
    boolean liveUpdated = DataStoreRegistry.tryLiveUpdate(file, updated);
    JSONObject resp =
        getProtoDataStore(
            context,
            new JSONObject()
                .put("name", file.getName())
                .put("protoClass", protoCls == null ? "" : protoCls.getName()));
    resp.put("liveUpdated", liveUpdated);
    return resp;
  }

  private static JSONObject removeProtoDataStore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.getString("name");
    String field = c.optString("field", c.optString("key", "")).trim();
    File file = protoDataStoreFile(context, name);
    Class<?> protoCls = resolveProtoClass(context, file, c.optString("protoClass", "").trim());
    ProtoSchema.MessageSchema schema = protoCls != null ? ProtoSchema.introspect(protoCls) : null;
    String numericPath = ProtoSchema.resolveNumericPath(schema, field);
    boolean liveUpdated = false;
    if (file.isFile()) {
      byte[] updated = ProtoWire.removeFieldPath(Files.readAllBytes(file.toPath()), numericPath);
      Files.write(file.toPath(), updated);
      liveUpdated = DataStoreRegistry.tryLiveUpdate(file, updated);
    }
    return new JSONObject()
        .put("name", file.getName())
        .put("store", "proto")
        .put("removedField", field)
        .put("liveUpdated", liveUpdated);
  }

  private static JSONObject clearProtoDataStore(Context context, JSONObject c)
      throws IOException, JSONException {
    String name = c.getString("name");
    File file = protoDataStoreFile(context, name);
    boolean liveUpdated = false;
    if (file.isFile()) {
      Files.write(file.toPath(), new byte[0]);
      liveUpdated = DataStoreRegistry.tryLiveUpdate(file, new byte[0]);
    }
    return new JSONObject()
        .put("name", file.getName())
        .put("store", "proto")
        .put("cleared", true)
        .put("liveUpdated", liveUpdated);
  }

  private static Class<?> resolveProtoClass(Context context, File file, String explicitClassName) {
    if (explicitClassName != null && !explicitClassName.isEmpty()) {
      try {
        ClassLoader cl =
            context != null ? context.getClassLoader() : PrefsInspector.class.getClassLoader();
        return Class.forName(explicitClassName, false, cl);
      } catch (Throwable ignored) {
        return null;
      }
    }
    DataStoreRegistry.LiveEntry entry = DataStoreRegistry.find(file);
    return entry != null ? entry.valueClass() : null;
  }

  private static String tryReflectiveParseFrom(Class<?> cls, byte[] bytes) {
    try {
      Method parseFrom = cls.getMethod("parseFrom", byte[].class);
      Object msg = parseFrom.invoke(null, (Object) bytes);
      return msg == null ? null : msg.toString();
    } catch (Throwable ignored) {
      return null;
    }
  }

  // ---- Shared value helpers ----

  private static DsValue toDsValue(Object raw, String explicit) throws JSONException {
    if ("boolean".equals(explicit)
        || "bool".equals(explicit)
        || (explicit.isEmpty() && raw instanceof Boolean)) {
      return new DsValue(
          "boolean", raw instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(raw)));
    }
    if ("int".equals(explicit) || (explicit.isEmpty() && raw instanceof Integer)) {
      return new DsValue(
          "int", raw instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(raw)));
    }
    if ("long".equals(explicit) || (explicit.isEmpty() && raw instanceof Long)) {
      return new DsValue(
          "long", raw instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(raw)));
    }
    if ("float".equals(explicit)) {
      return new DsValue(
          "float",
          raw instanceof Number n ? n.floatValue() : Float.parseFloat(String.valueOf(raw)));
    }
    if ("double".equals(explicit) || (explicit.isEmpty() && raw instanceof Double)) {
      return new DsValue(
          "double",
          raw instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(raw)));
    }
    if ("stringset".equals(explicit) || (explicit.isEmpty() && raw instanceof JSONArray)) {
      Set<String> set = new LinkedHashSet<>();
      if (raw instanceof JSONArray arr) {
        for (int i = 0; i < arr.length(); i++) set.add(String.valueOf(arr.get(i)));
      }
      return new DsValue("stringSet", set);
    }
    return new DsValue("string", String.valueOf(raw));
  }

  private static Object toJsonValue(Object v) {
    if (v == null) return JSONObject.NULL;
    if (v instanceof Set<?> s) {
      JSONArray arr = new JSONArray();
      for (Object item : s) arr.put(String.valueOf(item));
      return arr;
    }
    if (v instanceof byte[] b) return Base64.getEncoder().encodeToString(b);
    return v;
  }

  private static String typeOf(Object v) {
    if (v instanceof Boolean) return "boolean";
    if (v instanceof Integer) return "int";
    if (v instanceof Long) return "long";
    if (v instanceof Float) return "float";
    if (v instanceof Double) return "double";
    if (v instanceof Set<?>) return "stringSet";
    if (v instanceof byte[]) return "bytes";
    return "string";
  }

  // ---- Minimal Jetpack DataStore PreferencesProto wire codec ----
  // PreferenceMap { map<string, Value> preferences = 1; }
  // Value { oneof value { bool=1, float=2, int32=3, int64=4, string=5, StringSet=6, double=7, bytes=8 } }

  public record DsValue(String type, Object value) {}

  public static Map<String, DsValue> decodePreferencesProto(byte[] data) {
    Map<String, DsValue> map = new LinkedHashMap<>();
    int pos = 0;
    while (pos < data.length) {
      long tag = readVarint(data, pos);
      pos = nextVarintPos(data, pos);
      int field = (int) (tag >>> 3);
      int wire = (int) (tag & 0x7);
      if (field == 1 && wire == 2) {
        int len = (int) readVarint(data, pos);
        pos = nextVarintPos(data, pos);
        decodeMapEntry(data, pos, pos + len, map);
        pos += len;
      } else {
        pos = skipField(data, pos, wire);
      }
    }
    return map;
  }

  private static void decodeMapEntry(byte[] data, int start, int end, Map<String, DsValue> out) {
    String key = null;
    DsValue val = null;
    int pos = start;
    while (pos < end) {
      long tag = readVarint(data, pos);
      pos = nextVarintPos(data, pos);
      int field = (int) (tag >>> 3);
      int wire = (int) (tag & 0x7);
      if (field == 1 && wire == 2) {
        int len = (int) readVarint(data, pos);
        pos = nextVarintPos(data, pos);
        key = new String(data, pos, len, StandardCharsets.UTF_8);
        pos += len;
      } else if (field == 2 && wire == 2) {
        int len = (int) readVarint(data, pos);
        pos = nextVarintPos(data, pos);
        val = decodeValue(data, pos, pos + len);
        pos += len;
      } else {
        pos = skipField(data, pos, wire);
      }
    }
    if (key != null && val != null) out.put(key, val);
  }

  private static DsValue decodeValue(byte[] data, int start, int end) {
    int pos = start;
    while (pos < end) {
      long tag = readVarint(data, pos);
      pos = nextVarintPos(data, pos);
      int field = (int) (tag >>> 3);
      int wire = (int) (tag & 0x7);
      switch (field) {
        case 1 -> {
          return new DsValue("boolean", readVarint(data, pos) != 0);
        }
        case 2 -> {
          return new DsValue(
              "float", ByteBuffer.wrap(data, pos, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat());
        }
        case 3 -> {
          return new DsValue("int", (int) readVarint(data, pos));
        }
        case 4 -> {
          return new DsValue("long", readVarint(data, pos));
        }
        case 5 -> {
          int len = (int) readVarint(data, pos);
          pos = nextVarintPos(data, pos);
          return new DsValue("string", new String(data, pos, len, StandardCharsets.UTF_8));
        }
        case 6 -> {
          int len = (int) readVarint(data, pos);
          pos = nextVarintPos(data, pos);
          return new DsValue("stringSet", decodeStringSet(data, pos, pos + len));
        }
        case 7 -> {
          return new DsValue(
              "double", ByteBuffer.wrap(data, pos, 8).order(ByteOrder.LITTLE_ENDIAN).getDouble());
        }
        case 8 -> {
          int len = (int) readVarint(data, pos);
          pos = nextVarintPos(data, pos);
          return new DsValue("bytes", Arrays.copyOfRange(data, pos, pos + len));
        }
        default -> pos = skipField(data, pos, wire);
      }
    }
    return null;
  }

  private static Set<String> decodeStringSet(byte[] data, int start, int end) {
    Set<String> out = new LinkedHashSet<>();
    int pos = start;
    while (pos < end) {
      long tag = readVarint(data, pos);
      pos = nextVarintPos(data, pos);
      int field = (int) (tag >>> 3);
      int wire = (int) (tag & 0x7);
      if (field == 1 && wire == 2) {
        int len = (int) readVarint(data, pos);
        pos = nextVarintPos(data, pos);
        out.add(new String(data, pos, len, StandardCharsets.UTF_8));
        pos += len;
      } else {
        pos = skipField(data, pos, wire);
      }
    }
    return out;
  }

  public static byte[] encodePreferencesProto(Map<String, DsValue> map) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (Map.Entry<String, DsValue> e : map.entrySet()) {
      ByteArrayOutputStream entry = new ByteArrayOutputStream();
      byte[] keyBytes = e.getKey().getBytes(StandardCharsets.UTF_8);
      writeTag(entry, 1, 2);
      writeVarint(entry, keyBytes.length);
      entry.writeBytes(keyBytes);

      byte[] valBytes = encodeValue(e.getValue());
      writeTag(entry, 2, 2);
      writeVarint(entry, valBytes.length);
      entry.writeBytes(valBytes);

      byte[] entryBytes = entry.toByteArray();
      writeTag(out, 1, 2);
      writeVarint(out, entryBytes.length);
      out.writeBytes(entryBytes);
    }
    return out.toByteArray();
  }

  private static byte[] encodeValue(DsValue v) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    switch (v.type) {
      case "boolean" -> {
        writeTag(out, 1, 0);
        writeVarint(out, Boolean.TRUE.equals(v.value) ? 1 : 0);
      }
      case "float" -> {
        writeTag(out, 2, 5);
        ByteBuffer b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        b.putFloat(((Number) v.value).floatValue());
        out.writeBytes(b.array());
      }
      case "int" -> {
        writeTag(out, 3, 0);
        writeVarint(out, ((Number) v.value).intValue() & 0xFFFFFFFFL);
      }
      case "long" -> {
        writeTag(out, 4, 0);
        writeVarint(out, ((Number) v.value).longValue());
      }
      case "string" -> {
        byte[] s = String.valueOf(v.value).getBytes(StandardCharsets.UTF_8);
        writeTag(out, 5, 2);
        writeVarint(out, s.length);
        out.writeBytes(s);
      }
      case "stringSet" -> {
        ByteArrayOutputStream setOut = new ByteArrayOutputStream();
        for (Object item : (Set<?>) v.value) {
          byte[] s = String.valueOf(item).getBytes(StandardCharsets.UTF_8);
          writeTag(setOut, 1, 2);
          writeVarint(setOut, s.length);
          setOut.writeBytes(s);
        }
        byte[] setBytes = setOut.toByteArray();
        writeTag(out, 6, 2);
        writeVarint(out, setBytes.length);
        out.writeBytes(setBytes);
      }
      case "double" -> {
        writeTag(out, 7, 1);
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        b.putDouble(((Number) v.value).doubleValue());
        out.writeBytes(b.array());
      }
      case "bytes" -> {
        byte[] b = (byte[]) v.value;
        writeTag(out, 8, 2);
        writeVarint(out, b.length);
        out.writeBytes(b);
      }
      default -> {
        byte[] s = String.valueOf(v.value).getBytes(StandardCharsets.UTF_8);
        writeTag(out, 5, 2);
        writeVarint(out, s.length);
        out.writeBytes(s);
      }
    }
    return out.toByteArray();
  }

  private static long readVarint(byte[] data, int pos) {
    long result = 0;
    int shift = 0;
    while (pos < data.length) {
      int b = data[pos++] & 0xFF;
      result |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) == 0) break;
      shift += 7;
    }
    return result;
  }

  private static int nextVarintPos(byte[] data, int pos) {
    while (pos < data.length) {
      if ((data[pos++] & 0x80) == 0) break;
    }
    return pos;
  }

  private static int skipField(byte[] data, int pos, int wire) {
    return switch (wire) {
      case 0 -> nextVarintPos(data, pos);
      case 1 -> pos + 8;
      case 2 -> {
        int len = (int) readVarint(data, pos);
        yield nextVarintPos(data, pos) + len;
      }
      case 5 -> pos + 4;
      default -> data.length;
    };
  }

  private static void writeTag(ByteArrayOutputStream out, int field, int wire) {
    writeVarint(out, ((long) field << 3) | wire);
  }

  private static void writeVarint(ByteArrayOutputStream out, long value) {
    long v = value;
    while ((v & ~0x7FL) != 0) {
      out.write((int) ((v & 0x7F) | 0x80));
      v >>>= 7;
    }
    out.write((int) v);
  }
}

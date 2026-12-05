package ee.schimke.composeai.simulator.inspect;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Runtime Protobuf schema introspector with zero compile-time dependency on Protobuf or Wire.
 *
 * <p>Supports three Android Protobuf runtimes:
 *
 * <ul>
 *   <li><strong>Protobuf JavaLite</strong> ({@code com.google.protobuf.GeneratedMessageLite}):
 *       decodes {@code RawMessageInfo} returned by {@code dynamicMethod(BUILD_MESSAGE_INFO)} to
 *       recover exact field numbers, exact protobuf field types, Java field names, nested message
 *       classes, and enum value names (falling back to {@code *_FIELD_NUMBER} constants when
 *       needed).
 *   <li><strong>Full Protobuf</strong> ({@code com.google.protobuf.GeneratedMessage*}): reflects on
 *       {@code getDescriptor()} ({@code Descriptors.Descriptor}).
 *   <li><strong>Square Wire</strong> ({@code com.squareup.wire.Message}): reflects on {@code
 *       @WireField(tag, adapter, label)} annotations.
 * </ul>
 */
public final class ProtoSchema {

  private static final Map<Class<?>, MessageSchema> CACHE = new ConcurrentHashMap<>();

  private ProtoSchema() {}

  public record FieldSchema(
      int number,
      String name,
      String protoType,
      boolean repeated,
      boolean map,
      Class<?> nestedMessageClass,
      Map<Integer, String> enumNamesByNumber,
      Map<String, Integer> enumNumbersByName) {

    public JSONObject toJson() throws JSONException {
      JSONObject o = new JSONObject();
      o.put("number", number);
      o.put("name", name);
      o.put("type", protoType);
      if (repeated) o.put("repeated", true);
      if (map) o.put("map", true);
      if (nestedMessageClass != null) o.put("messageClass", nestedMessageClass.getName());
      if (enumNamesByNumber != null && !enumNamesByNumber.isEmpty()) {
        JSONObject enums = new JSONObject();
        for (Map.Entry<Integer, String> e : enumNamesByNumber.entrySet()) {
          enums.put(String.valueOf(e.getKey()), e.getValue());
        }
        o.put("enumValues", enums);
      }
      return o;
    }
  }

  public record MessageSchema(
      String className,
      String runtime,
      Map<Integer, FieldSchema> byNumber,
      Map<String, FieldSchema> byName) {

    public JSONObject toJson() throws JSONException {
      JSONObject o = new JSONObject();
      o.put("class", className);
      o.put("runtime", runtime);
      JSONArray fields = new JSONArray();
      for (FieldSchema f : byNumber.values()) fields.put(f.toJson());
      o.put("fields", fields);
      return o;
    }

    public FieldSchema findField(String nameOrNumber) {
      if (nameOrNumber == null || nameOrNumber.isBlank()) return null;
      String key = nameOrNumber.trim();
      try {
        int num = Integer.parseInt(key);
        return byNumber.get(num);
      } catch (NumberFormatException ignored) {
        FieldSchema exact = byName.get(key);
        if (exact != null) return exact;
        String lower = key.toLowerCase(Locale.ROOT);
        for (FieldSchema f : byNumber.values()) {
          if (f.name.equalsIgnoreCase(lower) || stripTrailingUnderscore(f.name).equalsIgnoreCase(lower)) {
            return f;
          }
        }
        return null;
      }
    }
  }

  /** Introspects {@code cls} and returns its {@link MessageSchema}, or {@code null} if unsupported. */
  public static MessageSchema introspect(Class<?> cls) {
    if (cls == null) return null;
    MessageSchema cached = CACHE.get(cls);
    if (cached != null) return cached;
    MessageSchema schema = introspectUncached(cls);
    if (schema != null) CACHE.put(cls, schema);
    return schema;
  }

  private static MessageSchema introspectUncached(Class<?> cls) {
    MessageSchema full = tryFullProtobuf(cls);
    if (full != null) return full;
    MessageSchema lite = tryProtobufLite(cls);
    if (lite != null) return lite;
    return tryWireMessage(cls);
  }

  // ---- 1. Full Protobuf (Descriptors.Descriptor) ----

  private static MessageSchema tryFullProtobuf(Class<?> cls) {
    try {
      Method getDesc = cls.getMethod("getDescriptor");
      Object desc = getDesc.invoke(null);
      if (desc == null || !desc.getClass().getName().endsWith("Descriptors$Descriptor")) return null;
      Method getFields = desc.getClass().getMethod("getFields");
      @SuppressWarnings("unchecked")
      List<Object> fieldDescs = (List<Object>) getFields.invoke(desc);
      if (fieldDescs == null) return null;
      Map<Integer, FieldSchema> byNum = new LinkedHashMap<>();
      Map<String, FieldSchema> byName = new LinkedHashMap<>();
      for (Object fd : fieldDescs) {
        int number = (Integer) fd.getClass().getMethod("getNumber").invoke(fd);
        String name = (String) fd.getClass().getMethod("getJsonName").invoke(fd);
        if (name == null || name.isEmpty()) {
          name = (String) fd.getClass().getMethod("getName").invoke(fd);
        }
        Object typeObj = fd.getClass().getMethod("getType").invoke(fd);
        String protoType = typeObj == null ? "bytes" : typeObj.toString().toLowerCase(Locale.ROOT);
        boolean repeated = Boolean.TRUE.equals(fd.getClass().getMethod("isRepeated").invoke(fd));
        boolean map = Boolean.TRUE.equals(fd.getClass().getMethod("isMapField").invoke(fd));
        Map<Integer, String> enumByNum = null;
        Map<String, Integer> enumByName = null;
        if ("enum".equals(protoType)) {
          Object enumDesc = fd.getClass().getMethod("getEnumType").invoke(fd);
          if (enumDesc != null) {
            enumByNum = new LinkedHashMap<>();
            enumByName = new LinkedHashMap<>();
            @SuppressWarnings("unchecked")
            List<Object> vals =
                (List<Object>) enumDesc.getClass().getMethod("getValues").invoke(enumDesc);
            for (Object ev : vals) {
              int evNum = (Integer) ev.getClass().getMethod("getNumber").invoke(ev);
              String evName = (String) ev.getClass().getMethod("getName").invoke(ev);
              enumByNum.put(evNum, evName);
              enumByName.put(evName, evNum);
            }
          }
        }
        Class<?> nested = findJavaFieldNestedClass(cls, name + "_", repeated);
        FieldSchema fs =
            new FieldSchema(number, name, protoType, repeated, map, nested, enumByNum, enumByName);
        byNum.put(number, fs);
        byName.put(name, fs);
      }
      return new MessageSchema(cls.getName(), "protobuf-full", byNum, byName);
    } catch (Throwable ignored) {
      return null;
    }
  }

  // ---- 2. Protobuf JavaLite (GeneratedMessageLite + RawMessageInfo) ----

  private static MessageSchema tryProtobufLite(Class<?> cls) {
    if (!isSubclassOf(cls, "com.google.protobuf.GeneratedMessageLite")) return null;
    Map<Integer, FieldSchema> byNum = new LinkedHashMap<>();
    Map<String, FieldSchema> byName = new LinkedHashMap<>();

    // First try RawMessageInfo via dynamicMethod(BUILD_MESSAGE_INFO, null, null).
    if (parseRawMessageInfo(cls, byNum, byName)) {
      return new MessageSchema(cls.getName(), "protobuf-lite", byNum, byName);
    }

    // Fallback: *_FIELD_NUMBER static constants + matching declared Java fields.
    parseFieldNumberConstants(cls, byNum, byName);
    if (!byNum.isEmpty()) {
      return new MessageSchema(cls.getName(), "protobuf-lite-constants", byNum, byName);
    }
    return null;
  }

  private static boolean parseRawMessageInfo(
      Class<?> cls, Map<Integer, FieldSchema> byNum, Map<String, FieldSchema> byName) {
    try {
      Object defaultInstance = getDefaultInstance(cls);
      if (defaultInstance == null) return false;
      Class<?> methodToInvokeClass =
          Class.forName(
              "com.google.protobuf.GeneratedMessageLite$MethodToInvoke",
              false,
              cls.getClassLoader());
      Object buildMessageInfo =
          Enum.valueOf(methodToInvokeClass.asSubclass(Enum.class), "BUILD_MESSAGE_INFO");
      Method dyn =
          findMethod(cls, "dynamicMethod", methodToInvokeClass, Object.class, Object.class);
      if (dyn == null) return false;
      dyn.setAccessible(true);
      Object rawInfo = dyn.invoke(defaultInstance, buildMessageInfo, null, null);
      if (rawInfo == null) return false;

      String info = (String) readField(rawInfo, "info");
      Object[] objects = (Object[]) readField(rawInfo, "objects");
      if (info == null || objects == null) return false;

      InfoReader reader = new InfoReader(info);
      int flags = reader.next();
      boolean isProto2 = (flags & 1) == 1;
      int fieldCount = reader.next();
      if (fieldCount == 0) return true;

      int oneofCount = reader.next();
      reader.next(); // hasBitsCount
      reader.next(); // minFieldNumber
      reader.next(); // maxFieldNumber
      int numEntries = reader.next();
      reader.next(); // mapFieldCount
      reader.next(); // repeatedFieldCount
      reader.next(); // checkInitialized

      int objIdx = oneofCount * 2;
      for (int i = 0; i < numEntries && reader.hasNext(); i++) {
        int fieldNumber = reader.next();
        int fieldTypeWithExtra = reader.next();
        int typeId = fieldTypeWithExtra & 0xFF;
        boolean hasEnumVerifier = (fieldTypeWithExtra & 0x800) != 0;

        String javaFieldName = null;
        Class<?> nestedClass = null;
        Object enumVerifier = null;
        boolean repeated = isRepeatedType(typeId);
        boolean map = typeId == 50;

        if (typeId >= 51) {
          // Oneof field: consumes oneofIndex from info; message/enum/group oneofs consume 1 object.
          int oneofIdx = reader.next();
          javaFieldName = "oneof_" + oneofIdx + "_field_" + fieldNumber;
          if (typeId == 60 || typeId == 68) {
            if (objIdx < objects.length && objects[objIdx] instanceof Class<?> c) {
              nestedClass = c;
            }
            objIdx++;
          } else if (typeId == 63 && (isProto2 || hasEnumVerifier)) {
            if (objIdx < objects.length) enumVerifier = objects[objIdx];
            objIdx++;
          }
        } else {
          if (objIdx < objects.length && objects[objIdx] instanceof String s) {
            javaFieldName = s;
          }
          objIdx++;
          if (map) {
            // MapEntryLite default entry
            objIdx++;
          } else if (typeId == 27 || typeId == 49) {
            // MESSAGE_LIST / GROUP_LIST
            if (objIdx < objects.length && objects[objIdx] instanceof Class<?> c) {
              nestedClass = c;
            }
            objIdx++;
          } else if ((typeId == 12 || typeId == 30 || typeId == 44)
              && (isProto2 || hasEnumVerifier)) {
            if (objIdx < objects.length) enumVerifier = objects[objIdx];
            objIdx++;
          }
          if (isProto2 && typeId <= 17) {
            reader.next(); // presenceFieldOffset
          }
        }

        String cleanName =
            javaFieldName != null && !javaFieldName.isEmpty()
                ? stripTrailingUnderscore(javaFieldName)
                : "field_" + fieldNumber;
        String protoType = liteTypeName(typeId);
        if (nestedClass == null && "message".equals(protoType) && javaFieldName != null) {
          nestedClass = findJavaFieldNestedClass(cls, javaFieldName, repeated);
        }
        Map<Integer, String> enumByNum = null;
        Map<String, Integer> enumByName = null;
        if ("enum".equals(protoType)) {
          Class<?> enumClass = findEnumClass(cls, cleanName, enumVerifier);
          if (enumClass != null) {
            enumByNum = new LinkedHashMap<>();
            enumByName = new LinkedHashMap<>();
            extractEnumConstants(enumClass, enumByNum, enumByName);
          }
        }
        FieldSchema fs =
            new FieldSchema(
                fieldNumber,
                cleanName,
                protoType,
                repeated,
                map,
                nestedClass,
                enumByNum,
                enumByName);
        byNum.put(fieldNumber, fs);
        byName.put(cleanName, fs);
      }
      return !byNum.isEmpty();
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static void parseFieldNumberConstants(
      Class<?> cls, Map<Integer, FieldSchema> byNum, Map<String, FieldSchema> byName) {
    for (Field f : cls.getDeclaredFields()) {
      int mod = f.getModifiers();
      if (!Modifier.isStatic(mod) || !Modifier.isFinal(mod)) continue;
      if (f.getType() != int.class || !f.getName().endsWith("_FIELD_NUMBER")) continue;
      try {
        f.setAccessible(true);
        int num = f.getInt(null);
        String raw = f.getName().substring(0, f.getName().length() - "_FIELD_NUMBER".length());
        String camel = upperSnakeToCamel(raw);
        Field javaField = findDeclaredField(cls, camel + "_");
        boolean repeated = javaField != null && List.class.isAssignableFrom(javaField.getType());
        boolean map =
            javaField != null
                && (Map.class.isAssignableFrom(javaField.getType())
                    || javaField.getType().getName().endsWith("MapFieldLite"));
        String protoType = javaField != null ? inferProtoTypeFromJavaField(javaField) : "bytes";
        Class<?> nested =
            javaField != null && "message".equals(protoType)
                ? findJavaFieldNestedClass(cls, javaField.getName(), repeated)
                : null;
        Map<Integer, String> enumByNum = null;
        Map<String, Integer> enumByName = null;
        Class<?> enumClass = findEnumClass(cls, camel, null);
        if (enumClass != null) {
          protoType = "enum";
          enumByNum = new LinkedHashMap<>();
          enumByName = new LinkedHashMap<>();
          extractEnumConstants(enumClass, enumByNum, enumByName);
        }
        FieldSchema fs =
            new FieldSchema(num, camel, protoType, repeated, map, nested, enumByNum, enumByName);
        byNum.put(num, fs);
        byName.put(camel, fs);
      } catch (IllegalAccessException ignored) {
        // Skip inaccessible field.
      }
    }
  }

  // ---- 3. Square Wire (@WireField) ----

  private static MessageSchema tryWireMessage(Class<?> cls) {
    if (!isSubclassOf(cls, "com.squareup.wire.Message")) return null;
    Map<Integer, FieldSchema> byNum = new LinkedHashMap<>();
    Map<String, FieldSchema> byName = new LinkedHashMap<>();
    for (Field f : cls.getDeclaredFields()) {
      for (Annotation a : f.getDeclaredAnnotations()) {
        if (!"com.squareup.wire.WireField".equals(a.annotationType().getName())) continue;
        try {
          int tag = (Integer) a.annotationType().getMethod("tag").invoke(a);
          String adapter = (String) a.annotationType().getMethod("adapter").invoke(a);
          Object labelObj = a.annotationType().getMethod("label").invoke(a);
          String label = labelObj == null ? "" : labelObj.toString();
          boolean repeated = "REPEATED".equals(label) || "PACKED".equals(label);
          String keyAdapter = (String) a.annotationType().getMethod("keyAdapter").invoke(a);
          boolean map = keyAdapter != null && !keyAdapter.isEmpty();
          String protoType = wireAdapterToProtoType(adapter, f);
          Class<?> nested =
              "message".equals(protoType) ? findJavaFieldNestedClass(cls, f.getName(), repeated) : null;
          Map<Integer, String> enumByNum = null;
          Map<String, Integer> enumByName = null;
          if ("enum".equals(protoType)) {
            Class<?> enumClass = f.getType().isEnum() ? f.getType() : null;
            if (enumClass != null) {
              enumByNum = new LinkedHashMap<>();
              enumByName = new LinkedHashMap<>();
              extractEnumConstants(enumClass, enumByNum, enumByName);
            }
          }
          FieldSchema fs =
              new FieldSchema(
                  tag, f.getName(), protoType, repeated, map, nested, enumByNum, enumByName);
          byNum.put(tag, fs);
          byName.put(f.getName(), fs);
        } catch (Throwable ignored) {
          // Skip malformed annotation.
        }
      }
    }
    return byNum.isEmpty() ? null : new MessageSchema(cls.getName(), "wire", byNum, byName);
  }

  // ---- Schema-aware decoding & field-path resolution ----

  /**
   * Decodes {@code data} using {@code schema}, returning named {@code values}, detailed {@code
   * fields}, and the schema metadata. Unknown fields remain preserved with raw {@link ProtoWire}
   * decoding.
   */
  public static JSONObject decodeWithSchema(byte[] data, MessageSchema schema) throws JSONException {
    JSONObject raw = ProtoWire.decodeToJson(data);
    if (!raw.optBoolean("valid", false) || schema == null) {
      return raw;
    }
    List<ProtoWire.Field> wireFields = ProtoWire.decode(data);
    JSONObject values = new JSONObject();
    JSONArray namedFields = new JSONArray();
    for (ProtoWire.Field wf : wireFields) {
      FieldSchema fs = schema.byNumber.get(wf.number());
      if (fs == null) {
        JSONObject unknown = new JSONObject();
        unknown.put("field", wf.number());
        unknown.put("wireType", wf.wireType());
        unknown.put("unknown", true);
        if (wf.wireType() == ProtoWire.WIRE_VARINT) {
          unknown.put("value", wf.rawNumber());
        } else if (wf.rawBytes() != null) {
          String s = ProtoWire.printableUtf8(wf.rawBytes());
          if (s != null) unknown.put("string", s);
          else unknown.put("base64", Base64.getEncoder().encodeToString(wf.rawBytes()));
        }
        namedFields.put(unknown);
        continue;
      }
      Object decodedVal = decodeFieldValue(wf, fs);
      JSONObject entry = new JSONObject();
      entry.put("field", fs.number);
      entry.put("name", fs.name);
      entry.put("type", fs.protoType);
      entry.put("value", decodedVal == null ? JSONObject.NULL : decodedVal);
      namedFields.put(entry);

      if (fs.repeated) {
        JSONArray arr = values.optJSONArray(fs.name);
        if (arr == null) {
          arr = new JSONArray();
          values.put(fs.name, arr);
        }
        arr.put(decodedVal);
      } else {
        values.put(fs.name, decodedVal == null ? JSONObject.NULL : decodedVal);
      }
    }
    JSONObject out = new JSONObject();
    out.put("valid", true);
    out.put("size", data.length);
    out.put("schema", schema.toJson());
    out.put("values", values);
    out.put("fields", namedFields);
    return out;
  }

  private static Object decodeFieldValue(ProtoWire.Field wf, FieldSchema fs) throws JSONException {
    return switch (fs.protoType) {
      case "bool" -> wf.rawNumber() != 0L;
      case "int32", "uint32" -> (int) wf.rawNumber();
      case "int64", "uint64" -> wf.rawNumber();
      case "sint32" -> (int) ((wf.rawNumber() >>> 1) ^ -(wf.rawNumber() & 1L));
      case "sint64" -> (wf.rawNumber() >>> 1) ^ -(wf.rawNumber() & 1L);
      case "float" -> Float.intBitsToFloat((int) wf.rawNumber());
      case "double" -> Double.longBitsToDouble(wf.rawNumber());
      case "fixed32", "sfixed32" -> (int) wf.rawNumber();
      case "fixed64", "sfixed64" -> wf.rawNumber();
      case "enum" -> {
        int num = (int) wf.rawNumber();
        if (fs.enumNamesByNumber != null && fs.enumNamesByNumber.containsKey(num)) {
          yield fs.enumNamesByNumber.get(num);
        }
        yield num;
      }
      case "string" ->
          wf.rawBytes() == null ? "" : new String(wf.rawBytes(), StandardCharsets.UTF_8);
      case "bytes" ->
          wf.rawBytes() == null ? "" : Base64.getEncoder().encodeToString(wf.rawBytes());
      case "message" -> {
        byte[] bytes = wf.rawBytes() == null ? new byte[0] : wf.rawBytes();
        MessageSchema nested =
            fs.nestedMessageClass != null ? introspect(fs.nestedMessageClass) : null;
        if (nested != null) {
          yield decodeWithSchema(bytes, nested).optJSONObject("values");
        }
        yield ProtoWire.decodeToJson(bytes);
      }
      case "map" -> {
        byte[] bytes = wf.rawBytes() == null ? new byte[0] : wf.rawBytes();
        yield ProtoWire.decodeToJson(bytes).optJSONObject("byField");
      }
      default -> {
        if (wf.wireType() == ProtoWire.WIRE_VARINT) yield wf.rawNumber();
        if (wf.rawBytes() != null) yield Base64.getEncoder().encodeToString(wf.rawBytes());
        yield wf.rawNumber();
      }
    };
  }

  /** Resolved numeric field path + inferred proto type and coerced value for {@link ProtoWire#setFieldPath}. */
  public record ResolvedEdit(String numericPath, String protoType, Object coercedValue) {}

  /**
   * Resolves a field name or dot-path (e.g. {@code "darkThemeConfig"} or {@code "theme.darkMode"}
   * or {@code "2.1"}) against {@code schema}.
   */
  public static ResolvedEdit resolveEdit(
      MessageSchema schema, String fieldPathOrName, Object rawValue, String explicitType) {
    if (schema == null) {
      return new ResolvedEdit(fieldPathOrName, explicitType, rawValue);
    }
    String[] parts = fieldPathOrName.trim().split("\\.");
    StringBuilder numeric = new StringBuilder();
    MessageSchema cur = schema;
    FieldSchema leaf = null;
    for (int i = 0; i < parts.length; i++) {
      String seg = parts[i].trim();
      FieldSchema fs = cur == null ? null : cur.findField(seg);
      if (fs == null) {
        // Not found in schema: assume caller passed a numeric field number.
        if (i > 0) numeric.append('.');
        numeric.append(seg);
        cur = null;
        leaf = null;
      } else {
        if (i > 0) numeric.append('.');
        numeric.append(fs.number);
        leaf = fs;
        cur = fs.nestedMessageClass != null ? introspect(fs.nestedMessageClass) : null;
      }
    }
    String type = explicitType != null && !explicitType.isBlank() ? explicitType : null;
    Object coerced = rawValue;
    if (leaf != null) {
      if (type == null) type = "enum".equals(leaf.protoType) ? "int32" : leaf.protoType;
      if ("enum".equals(leaf.protoType)
          && rawValue instanceof String s
          && leaf.enumNumbersByName != null
          && leaf.enumNumbersByName.containsKey(s)) {
        coerced = leaf.enumNumbersByName.get(s);
      }
    }
    return new ResolvedEdit(numeric.toString(), type, coerced);
  }

  /** Resolves a field name or dot-path to a numeric field path for {@link ProtoWire#removeFieldPath}. */
  public static String resolveNumericPath(MessageSchema schema, String fieldPathOrName) {
    return resolveEdit(schema, fieldPathOrName, null, null).numericPath;
  }

  // ---- Internal helpers ----

  private static final class InfoReader {
    private final String info;
    private int pos;

    InfoReader(String info) {
      this.info = info;
    }

    boolean hasNext() {
      return pos < info.length();
    }

    int next() {
      char c = info.charAt(pos++);
      if (c < 0xD800) return c;
      int result = c & 0x1FFF;
      int shift = 13;
      while ((c = info.charAt(pos++)) >= 0xD800) {
        result |= (c & 0x1FFF) << shift;
        shift += 13;
      }
      return result | (c << shift);
    }
  }

  private static boolean isRepeatedType(int typeId) {
    return typeId >= 18 && typeId <= 49;
  }

  private static String liteTypeName(int typeId) {
    int base = typeId;
    if (typeId == 50) return "map";
    if (typeId >= 51) base = typeId - 51;
    else if (typeId >= 35 && typeId <= 48) {
      // Packed lists: 35=DOUBLE, 36=FLOAT, 37=INT64, 38=UINT64, 39=INT32, 40=FIXED64, 41=FIXED32,
      // 42=BOOL, 43=UINT32, 44=ENUM, 45=SFIXED32, 46=SFIXED64, 47=SINT32, 48=SINT64
      return switch (typeId) {
        case 35 -> "double";
        case 36 -> "float";
        case 37 -> "int64";
        case 38 -> "uint64";
        case 39 -> "int32";
        case 40 -> "fixed64";
        case 41 -> "fixed32";
        case 42 -> "bool";
        case 43 -> "uint32";
        case 44 -> "enum";
        case 45 -> "sfixed32";
        case 46 -> "sfixed64";
        case 47 -> "sint32";
        case 48 -> "sint64";
        default -> "varint";
      };
    } else if (typeId == 49) return "message";
    else if (typeId >= 18) base = typeId - 18;

    return switch (base) {
      case 0 -> "double";
      case 1 -> "float";
      case 2 -> "int64";
      case 3 -> "uint64";
      case 4 -> "int32";
      case 5 -> "fixed64";
      case 6 -> "fixed32";
      case 7 -> "bool";
      case 8 -> "string";
      case 9, 17 -> "message";
      case 10 -> "bytes";
      case 11 -> "uint32";
      case 12 -> "enum";
      case 13 -> "sfixed32";
      case 14 -> "sfixed64";
      case 15 -> "sint32";
      case 16 -> "sint64";
      default -> "bytes";
    };
  }

  private static String wireAdapterToProtoType(String adapter, Field field) {
    if (adapter != null) {
      if (adapter.endsWith("#BOOL")) return "bool";
      if (adapter.endsWith("#INT32")) return "int32";
      if (adapter.endsWith("#UINT32")) return "uint32";
      if (adapter.endsWith("#SINT32")) return "sint32";
      if (adapter.endsWith("#FIXED32")) return "fixed32";
      if (adapter.endsWith("#SFIXED32")) return "sfixed32";
      if (adapter.endsWith("#INT64")) return "int64";
      if (adapter.endsWith("#UINT64")) return "uint64";
      if (adapter.endsWith("#SINT64")) return "sint64";
      if (adapter.endsWith("#FIXED64")) return "fixed64";
      if (adapter.endsWith("#SFIXED64")) return "sfixed64";
      if (adapter.endsWith("#FLOAT")) return "float";
      if (adapter.endsWith("#DOUBLE")) return "double";
      if (adapter.endsWith("#STRING")) return "string";
      if (adapter.endsWith("#BYTES")) return "bytes";
    }
    if (field.getType().isEnum()) return "enum";
    return inferProtoTypeFromJavaField(field);
  }

  private static String inferProtoTypeFromJavaField(Field f) {
    Class<?> t = f.getType();
    if (t == boolean.class || t == Boolean.class) return "bool";
    if (t == int.class || t == Integer.class) return "int32";
    if (t == long.class || t == Long.class) return "int64";
    if (t == float.class || t == Float.class) return "float";
    if (t == double.class || t == Double.class) return "double";
    if (t == String.class) return "string";
    if (t.getName().endsWith("ByteString") || t.getName().endsWith("ByteString")) return "bytes";
    if (isSubclassOf(t, "com.google.protobuf.GeneratedMessageLite")
        || isSubclassOf(t, "com.squareup.wire.Message")) {
      return "message";
    }
    if (List.class.isAssignableFrom(t)) {
      Class<?> elem = extractGenericElementType(f);
      if (elem == String.class) return "string";
      if (elem == Integer.class) return "int32";
      if (elem == Long.class) return "int64";
      if (elem == Boolean.class) return "bool";
      if (elem != null
          && (isSubclassOf(elem, "com.google.protobuf.GeneratedMessageLite")
              || isSubclassOf(elem, "com.squareup.wire.Message"))) {
        return "message";
      }
    }
    return "bytes";
  }

  private static Class<?> findJavaFieldNestedClass(Class<?> cls, String javaName, boolean repeated) {
    Field f = findDeclaredField(cls, javaName);
    if (f == null && javaName.endsWith("_")) {
      f = findDeclaredField(cls, stripTrailingUnderscore(javaName));
    }
    if (f == null) return null;
    Class<?> candidate = repeated ? extractGenericElementType(f) : f.getType();
    if (candidate == null) return null;
    if (isSubclassOf(candidate, "com.google.protobuf.GeneratedMessageLite")
        || isSubclassOf(candidate, "com.squareup.wire.Message")
        || isSubclassOf(candidate, "com.google.protobuf.GeneratedMessage")) {
      return candidate;
    }
    return null;
  }

  private static Class<?> extractGenericElementType(Field f) {
    Type gt = f.getGenericType();
    if (gt instanceof ParameterizedType pt) {
      Type[] args = pt.getActualTypeArguments();
      if (args.length > 0 && args[0] instanceof Class<?> c) return c;
    }
    return null;
  }

  private static Class<?> findEnumClass(Class<?> cls, String fieldName, Object enumVerifier) {
    if (enumVerifier != null) {
      Class<?> encl = enumVerifier.getClass().getEnclosingClass();
      if (encl != null && encl.isEnum()) return encl;
    }
    String getter = "get" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
    try {
      Method m = cls.getMethod(getter);
      if (m.getReturnType().isEnum()) return m.getReturnType();
    } catch (NoSuchMethodException ignored) {
      // No matching getter.
    }
    return null;
  }

  private static void extractEnumConstants(
      Class<?> enumClass, Map<Integer, String> byNum, Map<String, Integer> byName) {
    Object[] constants = enumClass.getEnumConstants();
    if (constants == null) return;
    Method getNumber = null;
    try {
      getNumber = enumClass.getMethod("getNumber");
    } catch (NoSuchMethodException ignored) {
      try {
        getNumber = enumClass.getMethod("getValue");
      } catch (NoSuchMethodException ignored2) {
        // Fall back to ordinal.
      }
    }
    for (Object c : constants) {
      Enum<?> e = (Enum<?>) c;
      if ("UNRECOGNIZED".equals(e.name())) continue;
      int num;
      try {
        num = getNumber != null ? (Integer) getNumber.invoke(c) : e.ordinal();
      } catch (Throwable ignored) {
        continue;
      }
      byNum.put(num, e.name());
      byName.put(e.name(), num);
    }
  }

  private static Object getDefaultInstance(Class<?> cls) {
    try {
      Method m = cls.getMethod("getDefaultInstance");
      return m.invoke(null);
    } catch (Throwable ignored) {
      try {
        Field f = cls.getDeclaredField("DEFAULT_INSTANCE");
        f.setAccessible(true);
        return f.get(null);
      } catch (Throwable ignored2) {
        return null;
      }
    }
  }

  private static Object readField(Object obj, String name) {
    for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
      try {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(obj);
      } catch (NoSuchFieldException | IllegalAccessException ignored) {
        // Walk superclass.
      }
    }
    return null;
  }

  private static Field findDeclaredField(Class<?> cls, String name) {
    for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
      try {
        return c.getDeclaredField(name);
      } catch (NoSuchFieldException ignored) {
        // Walk superclass.
      }
    }
    return null;
  }

  private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
    for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
      try {
        return c.getDeclaredMethod(name, params);
      } catch (NoSuchMethodException ignored) {
        // Walk superclass.
      }
    }
    return null;
  }

  private static boolean isSubclassOf(Class<?> cls, String superName) {
    for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
      if (superName.equals(c.getName())) return true;
    }
    return false;
  }

  private static String stripTrailingUnderscore(String s) {
    return s.endsWith("_") && s.length() > 1 ? s.substring(0, s.length() - 1) : s;
  }

  private static String upperSnakeToCamel(String s) {
    StringBuilder out = new StringBuilder(s.length());
    boolean upperNext = false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '_') {
        upperNext = true;
      } else if (upperNext) {
        out.append(Character.toUpperCase(c));
        upperNext = false;
      } else {
        out.append(Character.toLowerCase(c));
      }
    }
    return out.toString();
  }
}

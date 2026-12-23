package ee.schimke.composeai.simulator;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * What an app's App Functions metadata declares, read from the XML assets androidx.appfunctions'
 * compiler generates: each function's id, description, parameters and response type, with the
 * shared data types the file's {@code AppFunctionComponentMetadataDocument} holds.
 *
 * <p>Two formats are read:
 *
 * <ul>
 *   <li>the typed one ({@code app_functions_v2.xml} before 1.0, the service's {@code
 *       android.app.appfunctions.v2} property's file since): each {@code <appfunction>} carries
 *       {@code <parameters>} and a {@code <response>} as the library's {@code
 *       AppFunctionMetadataDocument} serialises them;
 *   <li>the legacy one ({@code app_functions.xml}, {@code -v1.xml}): ids and schema names only, so
 *       a function there is {@link Function#typed untyped}.
 * </ul>
 *
 * <p>From that it gives what an agent sees of a function: a JSON Schema for its parameters and its
 * result ({@link #inputSchema}, {@link #outputSchema}), and the translation between JSON and the
 * parameter / result documents ({@link #encode}, {@link #decode}) as the library reads and writes
 * them: an {@code Int} is a long property, a {@code Float} a double, a list a property of several
 * values (an empty list included), a nested object a document whose schema type is the class's
 * qualified name (which a {@code oneOf} type picks its variant by, given here as {@code "@type"}).
 *
 * <p>Plain Java on the JDK's DOM and org.json, so it is tested without Robolectric; {@link
 * AppFunctions.Api36} maps {@link Doc} to and from the platform's {@code GenericDocument}.
 */
public final class AppFunctionMetadata {

  // AppFunctionDataTypeMetadata's type codes.
  static final int UNIT = 0;
  static final int BOOLEAN = 1;
  static final int BYTES = 2;
  static final int OBJECT = 3;
  static final int DOUBLE = 4;
  static final int FLOAT = 5;
  static final int LONG = 6;
  static final int INT = 7;
  static final int STRING = 8;
  static final int ARRAY = 10;
  static final int REFERENCE = 11;
  static final int ALL_OF = 12;
  static final int PARCELABLE = 13;
  static final int ONE_OF = 14;

  /** The property of androidx's result document that holds the function's return value. */
  public static final String RETURN_VALUE = "androidAppfunctionsReturnValue";

  /** The key naming a {@code oneOf} object's variant: its class's qualified name. */
  public static final String TYPE_KEY = "@type";

  /** How deep a recursive type is spelled out in a schema before it is left as an object. */
  private static final int MAX_DEPTH = 12;

  /** One data type, as {@code AppFunctionDataTypeMetadataDocument} describes it. */
  public static final class Type {
    int code = UNIT;
    boolean nullable;
    String description = "";
    String reference;
    Type item;
    String format;
    String qualifiedName;
    final LinkedHashMap<String, Type> properties = new LinkedHashMap<>();
    final List<String> required = new ArrayList<>();
    final List<String> enumValues = new ArrayList<>();
    final List<Type> allOf = new ArrayList<>();
    final List<Type> oneOf = new ArrayList<>();

    static Type of(int code) {
      Type t = new Type();
      t.code = code;
      return t;
    }
  }

  /** One parameter of a function. */
  public static final class Parameter {
    public final String name;
    public final boolean required;
    public final String description;
    final Type type;

    Parameter(String name, boolean required, String description, Type type) {
      this.name = name;
      this.required = required;
      this.description = description;
      this.type = type;
    }
  }

  /** One function an app declares. */
  public static final class Function {
    public String id;
    public String description = "";
    public Boolean enabledByDefault;
    public String scope;
    public String accessLevel;
    public String schemaCategory;
    public String schemaName;
    public String schemaVersion;
    public String deprecation;
    /** The asset it was declared in. */
    public String asset;
    /** Whether its parameters and response are declared (the typed format). */
    public boolean typed;
    /** The whole entry as the document the system indexes it as ({@link #indexed}). */
    public Doc document = new Doc();

    final List<Parameter> parameters = new ArrayList<>();
    Type response = Type.of(UNIT);
    String responseDescription = "";
    Map<String, Type> components = Collections.emptyMap();

    public List<Parameter> parameters() {
      return Collections.unmodifiableList(parameters);
    }
  }

  /** A property's kind in a {@link Doc}: GenericDocument's property types. */
  public enum Kind {
    STRING,
    LONG,
    DOUBLE,
    BOOLEAN,
    BYTES,
    DOCUMENT
  }

  /** A property of a {@link Doc}: its kind and values (String, Long, Double, Boolean, byte[], Doc). */
  public static final class Prop {
    public final Kind kind;
    public final List<Object> values = new ArrayList<>();

    public Prop(Kind kind) {
      this.kind = kind;
    }
  }

  /** A {@code GenericDocument}'s shape: its schema type and typed properties. */
  public static final class Doc {
    public String schemaType = "";
    public final LinkedHashMap<String, Prop> properties = new LinkedHashMap<>();
  }

  private final List<Function> functions = new ArrayList<>();
  private final List<Doc> componentDocuments = new ArrayList<>();
  private final List<String> problems = new ArrayList<>();

  /** The functions, in the order their assets and the assets' entries declare them. */
  public List<Function> functions() {
    return Collections.unmodifiableList(functions);
  }

  /** The files' shared types, as the documents the system indexes for the package. */
  public List<Doc> componentDocuments() {
    return Collections.unmodifiableList(componentDocuments);
  }

  /** Assets that look like App Functions metadata but could not be read, and why. */
  public List<String> problems() {
    return Collections.unmodifiableList(problems);
  }

  /** The function [id] names, or null. */
  public Function function(String id) {
    for (Function f : functions) if (f.id.equals(id)) return f;
    return null;
  }

  /**
   * Reads [asset]; anything whose root is not {@code <appfunctions>} is ignored. A function
   * declared twice keeps its first, typed, declaration (the legacy file repeats the typed one's
   * ids).
   */
  public void read(String asset, InputStream in) {
    org.w3c.dom.Document xml;
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(false);
      factory.setExpandEntityReferences(false);
      try {
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      } catch (Exception ignored) {
        // Not every parser knows the feature; the assets are the app's own.
      }
      xml = factory.newDocumentBuilder().parse(in);
    } catch (Exception e) {
      return;
    }
    Element root = xml.getDocumentElement();
    if (root == null || !root.getTagName().equals("appfunctions")) return;
    try {
      Map<String, Type> components = new LinkedHashMap<>();
      for (Element child : children(root)) {
        if (child.getTagName().equals(COMPONENTS_DOCUMENT)) {
          readComponents(child, components);
          componentDocuments.add(indexed(child, COMPONENTS_DOCUMENT));
        }
      }
      for (Element child : children(root)) {
        if (!child.getTagName().equals("appfunction")) continue;
        Function f = readFunction(child, components);
        f.asset = asset;
        f.document = indexed(child, "AppFunctionStaticMetadata");
        // A platform AppFunctionMetadata can't be read without a scope; most files declare none.
        if (!f.document.properties.containsKey("scope")) {
          Prop scope = new Prop(Kind.STRING);
          scope.values.add("global");
          f.document.properties.put("scope", scope);
        }
        if (f.id == null || f.id.isEmpty()) continue;
        Function existing = function(f.id);
        if (existing == null) {
          functions.add(f);
        } else if (!existing.typed && f.typed) {
          functions.set(functions.indexOf(existing), f);
        }
      }
    } catch (RuntimeException e) {
      problems.add(asset + ": " + e);
    }
  }

  private static final String COMPONENTS_DOCUMENT = "AppFunctionComponentMetadataDocument";

  /** The nested documents' types, by property, in androidx's {@code app_functions_schema.xsd}. */
  private static final Map<String, String> DOCUMENT_TYPES =
      Map.ofEntries(
          Map.entry("parameters", "AppFunctionParameterMetadataDocument"),
          Map.entry("response", "AppFunctionResponseMetadataDocument"),
          Map.entry("deprecation", "AppFunctionDeprecationMetadataDocument"),
          Map.entry("components", COMPONENTS_DOCUMENT),
          Map.entry("dataTypes", "AppFunctionNamedDataTypeMetadataDocument"),
          Map.entry("properties", "AppFunctionNamedDataTypeMetadataDocument"),
          Map.entry("dataTypeMetadata", "AppFunctionDataTypeMetadataDocument"),
          Map.entry("valueType", "AppFunctionDataTypeMetadataDocument"),
          Map.entry("itemType", "AppFunctionDataTypeMetadataDocument"),
          Map.entry("allOf", "AppFunctionDataTypeMetadataDocument"),
          Map.entry("oneOf", "AppFunctionDataTypeMetadataDocument"),
          Map.entry("patterns", "AppFunctionStringPatternDocument"));

  private static final Set<String> LONGS =
      Set.of("type", "schemaVersion", "displayNameStringRes");

  private static final Set<String> BOOLEANS =
      Set.of(
          "isNullable",
          "isRequired",
          "enabledByDefault",
          "restrictCallersWithExecuteAppFunctions",
          "isCompatEnforcementEnabled");

  /**
   * [element] as the system indexes it: a property per child, typed as {@code
   * app_functions_schema.xsd} types it, a repeated child's values together. An agent's search gets
   * this document back, and androidx.appfunctions reads the function's parameters from it.
   */
  private static Doc indexed(Element element, String schemaType) {
    Doc doc = new Doc();
    doc.schemaType = schemaType;
    for (Element child : children(element)) {
      String name = child.getTagName();
      String nested = DOCUMENT_TYPES.get(name);
      String text = child.getTextContent().trim();
      Kind kind =
          nested != null
              ? Kind.DOCUMENT
              : LONGS.contains(name)
                  ? Kind.LONG
                  : BOOLEANS.contains(name) ? Kind.BOOLEAN : Kind.STRING;
      Object value;
      if (nested != null) {
        value = indexed(child, nested);
      } else if (kind == Kind.LONG) {
        try {
          value = Long.parseLong(text);
        } catch (NumberFormatException e) {
          continue; // A resource reference, say, which no app reads back.
        }
      } else {
        value = kind == Kind.BOOLEAN ? (Object) Boolean.parseBoolean(text) : text;
      }
      doc.properties.computeIfAbsent(name, n -> new Prop(kind)).values.add(value);
    }
    return doc;
  }

  private static void readComponents(Element element, Map<String, Type> into) {
    for (Element dataType : children(element, "dataTypes")) {
      Element metadata = child(dataType, "dataTypeMetadata");
      String name = text(dataType, "name");
      if (metadata != null && name != null) into.putIfAbsent(name, readType(metadata));
    }
  }

  private static Function readFunction(Element element, Map<String, Type> fileComponents) {
    Function f = new Function();
    f.id = firstText(element, "functionId", "function_id", "id");
    f.description = orEmpty(text(element, "description"));
    String enabled = firstText(element, "enabledByDefault", "enabled_by_default", "isEnabledByDefault");
    if (enabled != null) f.enabledByDefault = Boolean.parseBoolean(enabled);
    f.scope = text(element, "scope");
    f.accessLevel = text(element, "accessLevel");
    f.schemaCategory = firstText(element, "schemaCategory", "schema_category");
    f.schemaName = firstText(element, "schemaName", "schema_name");
    f.schemaVersion = firstText(element, "schemaVersion", "schema_version");
    Element deprecation = child(element, "deprecation");
    if (deprecation != null) f.deprecation = orEmpty(text(deprecation, "message"));
    Map<String, Type> components = new LinkedHashMap<>(fileComponents);
    // Before 1.0 each function carried its own components.
    Element own = child(element, "components");
    if (own != null) readComponents(own, components);
    f.components = components;
    List<Element> parameters = children(element, "parameters");
    Element response = child(element, "response");
    f.typed = response != null || !parameters.isEmpty();
    for (Element p : parameters) {
      Element metadata = child(p, "dataTypeMetadata");
      f.parameters.add(
          new Parameter(
              text(p, "name"),
              Boolean.parseBoolean(text(p, "isRequired")),
              orEmpty(text(p, "description")),
              metadata == null ? Type.of(OBJECT) : readType(metadata)));
    }
    if (response != null) {
      Element valueType = child(response, "valueType");
      if (valueType != null) f.response = readType(valueType);
      f.responseDescription = orEmpty(text(response, "description"));
    }
    return f;
  }

  private static Type readType(Element element) {
    Type t = new Type();
    String code = text(element, "type");
    t.code = code == null ? OBJECT : Integer.parseInt(code.trim());
    t.nullable = Boolean.parseBoolean(text(element, "isNullable"));
    t.description = orEmpty(text(element, "description"));
    t.reference = text(element, "dataTypeReference");
    t.format = text(element, "format");
    t.qualifiedName = text(element, "objectQualifiedName");
    Element item = child(element, "itemType");
    if (item != null) t.item = readType(item);
    for (Element property : children(element, "properties")) {
      Element metadata = child(property, "dataTypeMetadata");
      String name = text(property, "name");
      if (name != null) t.properties.put(name, metadata == null ? Type.of(OBJECT) : readType(metadata));
    }
    for (Element required : children(element, "required")) t.required.add(required.getTextContent());
    for (Element value : children(element, "enumValues")) t.enumValues.add(value.getTextContent());
    for (Element allOf : children(element, "allOf")) t.allOf.add(readType(allOf));
    for (Element oneOf : children(element, "oneOf")) t.oneOf.add(readType(oneOf));
    return t;
  }

  // ---------------------------------------------------------------------------------------------
  // JSON Schema.

  /** The schema of [f]'s parameters: an object whose properties are the parameters. */
  public static JSONObject inputSchema(Function f) {
    JSONObject schema = new JSONObject();
    put(schema, "type", "object");
    if (!f.typed) {
      put(
          schema,
          "description",
          "Untyped: the app's metadata declares no parameters for this function. Each property is"
              + " passed as a parameter of the JSON type it has.");
      put(schema, "additionalProperties", true);
      return schema;
    }
    JSONObject properties = new JSONObject();
    JSONArray required = new JSONArray();
    for (Parameter p : f.parameters) {
      JSONObject property = schema(p.type, f.components, 0, new HashSet<>());
      if (!p.description.isEmpty()) put(property, "description", p.description);
      put(properties, p.name, property);
      if (p.required) required.put(p.name);
    }
    put(schema, "properties", properties);
    if (required.length() > 0) put(schema, "required", required);
    put(schema, "additionalProperties", false);
    return schema;
  }

  /**
   * The schema of what [f] returns, as an object: {@code result} holds the return value (absent
   * for a function returning {@code Unit}).
   */
  public static JSONObject outputSchema(Function f) {
    JSONObject schema = new JSONObject();
    put(schema, "type", "object");
    JSONObject properties = new JSONObject();
    if (!f.typed) {
      JSONObject result = new JSONObject();
      put(result, "type", "object");
      put(result, "description", "The result document's properties.");
      put(properties, "result", result);
    } else if (resolve(f.response, f.components).code != UNIT) {
      JSONObject result = schema(f.response, f.components, 0, new HashSet<>());
      if (!f.responseDescription.isEmpty()) put(result, "description", f.responseDescription);
      put(properties, "result", result);
    }
    put(schema, "properties", properties);
    return schema;
  }

  private static JSONObject schema(Type t, Map<String, Type> components, int depth, Set<String> visiting) {
    if (t.code == REFERENCE) {
      String ref = t.reference;
      Type target = ref == null ? null : components.get(ref);
      JSONObject out;
      if (target == null || visiting.contains(ref) || depth > MAX_DEPTH) {
        out = new JSONObject();
        put(out, "type", "object");
        if (ref != null) put(out, "description", "A " + ref + " (recursive: not spelled out again).");
      } else {
        visiting.add(ref);
        out = schema(target, components, depth + 1, visiting);
        visiting.remove(ref);
      }
      if (!t.description.isEmpty()) put(out, "description", t.description);
      // The reference's nullability is the use's; the shared type's own says nothing of it.
      if (t.nullable) nullable(out);
      else notNull(out);
      return out;
    }
    JSONObject out = new JSONObject();
    switch (t.code) {
      case UNIT:
        put(out, "type", "null");
        break;
      case BOOLEAN:
        put(out, "type", "boolean");
        break;
      case BYTES:
        put(out, "type", "string");
        put(out, "contentEncoding", "base64");
        break;
      case DOUBLE:
      case FLOAT:
        put(out, "type", "number");
        break;
      case LONG:
        put(out, "type", "integer");
        break;
      case INT:
        put(out, "type", "integer");
        put(out, "minimum", Integer.MIN_VALUE);
        put(out, "maximum", Integer.MAX_VALUE);
        break;
      case STRING:
        put(out, "type", "string");
        if (!t.enumValues.isEmpty()) put(out, "enum", new JSONArray(t.enumValues));
        if ("uri".equals(t.format)) put(out, "format", "uri");
        break;
      case ARRAY:
        put(out, "type", "array");
        if (t.item != null) put(out, "items", schema(t.item, components, depth + 1, visiting));
        break;
      case OBJECT:
      case ALL_OF:
        Type object = t.code == ALL_OF ? merged(t, components) : t;
        put(out, "type", "object");
        JSONObject properties = new JSONObject();
        for (Map.Entry<String, Type> e : object.properties.entrySet()) {
          put(properties, e.getKey(), schema(e.getValue(), components, depth + 1, visiting));
        }
        put(out, "properties", properties);
        if (!object.required.isEmpty()) put(out, "required", new JSONArray(object.required));
        break;
      case ONE_OF:
        JSONArray variants = new JSONArray();
        for (Type variant : t.oneOf) {
          Type resolved = resolve(variant, components);
          JSONObject v = schema(variant, components, depth + 1, visiting);
          String name = resolved.qualifiedName;
          if (name != null) {
            JSONObject props = v.optJSONObject("properties");
            if (props == null) {
              props = new JSONObject();
              put(v, "properties", props);
            }
            JSONObject tag = new JSONObject();
            put(tag, "const", name);
            put(props, TYPE_KEY, tag);
            JSONArray required = v.optJSONArray("required");
            if (required == null) {
              required = new JSONArray();
              put(v, "required", required);
            }
            required.put(TYPE_KEY);
            put(v, "title", simpleName(name));
          }
          variants.put(v);
        }
        put(out, "oneOf", variants);
        break;
      case PARCELABLE:
        put(
            out,
            "description",
            "A Parcelable" + (t.qualifiedName == null ? "" : " (" + t.qualifiedName + ")")
                + ": not expressible in JSON, so it cannot be passed here.");
        break;
      default:
        break;
    }
    if (!t.description.isEmpty()) put(out, "description", t.description);
    if (t.nullable) nullable(out);
    return out;
  }

  private static void nullable(JSONObject schema) {
    Object type = schema.opt("type");
    if (type instanceof String && !"null".equals(type)) {
      put(schema, "type", new JSONArray().put(type).put("null"));
      JSONArray values = schema.optJSONArray("enum");
      if (values != null) values.put(JSONObject.NULL);
    } else if (schema.has("oneOf")) {
      // Once: a nullable reference to a nullable shared type would add a second null branch, and
      // null would then match two branches, which oneOf rejects.
      JSONArray variants = schema.optJSONArray("oneOf");
      for (int i = 0; i < variants.length(); i++) {
        JSONObject v = variants.optJSONObject(i);
        if (v != null && "null".equals(v.opt("type"))) return;
      }
      JSONObject none = new JSONObject();
      put(none, "type", "null");
      variants.put(none);
    }
  }

  private static void notNull(JSONObject schema) {
    JSONArray type = schema.optJSONArray("type");
    if (type != null && type.length() == 2 && "null".equals(type.optString(1))) {
      put(schema, "type", type.optString(0));
      JSONArray values = schema.optJSONArray("enum");
      if (values != null) {
        JSONArray kept = new JSONArray();
        for (int i = 0; i < values.length(); i++) {
          if (!values.isNull(i)) kept.put(values.opt(i));
        }
        put(schema, "enum", kept);
      }
    }
    JSONArray variants = schema.optJSONArray("oneOf");
    if (variants != null) {
      JSONArray kept = new JSONArray();
      for (int i = 0; i < variants.length(); i++) {
        JSONObject v = variants.optJSONObject(i);
        if (v == null || !"null".equals(v.opt("type"))) kept.put(variants.opt(i));
      }
      put(schema, "oneOf", kept);
    }
  }

  /** [t] with its references followed (but not into a reference to itself). */
  static Type resolve(Type t, Map<String, Type> components) {
    Set<String> seen = new HashSet<>();
    while (t.code == REFERENCE && t.reference != null && seen.add(t.reference)) {
      Type target = components.get(t.reference);
      if (target == null) break;
      t = target;
    }
    return t;
  }

  /** An {@code allOf} type as the one object its parts make, as the library reads it. */
  private static Type merged(Type t, Map<String, Type> components) {
    Type out = Type.of(OBJECT);
    out.qualifiedName = t.qualifiedName;
    out.description = t.description;
    Set<String> required = new LinkedHashSet<>();
    for (Type part : t.allOf) {
      Type resolved = resolve(part, components);
      if (resolved.code == ALL_OF) resolved = merged(resolved, components);
      out.properties.putAll(resolved.properties);
      required.addAll(resolved.required);
      if (out.qualifiedName == null) out.qualifiedName = resolved.qualifiedName;
    }
    out.required.addAll(required);
    return out;
  }

  // ---------------------------------------------------------------------------------------------
  // JSON to documents and back.

  /**
   * [params] as [f]'s parameter document, each value as the type the function declares. A
   * parameter it does not declare goes as its JSON type, as {@link #encodeInferred} does, so the
   * app sees what the caller sent.
   *
   * @throws IllegalArgumentException a value that cannot be the declared type, naming where.
   */
  public static Doc encode(JSONObject params, Function f) {
    if (f == null || !f.typed) return encodeInferred(params);
    Type root = Type.of(OBJECT);
    for (Parameter p : f.parameters) root.properties.put(p.name, p.type);
    return encodeObject(params, root, f.components, "params");
  }

  private static Doc encodeObject(JSONObject json, Type type, Map<String, Type> components, String path) {
    Type t = resolve(type, components);
    if (t.code == ALL_OF) t = merged(t, components);
    if (t.code == ONE_OF) t = variant(t, json, components, path);
    Doc doc = new Doc();
    if (t.qualifiedName != null) doc.schemaType = t.qualifiedName;
    for (Iterator<String> keys = json.keys(); keys.hasNext(); ) {
      String name = keys.next();
      if (name.equals(TYPE_KEY)) continue;
      Object value = json.opt(name);
      if (value == null || value == JSONObject.NULL) continue;
      Type declared = t.properties.get(name);
      if (declared == null) {
        inferInto(doc, name, value);
      } else {
        encodeValue(doc, name, value, declared, components, path + "." + name);
      }
    }
    return doc;
  }

  private static Type variant(Type oneOf, JSONObject json, Map<String, Type> components, String path) {
    String wanted = json.optString(TYPE_KEY, null);
    List<String> names = new ArrayList<>();
    for (Type v : oneOf.oneOf) {
      Type resolved = resolve(v, components);
      if (resolved.code == ALL_OF) resolved = merged(resolved, components);
      String name = resolved.qualifiedName;
      names.add(name);
      if (wanted != null && name != null && (name.equals(wanted) || simpleName(name).equals(wanted))) {
        return resolved;
      }
    }
    if (wanted == null && oneOf.oneOf.size() == 1) return resolve(oneOf.oneOf.get(0), components);
    throw new IllegalArgumentException(
        path + ": name the variant with \"" + TYPE_KEY + "\", one of " + names);
  }

  private static void encodeValue(
      Doc doc, String name, Object value, Type type, Map<String, Type> components, String path) {
    Type t = resolve(type, components);
    if (t.code == ARRAY) {
      Type item = t.item == null ? Type.of(STRING) : t.item;
      // A single value where a list is declared: a list of one (what an untyped caller sends).
      JSONArray values = value instanceof JSONArray ? (JSONArray) value : new JSONArray().put(value);
      Prop prop = new Prop(kind(resolve(item, components), path));
      for (int i = 0; i < values.length(); i++) {
        Object v = values.opt(i);
        if (v == null || v == JSONObject.NULL) {
          throw new IllegalArgumentException(path + "[" + i + "]: a list cannot hold null");
        }
        prop.values.add(scalar(v, item, components, path + "[" + i + "]"));
      }
      doc.properties.put(name, prop);
      return;
    }
    if (value instanceof JSONArray) {
      throw new IllegalArgumentException(path + ": expected " + typeName(t) + ", not a list");
    }
    Prop prop = new Prop(kind(t, path));
    prop.values.add(scalar(value, t, components, path));
    doc.properties.put(name, prop);
  }

  private static Kind kind(Type t, String path) {
    switch (t.code) {
      case BOOLEAN:
        return Kind.BOOLEAN;
      case BYTES:
        return Kind.BYTES;
      case DOUBLE:
      case FLOAT:
        return Kind.DOUBLE;
      case LONG:
      case INT:
        return Kind.LONG;
      case STRING:
        return Kind.STRING;
      case OBJECT:
      case ALL_OF:
      case ONE_OF:
      case REFERENCE:
        return Kind.DOCUMENT;
      case PARCELABLE:
        throw new IllegalArgumentException(path + ": a Parcelable cannot be passed as JSON");
      default:
        throw new IllegalArgumentException(path + ": " + typeName(t) + " cannot be passed");
    }
  }

  private static Object scalar(Object value, Type type, Map<String, Type> components, String path) {
    Type t = resolve(type, components);
    switch (t.code) {
      case BOOLEAN:
        if (value instanceof Boolean) return value;
        break;
      case BYTES:
        if (value instanceof String) {
          try {
            return Base64.getDecoder().decode((String) value);
          } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(path + ": expected base64 bytes: " + e.getMessage());
          }
        }
        break;
      case DOUBLE:
      case FLOAT:
        if (value instanceof Number) return ((Number) value).doubleValue();
        break;
      case LONG:
      case INT:
        if (value instanceof Number) {
          Number n = (Number) value;
          boolean integral =
              value instanceof Integer
                  || value instanceof Long
                  || value instanceof Short
                  || value instanceof Byte
                  || (n.doubleValue() == Math.rint(n.doubleValue()) && !Double.isInfinite(n.doubleValue()));
          if (integral) {
            long l = n.longValue();
            if (t.code == INT && (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE)) {
              throw new IllegalArgumentException(path + ": " + l + " does not fit an Int");
            }
            return l;
          }
        }
        break;
      case STRING:
        if (value instanceof String) return value;
        break;
      case OBJECT:
      case ALL_OF:
      case ONE_OF:
        if (value instanceof JSONObject) return encodeObject((JSONObject) value, t, components, path);
        break;
      default:
        kind(t, path);
        break;
    }
    throw new IllegalArgumentException(
        path + ": expected " + typeName(t) + ", got " + jsonTypeName(value) + " " + value);
  }

  /** [json] as a document, each property by its JSON type (strings, numbers, booleans, objects). */
  public static Doc encodeInferred(JSONObject json) {
    Doc doc = new Doc();
    for (Iterator<String> keys = json.keys(); keys.hasNext(); ) {
      String name = keys.next();
      Object value = json.opt(name);
      if (value == null || value == JSONObject.NULL) continue;
      inferInto(doc, name, value);
    }
    return doc;
  }

  private static void inferInto(Doc doc, String name, Object value) {
    JSONArray values = value instanceof JSONArray ? (JSONArray) value : new JSONArray().put(value);
    if (values.length() == 0) return;
    Object first = values.opt(0);
    Kind kind;
    if (first instanceof String) kind = Kind.STRING;
    else if (first instanceof Boolean) kind = Kind.BOOLEAN;
    else if (first instanceof Integer || first instanceof Long) kind = Kind.LONG;
    else if (first instanceof Number) kind = Kind.DOUBLE;
    else if (first instanceof JSONObject) kind = Kind.DOCUMENT;
    else {
      throw new IllegalArgumentException(
          "parameter " + name + " is not a string, number, boolean or object: " + first);
    }
    Prop prop = new Prop(kind);
    for (int i = 0; i < values.length(); i++) {
      Object v = values.opt(i);
      switch (kind) {
        case STRING:
          prop.values.add(String.valueOf(v));
          break;
        case BOOLEAN:
          prop.values.add(v instanceof Boolean ? v : Boolean.parseBoolean(String.valueOf(v)));
          break;
        case LONG:
          prop.values.add(((Number) v).longValue());
          break;
        case DOUBLE:
          prop.values.add(((Number) v).doubleValue());
          break;
        default:
          prop.values.add(encodeInferred((JSONObject) v));
          break;
      }
    }
    doc.properties.put(name, prop);
  }

  /**
   * [doc], a result document of [f], as JSON: the return value as the type [f] declares (a list
   * always a list, an {@code Int} a number, bytes base64, a {@code oneOf} object with its {@code
   * "@type"}). Without a typed [f], as {@link #decodeInferred}.
   */
  public static JSONObject decode(Doc doc, Function f) {
    if (f == null || !f.typed) return decodeInferred(doc);
    Type root = Type.of(OBJECT);
    root.properties.put(RETURN_VALUE, f.response);
    return decodeObject(doc, root, f.components);
  }

  private static JSONObject decodeObject(Doc doc, Type type, Map<String, Type> components) {
    Type t = resolve(type, components);
    if (t.code == ALL_OF) t = merged(t, components);
    JSONObject out = new JSONObject();
    if (t.code == ONE_OF) {
      Type chosen = null;
      for (Type v : t.oneOf) {
        Type resolved = resolve(v, components);
        if (resolved.code == ALL_OF) resolved = merged(resolved, components);
        if (doc.schemaType.equals(resolved.qualifiedName)) chosen = resolved;
      }
      if (!doc.schemaType.isEmpty()) put(out, TYPE_KEY, doc.schemaType);
      if (chosen == null) {
        for (Map.Entry<String, Prop> e : doc.properties.entrySet()) {
          put(out, e.getKey(), inferredValue(e.getValue()));
        }
        return out;
      }
      t = chosen;
    }
    for (Map.Entry<String, Prop> e : doc.properties.entrySet()) {
      Type declared = t.properties.get(e.getKey());
      put(
          out,
          e.getKey(),
          declared == null ? inferredValue(e.getValue()) : decodeValue(e.getValue(), declared, components));
    }
    return out;
  }

  private static Object decodeValue(Prop prop, Type type, Map<String, Type> components) {
    Type t = resolve(type, components);
    if (t.code == ARRAY) {
      JSONArray array = new JSONArray();
      Type item = t.item == null ? Type.of(STRING) : t.item;
      for (Object v : prop.values) array.put(decodeScalar(v, item, components));
      return array;
    }
    if (prop.values.isEmpty()) return JSONObject.NULL;
    return decodeScalar(prop.values.get(0), t, components);
  }

  private static Object decodeScalar(Object v, Type type, Map<String, Type> components) {
    if (v instanceof Doc) return decodeObject((Doc) v, type, components);
    if (v instanceof byte[]) return Base64.getEncoder().encodeToString((byte[]) v);
    Type t = resolve(type, components);
    if ((t.code == INT || t.code == LONG) && v instanceof Number) return ((Number) v).longValue();
    return v;
  }

  /** [doc]'s properties as JSON: one value as itself, several as an array. */
  public static JSONObject decodeInferred(Doc doc) {
    JSONObject out = new JSONObject();
    for (Map.Entry<String, Prop> e : doc.properties.entrySet()) {
      put(out, e.getKey(), inferredValue(e.getValue()));
    }
    return out;
  }

  private static Object inferredValue(Prop prop) {
    JSONArray array = new JSONArray();
    for (Object v : prop.values) {
      if (v instanceof Doc) array.put(decodeInferred((Doc) v));
      else if (v instanceof byte[]) array.put(Base64.getEncoder().encodeToString((byte[]) v));
      else array.put(v);
    }
    return array.length() == 1 ? array.opt(0) : array;
  }

  // ---------------------------------------------------------------------------------------------
  // Description.

  /** [f] as the {@code appfunctions} command's {@code describe} lists it. */
  public static JSONObject describe(Function f) {
    JSONObject out = new JSONObject();
    put(out, "id", f.id);
    if (!f.description.isEmpty()) put(out, "description", f.description);
    if (f.enabledByDefault != null) put(out, "enabledByDefault", f.enabledByDefault);
    if (f.scope != null) put(out, "scope", f.scope);
    if (f.accessLevel != null) put(out, "accessLevel", f.accessLevel);
    if (f.schemaName != null) {
      JSONObject schema = new JSONObject();
      put(schema, "category", f.schemaCategory);
      put(schema, "name", f.schemaName);
      put(schema, "version", f.schemaVersion);
      put(out, "schema", schema);
    }
    if (f.deprecation != null) put(out, "deprecated", f.deprecation);
    put(out, "asset", f.asset);
    put(out, "typed", f.typed);
    put(out, "inputSchema", inputSchema(f));
    put(out, "outputSchema", outputSchema(f));
    return out;
  }

  // ---------------------------------------------------------------------------------------------

  static String simpleName(String qualified) {
    int cut = Math.max(qualified.lastIndexOf('.'), qualified.lastIndexOf('$'));
    return cut < 0 ? qualified : qualified.substring(cut + 1);
  }

  private static String typeName(Type t) {
    switch (t.code) {
      case UNIT:
        return "nothing";
      case BOOLEAN:
        return "a boolean";
      case BYTES:
        return "base64 bytes";
      case DOUBLE:
        return "a Double";
      case FLOAT:
        return "a Float";
      case LONG:
        return "a Long";
      case INT:
        return "an Int";
      case STRING:
        return "a string";
      case ARRAY:
        return "a list";
      case PARCELABLE:
        return "a Parcelable";
      default:
        return t.qualifiedName == null ? "an object" : "a " + simpleName(t.qualifiedName);
    }
  }

  private static String jsonTypeName(Object value) {
    if (value instanceof String) return "a string";
    if (value instanceof Boolean) return "a boolean";
    if (value instanceof Number) return "a number";
    if (value instanceof JSONObject) return "an object";
    if (value instanceof JSONArray) return "a list";
    return "a value";
  }

  private static List<Element> children(Element parent) {
    List<Element> out = new ArrayList<>();
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element) out.add((Element) n);
    }
    return out;
  }

  private static List<Element> children(Element parent, String tag) {
    List<Element> out = new ArrayList<>();
    for (Element e : children(parent)) if (e.getTagName().equals(tag)) out.add(e);
    return out;
  }

  private static Element child(Element parent, String tag) {
    for (Element e : children(parent)) if (e.getTagName().equals(tag)) return e;
    return null;
  }

  private static String text(Element parent, String tag) {
    Element e = child(parent, tag);
    return e == null ? null : e.getTextContent().trim();
  }

  private static String firstText(Element parent, String... tags) {
    for (String tag : tags) {
      String value = text(parent, tag);
      if (value != null && !value.isEmpty()) return value;
    }
    return null;
  }

  private static String orEmpty(String s) {
    return s == null ? "" : s;
  }

  private static void put(JSONObject object, String key, Object value) {
    try {
      object.put(key, value);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}

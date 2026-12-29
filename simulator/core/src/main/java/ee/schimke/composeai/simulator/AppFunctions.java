package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * App Functions: the functions an app exposes to agents through an {@code AppFunctionService}
 * (the platform's, API 36, or androidx.appfunctions' {@code PlatformAppFunctionService}, which
 * extends it). The {@code appfunctions} command lists each service that handles {@code
 * android.app.appfunctions.AppFunctionService} and the function ids its metadata asset names
 * ({@code app_functions.xml} / {@code app_functions_v2.xml}, which androidx.appfunctions' compiler
 * generates), and with {@code execute} (a function id) and {@code params} (JSON, as the function's
 * parameter document) calls the service's {@code onExecuteFunction} as the system does when an
 * agent calls the app, from {@code com.android.shell} as {@code adb shell cmd app_function} does.
 *
 * <p>The reply carries the result document when the function answers at once; otherwise an {@code
 * appFunction} event carries it when it comes. Parameters map JSON to the document's properties by
 * type (string, long, double, boolean, nested object, or arrays of one of them), and the result
 * back. Execution needs {@code --sdk 36}: the platform type is API 36.
 */
public final class AppFunctions {

  static final String SERVICE_ACTION = "android.app.appfunctions.AppFunctionService";
  static final String[] METADATA_ASSETS = {"app_functions_v2.xml", "app_functions.xml"};

  /** The service properties naming its metadata asset, typed first. */
  static final String[] SERVICE_PROPERTIES = {
    "android.app.appfunctions.v2", "android.app.appfunctions"
  };

  /** What {@code adb shell cmd app_function execute-app-function} calls as. */
  static final String CALLER = "com.android.shell";

  /** The {@link DeviceBus} op another app's {@code executeAppFunction} sends. */
  public static final String BUS_OP = "appFunction.execute";

  /**
   * Runs the functions other apps on the device call ({@link SimulatorShadowAppFunctionManager}):
   * each with the caller's package, as the platform passes it, and the answer sent back.
   */
  static void serveOnBus(Application app) {
    DeviceBus.on(
        BUS_OP,
        (from, body, reply) -> {
          if (Build.VERSION.SDK_INT < 36) {
            reply.send(failure(1000, "App Functions need the platform's AppFunctionService: --sdk 36"));
            return;
          }
          String function = body.getString("function");
          ComponentName component;
          try {
            component = service(app, app.getPackageName(), function);
          } catch (IllegalStateException e) {
            // AppFunctionException.ERROR_FUNCTION_NOT_FOUND.
            reply.send(failure(1003, e.getMessage()));
            return;
          }
          Api36.execute(
              Navigator.serviceFor(component),
              app.getPackageName(),
              function,
              body.optJSONObject("params") == null ? new JSONObject() : body.getJSONObject("params"),
              metadata(app).function(function),
              from,
              reply::send);
        });
  }

  /** The {@code AppFunctionService} of [pkg], which must be the app's own. */
  public static ComponentName service(Application app, String pkg) {
    Intent intent = new Intent(SERVICE_ACTION).setPackage(pkg);
    for (ResolveInfo info : app.getPackageManager().queryIntentServices(intent, 0)) {
      if (info.serviceInfo != null) {
        return new ComponentName(info.serviceInfo.packageName, info.serviceInfo.name);
      }
    }
    throw new IllegalStateException(pkg + " declares no " + SERVICE_ACTION);
  }

  /** The app's own service that has [function], of those that declare one; the first for another. */
  public static ComponentName service(Application app, String pkg, String function) {
    AppFunctionMetadata.Function declared = metadata(app).function(function);
    ComponentName owner = null;
    if (declared != null) {
      Intent intent = new Intent(SERVICE_ACTION).setPackage(pkg);
      List<ComponentName> services = new ArrayList<>();
      for (ResolveInfo info : app.getPackageManager().queryIntentServices(intent, 0)) {
        if (info.serviceInfo != null) {
          services.add(new ComponentName(info.serviceInfo.packageName, info.serviceInfo.name));
        }
      }
      owner = servicesByAsset(app, services).get(declared.asset);
    }
    return owner == null ? service(app, pkg) : owner;
  }

  /** Whether the app's manifest asks for [permission]. */
  public static boolean declares(Application app, String permission) {
    try {
      String[] requested =
          app.getPackageManager()
              .getPackageInfo(app.getPackageName(), android.content.pm.PackageManager.GET_PERMISSIONS)
              .requestedPermissions;
      return requested != null && java.util.Arrays.asList(requested).contains(permission);
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  /** A result as {@link Api36} reports one, for an error the system raises itself. */
  public static JSONObject failure(int code, String message) {
    return new Protocol.Json()
        .put("error", new Protocol.Json().put("code", code).put("message", message).object())
        .object();
  }

  private final Application app;
  private final Protocol protocol;
  private int nextId = 1;

  AppFunctions(Application app, Protocol protocol) {
    this.app = app;
    this.protocol = protocol;
  }

  JSONObject command(JSONObject c) throws Exception {
    List<ComponentName> services = services();
    AppFunctionMetadata metadata = metadata(app);
    Map<String, ComponentName> byAsset = servicesByAsset(app, services);
    if (!c.has("execute")) {
      JSONArray list = new JSONArray();
      for (ComponentName service : services) {
        list.put(new Protocol.Json().put("service", service.getClassName()).object());
      }
      JSONArray ids = new JSONArray();
      for (AppFunctionMetadata.Function f : metadata.functions()) ids.put(f.id);
      Protocol.Json reply =
          new Protocol.Json()
              .put("package", app.getPackageName())
              .put("services", list)
              .put("functions", ids)
              .put("canExecute", Build.VERSION.SDK_INT >= 36);
      if (c.optBoolean("describe")) {
        JSONArray described = new JSONArray();
        for (AppFunctionMetadata.Function f : metadata.functions()) {
          JSONObject d = AppFunctionMetadata.describe(f);
          ComponentName owner = byAsset.get(f.asset);
          if (owner == null && !services.isEmpty()) owner = services.get(0);
          if (owner != null) d.put("service", owner.getClassName());
          described.put(d);
        }
        reply.put("metadata", described);
        if (!metadata.problems().isEmpty()) {
          reply.put("problems", new JSONArray(metadata.problems()));
        }
      }
      return reply.object();
    }
    if (services.isEmpty()) {
      throw new IllegalStateException("the app declares no " + SERVICE_ACTION);
    }
    if (Build.VERSION.SDK_INT < 36) {
      throw new IllegalStateException(
          "executing an app function needs the platform's AppFunctionService: launch with --sdk 36");
    }
    String function = c.getString("execute");
    AppFunctionMetadata.Function declared = metadata.function(function);
    ComponentName owner = declared == null ? null : byAsset.get(declared.asset);
    ComponentName component =
        c.has("service")
            ? new ComponentName(app.getPackageName(), qualify(c.getString("service")))
            : owner != null ? owner : services.get(0);
    int requestId = nextId++;
    JSONObject params = c.optJSONObject("params");
    Object[] outcome = {null};
    Api36.execute(
        Navigator.serviceFor(component),
        app.getPackageName(),
        function,
        params == null ? new JSONObject() : params,
        declared,
        CALLER,
        result -> {
          JSONObject event = result;
          try {
            event.put("requestId", requestId).put("function", c.getString("execute"));
          } catch (JSONException e) {
            throw new IllegalStateException(e);
          }
          if (Looper.myLooper() == Looper.getMainLooper() && outcome[0] == null) {
            outcome[0] = event;
          }
          new Handler(Looper.getMainLooper()).post(() -> protocol.event("appFunction", event));
        });
    Protocol.Json reply =
        new Protocol.Json()
            .put("requestId", requestId)
            .put("function", c.getString("execute"))
            .put("service", component.getClassName());
    if (outcome[0] != null) {
      JSONObject done = (JSONObject) outcome[0];
      reply.put("result", done.opt("result")).put("error", done.opt("error"));
    } else {
      reply.put("pending", true);
    }
    return reply.object();
  }

  private String qualify(String name) {
    return name.startsWith(".") ? app.getPackageName() + name : name;
  }

  /** The app's services that handle {@link #SERVICE_ACTION}. */
  private List<ComponentName> services() {
    List<ComponentName> found = new ArrayList<>();
    Intent intent = new Intent(SERVICE_ACTION).setPackage(app.getPackageName());
    for (ResolveInfo info : app.getPackageManager().queryIntentServices(intent, 0)) {
      if (info.serviceInfo != null) {
        found.add(new ComponentName(info.serviceInfo.packageName, info.serviceInfo.name));
      }
    }
    return found;
  }

  private static AppFunctionMetadata metadata;

  /**
   * The app's App Functions metadata: every XML asset whose root is {@code <appfunctions>}, since
   * androidx.appfunctions 1.0 names each service's file after the service ({@code
   * appFunctionXmlFileName}) and the manifest's {@code android.app.appfunctions.v2} property points
   * at it; {@code app_functions_v2.xml} / {@code app_functions.xml} are the names before. Read once:
   * the assets are the APK's.
   */
  public static synchronized AppFunctionMetadata metadata(Application app) {
    if (metadata != null) return metadata;
    AppFunctionMetadata read = new AppFunctionMetadata();
    java.util.LinkedHashSet<String> assets = new java.util.LinkedHashSet<>();
    for (String asset : METADATA_ASSETS) assets.add(asset);
    try {
      String[] listed = app.getAssets().list("");
      if (listed != null) {
        java.util.Arrays.sort(listed);
        for (String asset : listed) if (asset.endsWith(".xml")) assets.add(asset);
      }
    } catch (Exception e) {
      // Listing failed: the fixed names are still tried.
    }
    for (String asset : assets) {
      try (InputStream in = app.getAssets().open(asset)) {
        read.read(asset, in);
      } catch (java.io.FileNotFoundException e) {
        // Not in this APK.
      } catch (Exception e) {
        // Unreadable: not App Functions metadata as far as this is concerned.
      }
    }
    metadata = read;
    return read;
  }

  /**
   * Each service's metadata asset, from its manifest {@code <property
   * android:name="android.app.appfunctions.v2">} (or the legacy {@code android.app.appfunctions}),
   * where the package manager has properties.
   */
  private static Map<String, ComponentName> servicesByAsset(
      Application app, List<ComponentName> services) {
    Map<String, ComponentName> out = new HashMap<>();
    for (ComponentName service : services) {
      for (String name : SERVICE_PROPERTIES) {
        try {
          String asset = app.getPackageManager().getProperty(name, service).getString();
          if (asset != null) out.putIfAbsent(asset, service);
        } catch (Throwable e) {
          // No such property, or no properties before API 31 / in this package manager.
        }
      }
    }
    return out;
  }

  /** The API 36 types, loaded only on a level that has them. */
  public static final class Api36 {
    public interface Result {
      void accept(JSONObject result);
    }

    public static void execute(
        Service service,
        String pkg,
        String function,
        JSONObject params,
        AppFunctionMetadata.Function declared,
        String caller,
        Result result)
        throws Exception {
      if (!(service instanceof android.app.appfunctions.AppFunctionService)) {
        throw new IllegalStateException(
            service.getClass().getName() + " is not an android.app.appfunctions.AppFunctionService");
      }
      AppFunctionMetadata.Doc parameters;
      try {
        parameters = AppFunctionMetadata.encode(params, declared);
      } catch (IllegalArgumentException e) {
        // No parameter document can hold it: the call never reaches the app.
        result.accept(
            failure(
                1001, // AppFunctionException.ERROR_INVALID_ARGUMENT
                "not sent to the app, as no parameter document can hold it: " + e.getMessage()));
        return;
      }
      android.app.appfunctions.ExecuteAppFunctionRequest request =
          new android.app.appfunctions.ExecuteAppFunctionRequest.Builder(pkg, function)
              .setParameters(document(parameters))
              .build();
      android.os.OutcomeReceiver<
              android.app.appfunctions.ExecuteAppFunctionResponse,
              android.app.appfunctions.AppFunctionException>
          receiver =
              new android.os.OutcomeReceiver<>() {
                @Override
                public void onResult(android.app.appfunctions.ExecuteAppFunctionResponse response) {
                  result.accept(
                      new Protocol.Json()
                          .put(
                              "result",
                              AppFunctionMetadata.decode(doc(response.getResultDocument()), declared))
                          .object());
                }

                @Override
                public void onError(android.app.appfunctions.AppFunctionException error) {
                  result.accept(
                      new Protocol.Json()
                          .put(
                              "error",
                              new Protocol.Json()
                                  .put("code", error.getErrorCode())
                                  .put("message", error.getMessage())
                                  .object())
                          .object());
                }
              };
      ((android.app.appfunctions.AppFunctionService) service)
          .onExecuteFunction(
              request,
              caller,
              new android.content.pm.SigningInfo(),
              new android.os.CancellationSignal(),
              receiver);
    }

    /** [json] as a document, each property by its JSON type. */
    public static android.app.appsearch.GenericDocument document(JSONObject json) throws JSONException {
      return document(AppFunctionMetadata.encodeInferred(json));
    }

    /** [doc] as the platform's document. */
    public static android.app.appsearch.GenericDocument document(AppFunctionMetadata.Doc doc) {
      android.app.appsearch.GenericDocument.Builder<?> builder =
          new android.app.appsearch.GenericDocument.Builder<>("", "", doc.schemaType);
      for (Map.Entry<String, AppFunctionMetadata.Prop> e : doc.properties.entrySet()) {
        String name = e.getKey();
        List<Object> values = e.getValue().values;
        int n = values.size();
        switch (e.getValue().kind) {
          case STRING:
            builder.setPropertyString(name, values.toArray(new String[0]));
            break;
          case LONG:
            long[] longs = new long[n];
            for (int i = 0; i < n; i++) longs[i] = (Long) values.get(i);
            builder.setPropertyLong(name, longs);
            break;
          case DOUBLE:
            double[] doubles = new double[n];
            for (int i = 0; i < n; i++) doubles[i] = (Double) values.get(i);
            builder.setPropertyDouble(name, doubles);
            break;
          case BOOLEAN:
            boolean[] booleans = new boolean[n];
            for (int i = 0; i < n; i++) booleans[i] = (Boolean) values.get(i);
            builder.setPropertyBoolean(name, booleans);
            break;
          case BYTES:
            builder.setPropertyBytes(name, values.toArray(new byte[0][]));
            break;
          case DOCUMENT:
            android.app.appsearch.GenericDocument[] nested =
                new android.app.appsearch.GenericDocument[n];
            for (int i = 0; i < n; i++) nested[i] = document((AppFunctionMetadata.Doc) values.get(i));
            builder.setPropertyDocument(name, nested);
            break;
        }
      }
      return builder.build();
    }

    /** [doc]'s properties as JSON: one value as itself, several as an array. */
    public static JSONObject json(android.app.appsearch.GenericDocument doc) {
      return AppFunctionMetadata.decodeInferred(doc(doc));
    }

    /** The platform's document as a {@link AppFunctionMetadata.Doc}. */
    public static AppFunctionMetadata.Doc doc(android.app.appsearch.GenericDocument doc) {
      AppFunctionMetadata.Doc out = new AppFunctionMetadata.Doc();
      if (doc == null) return out;
      out.schemaType = doc.getSchemaType() == null ? "" : doc.getSchemaType();
      for (String name : doc.getPropertyNames()) {
        Object value = doc.getProperty(name);
        AppFunctionMetadata.Prop prop;
        if (value instanceof String[]) {
          prop = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.STRING);
          for (String v : (String[]) value) prop.values.add(v);
        } else if (value instanceof long[]) {
          prop = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.LONG);
          for (long v : (long[]) value) prop.values.add(v);
        } else if (value instanceof double[]) {
          prop = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.DOUBLE);
          for (double v : (double[]) value) prop.values.add(v);
        } else if (value instanceof boolean[]) {
          prop = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.BOOLEAN);
          for (boolean v : (boolean[]) value) prop.values.add(v);
        } else if (value instanceof byte[][]) {
          prop = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.BYTES);
          for (byte[] v : (byte[][]) value) prop.values.add(v);
        } else if (value instanceof android.app.appsearch.GenericDocument[]) {
          prop = new AppFunctionMetadata.Prop(AppFunctionMetadata.Kind.DOCUMENT);
          for (android.app.appsearch.GenericDocument v :
              (android.app.appsearch.GenericDocument[]) value) {
            prop.values.add(doc(v));
          }
        } else {
          continue;
        }
        out.properties.put(name, prop);
      }
      return out;
    }

    private Api36() {}
  }

  /**
   * What an agent's {@code searchAppFunctions} finds. The types are API 37's, which this module
   * must compile without, and some of their constructors are hidden: they are made reflectively.
   */
  public static final class Api37 {
    private static final String TYPES = "android.app.appfunctions.";

    /**
     * [metadata]'s functions that [spec] (an {@code AppFunctionSearchSpec}) asks for, as the {@code
     * android.app.appfunctions.AppFunctionMetadata} the system returns for [pkg]. An app finds its
     * own functions without a permission.
     */
    public static List<Object> search(AppFunctionMetadata metadata, String pkg, Object spec)
        throws ReflectiveOperationException {
      List<Object> found = new ArrayList<>();
      if (!allows(get(spec, "getPackageNames"), pkg)) return found;
      Object names = get(spec, "getFunctionNames");
      Object category = get(spec, "getSchemaCategory");
      Object schema = get(spec, "getSchemaName");
      long minVersion = (Long) get(spec, "getMinSchemaVersion");
      Object scopes = get(spec, "getScopes");

      List<android.app.appsearch.GenericDocument> components = new ArrayList<>();
      for (AppFunctionMetadata.Doc doc : metadata.componentDocuments()) {
        components.add(Api36.document(doc));
      }
      Class<?> nameType = Class.forName(TYPES + "AppFunctionName");
      Class<?> schemaType = Class.forName(TYPES + "AppFunctionSchemaMetadata");
      Class<?> packageType = Class.forName(TYPES + "AppFunctionPackageMetadata");
      java.lang.reflect.Method createPackage =
          packageType.getDeclaredMethod("create", String.class, List.class);
      createPackage.setAccessible(true);
      Object packageMetadata = createPackage.invoke(null, pkg, components);
      java.lang.reflect.Constructor<?> create =
          Class.forName(TYPES + "AppFunctionMetadata")
              .getDeclaredConstructor(
                  nameType,
                  schemaType,
                  packageType,
                  android.app.appsearch.GenericDocument.class);
      create.setAccessible(true);
      for (AppFunctionMetadata.Function f : metadata.functions()) {
        Object name = nameType.getConstructor(String.class, String.class).newInstance(pkg, f.id);
        long version = version(f.schemaVersion);
        if (!allows(names, name)
            || (category != null && !category.equals(f.schemaCategory))
            || (schema != null && !schema.equals(f.schemaName))
            || version < minVersion) {
          continue;
        }
        Object schemaMetadata =
            f.schemaCategory == null || f.schemaName == null
                ? null
                : schemaType
                    .getConstructor(String.class, String.class, long.class)
                    .newInstance(f.schemaCategory, f.schemaName, version);
        Object entry =
            create.newInstance(name, schemaMetadata, packageMetadata, Api36.document(f.document));
        if (allows(scopes, get(entry, "getScope"))) found.add(entry);
      }
      return found;
    }

    /**
     * The {@code AppFunctionState} of each of [names] ({@code AppFunctionName}s) that [metadata]
     * declares for [pkg]: enabled as declared.
     */
    public static List<Object> states(AppFunctionMetadata metadata, String pkg, List<?> names)
        throws ReflectiveOperationException {
      List<Object> states = new ArrayList<>();
      java.lang.reflect.Constructor<?> create =
          Class.forName(TYPES + "AppFunctionState")
              .getDeclaredConstructor(
                  Class.forName(TYPES + "AppFunctionName"),
                  boolean.class,
                  android.util.ArraySet.class);
      create.setAccessible(true);
      for (Object name : names) {
        if (!pkg.equals(get(name, "getPackageName"))) continue;
        AppFunctionMetadata.Function f =
            metadata.function((String) get(name, "getFunctionIdentifier"));
        if (f == null) continue;
        states.add(create.newInstance(name, f.enabledByDefault, new android.util.ArraySet<>()));
      }
      return states;
    }

    /** An {@code AppFunctionObservation} of functions that never change. */
    public static Object observation() throws ReflectiveOperationException {
      Class<?> type = Class.forName(TYPES + "AppFunctionObservation");
      return java.lang.reflect.Proxy.newProxyInstance(
          type.getClassLoader(),
          new Class<?>[] {type},
          (proxy, method, args) -> {
            switch (method.getName()) {
              case "equals":
                return proxy == args[0];
              case "hashCode":
                return System.identityHashCode(proxy);
              case "toString":
                return "AppFunctionObservation";
              default:
                return null; // cancel()
            }
          });
    }

    /** Whether a search's [filter], where absent or empty means any, lets [value] through. */
    private static boolean allows(Object filter, Object value) {
      java.util.Collection<?> allowed = (java.util.Collection<?>) filter;
      return allowed == null || allowed.isEmpty() || allowed.contains(value);
    }

    private static Object get(Object target, String getter) throws ReflectiveOperationException {
      return target.getClass().getMethod(getter).invoke(target);
    }

    private static long version(String text) {
      try {
        return text == null ? 0 : Long.parseLong(text.trim());
      } catch (NumberFormatException e) {
        return 0;
      }
    }

    private Api37() {}
  }
}

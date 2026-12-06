package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowServiceManager;

/**
 * Android Automotive OS and Android Auto system services for a {@link FormFactor#CAR} launch:
 *
 * <ul>
 *   <li>System features: {@code android.software.car.templates_host} always, and {@code
 *       android.hardware.type.automotive} for AAOS launches (omitted for projected Android Auto
 *       phone APKs so {@code CarHardwareManager} and app code pick the projected path instead of
 *       requiring {@code app-automotive}).
 *   <li>{@code car_service} ({@code android.car.ICar}) in {@code ServiceManager} and bound to
 *       {@code com.android.car} / {@code android.car.ICar}, backing {@code Car.createCar}, {@code
 *       CarPropertyManager} ({@code "property"}), and {@code CarUxRestrictionsManager} ({@code
 *       "uxrestriction"}) without the 5-second {@code car_service} timeout.
 *   <li>{@code content://androidx.car.app.connection} ({@code CarConnection}), reporting {@code
 *       CONNECTION_TYPE_NATIVE} (1) for AAOS and {@code CONNECTION_TYPE_PROJECTION} (2) for
 *       projected Android Auto.
 * </ul>
 */
public final class CarSystemServices {

  static final String TEMPLATES_HOST_FEATURE = "android.software.car.templates_host";
  static final String CAR_CONNECTION_AUTHORITY = "androidx.car.app.connection";
  static final String CAR_CONNECTION_COLUMN = "CarConnectionState";
  static final int CONNECTION_TYPE_NATIVE = 1;
  static final int CONNECTION_TYPE_PROJECTION = 2;

  private static final String CAR_SERVICE = "car_service";
  private static final String ICAR_CLASS = "android.car.ICar";
  private static final String ICAR_PROPERTY_CLASS = "android.car.hardware.property.ICarProperty";
  private static final String ICAR_UX_CLASS =
      "android.car.drivingstate.ICarUxRestrictionsManager";
  private static final String CAR_APP_ACTIVITY = "androidx.car.app.activity.CarAppActivity";
  private static final String CAR_METADATA_SERVICE =
      "androidx.car.app.CarAppMetadataHolderService";
  private static final String CAR_HARDWARE_METADATA =
      "androidx.car.app.CarAppMetadataHolderService.CAR_HARDWARE_MANAGER";
  private static final ComponentName CAR_SERVICE_COMPONENT =
      new ComponentName("com.android.car", "com.android.car.CarService");
  private static final int CAR_CONNECTION_EMBEDDED = 5;

  private CarSystemServices() {}

  /** Installs car features, {@code CarConnection}, and the AAOS {@code car_service} binder. */
  public static void install(Application app) {
    boolean projected = isProjectedAuto(app);
    installFeatures(app, projected);
    installCarConnectionProvider(projected ? CONNECTION_TYPE_PROJECTION : CONNECTION_TYPE_NATIVE);
    installCarService(app);
  }

  /**
   * Whether [app] is a projected Android Auto phone app rather than a standalone Android Automotive
   * OS app. AAOS apps declare {@code android.hardware.type.automotive} or ship {@code
   * AutomotiveCarHardwareManager}; projected phone apps carry a phone launcher activity alongside a
   * {@code CarAppService} (or ship {@code ProjectedCarHardwareManager}).
   */
  static boolean isProjectedAuto(Application app) {
    if (declaresRequiredAutomotiveFeature(app)) return false;
    if (CarAppHost.find(app) == null) return false;
    String hwManager = hardwareManagerMetadata(app);
    if (hwManager != null) {
      if (hwManager.contains("ProjectedCarHardwareManager")) return true;
      if (hwManager.contains("AutomotiveCarHardwareManager")) return false;
    }
    return hasPhoneLauncherActivity(app);
  }

  private static boolean declaresRequiredAutomotiveFeature(Application app) {
    try {
      PackageInfo info =
          app.getPackageManager()
              .getPackageInfo(app.getPackageName(), PackageManager.GET_CONFIGURATIONS);
      if (info == null || info.reqFeatures == null) return false;
      for (FeatureInfo feature : info.reqFeatures) {
        if (PackageManager.FEATURE_AUTOMOTIVE.equals(feature.name)
            && (feature.flags & FeatureInfo.FLAG_REQUIRED) != 0) {
          return true;
        }
      }
    } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
      // Fall through to metadata / activity checks.
    }
    return false;
  }

  private static String hardwareManagerMetadata(Application app) {
    try {
      ServiceInfo info =
          app.getPackageManager()
              .getServiceInfo(
                  new ComponentName(app.getPackageName(), CAR_METADATA_SERVICE),
                  PackageManager.GET_META_DATA | PackageManager.MATCH_DISABLED_COMPONENTS);
      Bundle meta = info == null ? null : info.metaData;
      return meta == null ? null : meta.getString(CAR_HARDWARE_METADATA);
    } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
      return null;
    }
  }

  private static boolean hasPhoneLauncherActivity(Application app) {
    Intent launcher =
        new Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(app.getPackageName());
    List<ResolveInfo> found = app.getPackageManager().queryIntentActivities(launcher, 0);
    if (found == null) return false;
    for (ResolveInfo r : found) {
      if (r.activityInfo != null && !CAR_APP_ACTIVITY.equals(r.activityInfo.name)) {
        return true;
      }
    }
    return false;
  }

  private static void installFeatures(Application app, boolean projected) {
    ShadowPackageManager shadow = Shadow.extract(app.getPackageManager());
    shadow.setSystemFeature(TEMPLATES_HOST_FEATURE, true);
    if (!projected) {
      shadow.setSystemFeature(PackageManager.FEATURE_AUTOMOTIVE, true);
    }
  }

  private static void installCarConnectionProvider(int connectionType) {
    ContentProvider provider = new CarConnectionProvider(connectionType);
    ShadowContentResolver.registerProviderInternal(CAR_CONNECTION_AUTHORITY, provider);
  }

  @SuppressWarnings("unchecked")
  private static void installCarService(Application app) {
    ClassLoader loader = app.getClassLoader();
    Class<? extends IInterface> iCarType;
    try {
      iCarType = (Class<? extends IInterface>) Class.forName(ICAR_CLASS, false, loader);
    } catch (ClassNotFoundException e) {
      // Framework jar without android.car.
      return;
    }

    Map<String, IBinder> services = new HashMap<>();
    IBinder propertyBinder = createCarPropertyBinder(loader);
    if (propertyBinder != null) services.put("property", propertyBinder);
    IBinder uxBinder = createCarUxRestrictionsBinder(loader);
    if (uxBinder != null) services.put("uxrestriction", uxBinder);

    Binder carBinder = new Binder();
    IInterface carService =
        (IInterface)
            Proxy.newProxyInstance(
                iCarType.getClassLoader(),
                new Class<?>[] {iCarType},
                (proxy, method, args) -> {
                  switch (method.getName()) {
                    case "asBinder":
                      return carBinder;
                    case "getCarService":
                      String name = args != null && args.length > 0 ? (String) args[0] : null;
                      return name == null ? null : services.get(name);
                    case "getCarConnectionType":
                      return CAR_CONNECTION_EMBEDDED;
                    case "isFeatureEnabled":
                      String feature = args != null && args.length > 0 ? (String) args[0] : null;
                      return feature != null
                          && (services.containsKey(feature)
                              || "info".equals(feature)
                              || "car_navigation_service".equals(feature));
                    case "getAllEnabledFeatures":
                      return Arrays.asList("property", "uxrestriction", "info");
                    case "getAllPendingDisabledFeatures":
                    case "getAllPendingEnabledFeatures":
                      return Collections.emptyList();
                    case "equals":
                      return proxy == args[0];
                    case "hashCode":
                      return System.identityHashCode(proxy);
                    case "toString":
                      return "CarSystemServices[ICar]";
                    default:
                      return defaultValue(method.getReturnType());
                  }
                });
    carBinder.attachInterface(carService, ICAR_CLASS);
    ShadowServiceManager.addBinderService(CAR_SERVICE, iCarType, carService);

    // Car.startCarService() also calls context.bindService(Intent("android.car.ICar")
    // .setPackage("com.android.car"), ...); answer it with the same ICar binder so
    // onServiceConnected does not log "null binder service".
    ShadowApplication shadowApp = Shadow.extract(app);
    Intent byPackage = new Intent(ICAR_CLASS).setPackage("com.android.car");
    shadowApp.setComponentNameAndServiceForBindServiceForIntent(
        byPackage, CAR_SERVICE_COMPONENT, carBinder);
    ShadowPackageManager shadowPm = Shadow.extract(app.getPackageManager());
    ServiceInfo serviceInfo = shadowPm.addServiceIfNotPresent(CAR_SERVICE_COMPONENT);
    serviceInfo.exported = true;
    serviceInfo.enabled = true;
  }

  private static IBinder createCarPropertyBinder(ClassLoader loader) {
    try {
      Class<?> iface = Class.forName(ICAR_PROPERTY_CLASS, false, loader);
      Binder binder = new Binder();
      IInterface proxy =
          (IInterface)
              Proxy.newProxyInstance(
                  iface.getClassLoader(),
                  new Class<?>[] {iface},
                  (p, method, args) -> {
                    switch (method.getName()) {
                      case "asBinder":
                        return binder;
                      case "getPropertyList":
                        return emptyPropertyConfigList(loader);
                      case "getPropertyConfigList":
                        int[] requested =
                            args != null && args.length > 0 && args[0] instanceof int[]
                                ? (int[]) args[0]
                                : new int[0];
                        return emptyPropertyConfigListResult(loader, requested);
                      case "getSupportedNoReadPermPropIds":
                        return new int[0];
                      case "equals":
                        return p == args[0];
                      case "hashCode":
                        return System.identityHashCode(p);
                      case "toString":
                        return "CarSystemServices[ICarProperty]";
                      default:
                        return defaultValue(method.getReturnType());
                    }
                  });
      binder.attachInterface(proxy, ICAR_PROPERTY_CLASS);
      return binder;
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private static Object emptyPropertyConfigList(ClassLoader loader) {
    try {
      Class<?> listClass =
          Class.forName("com.android.car.internal.property.CarPropertyConfigList", true, loader);
      return listClass.getConstructor(List.class).newInstance(Collections.emptyList());
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object emptyPropertyConfigListResult(ClassLoader loader, int[] unsupportedIds) {
    try {
      Class<?> resultClass =
          Class.forName(
              "com.android.car.internal.property.GetPropertyConfigListResult", true, loader);
      Object result = resultClass.getConstructor().newInstance();
      resultClass.getField("carPropertyConfigList").set(result, emptyPropertyConfigList(loader));
      resultClass.getField("missingPermissionPropIds").set(result, new int[0]);
      resultClass.getField("unsupportedPropIds").set(result, unsupportedIds);
      return result;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static IBinder createCarUxRestrictionsBinder(ClassLoader loader) {
    try {
      Class<?> iface = Class.forName(ICAR_UX_CLASS, false, loader);
      Binder binder = new Binder();
      IInterface proxy =
          (IInterface)
              Proxy.newProxyInstance(
                  iface.getClassLoader(),
                  new Class<?>[] {iface},
                  (p, method, args) -> {
                    switch (method.getName()) {
                      case "asBinder":
                        return binder;
                      case "getCurrentUxRestrictions":
                        return baselineUxRestrictions(loader);
                      case "getRestrictionMode":
                        return "baseline";
                      case "getConfigs":
                      case "getStagedConfigs":
                        return Collections.emptyList();
                      case "equals":
                        return p == args[0];
                      case "hashCode":
                        return System.identityHashCode(p);
                      case "toString":
                        return "CarSystemServices[ICarUxRestrictionsManager]";
                      default:
                        return defaultValue(method.getReturnType());
                    }
                  });
      binder.attachInterface(proxy, ICAR_UX_CLASS);
      return binder;
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private static Object baselineUxRestrictions(ClassLoader loader) {
    try {
      Class<?> builderClass =
          Class.forName("android.car.drivingstate.CarUxRestrictions$Builder", true, loader);
      Object builder =
          builderClass
              .getConstructor(boolean.class, int.class, long.class)
              .newInstance(false, 0, 0L);
      return builderClass.getMethod("build").invoke(builder);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object defaultValue(Class<?> type) {
    if (type.isArray()) return Array.newInstance(type.getComponentType(), 0);
    if (type == boolean.class) return false;
    if (type == int.class) return 0;
    if (type == long.class) return 0L;
    if (type == short.class) return (short) 0;
    if (type == byte.class) return (byte) 0;
    if (type == char.class) return (char) 0;
    if (type == float.class) return 0f;
    if (type == double.class) return 0d;
    return null;
  }

  /**
   * Answers {@code androidx.car.app.connection.CarConnection} queries on {@code
   * content://androidx.car.app.connection} with a single {@code CarConnectionState} row.
   */
  static final class CarConnectionProvider extends ContentProvider {
    private final int connectionType;

    CarConnectionProvider(int connectionType) {
      this.connectionType = connectionType;
    }

    @Override
    public boolean onCreate() {
      return true;
    }

    @Override
    public Cursor query(
        Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
      MatrixCursor cursor = new MatrixCursor(new String[] {CAR_CONNECTION_COLUMN}, 1);
      cursor.addRow(new Object[] {connectionType});
      return cursor;
    }

    @Override
    public String getType(Uri uri) {
      return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
      return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
      return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
      return 0;
    }
  }
}

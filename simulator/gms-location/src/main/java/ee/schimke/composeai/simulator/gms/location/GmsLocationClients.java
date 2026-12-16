package ee.schimke.composeai.simulator.gms.location;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Dynamic proxy factories for Play services Location's four client interfaces ({@code
 * FusedLocationProviderClient}, {@code GeofencingClient}, {@code SettingsClient}, and {@code
 * ActivityRecognitionClient}).
 *
 * <p>Uses {@link Proxy} against the app's own class loader so apps on any {@code
 * play-services-location} 21.x release run without compile-time GMS stubs.
 */
public final class GmsLocationClients {

  static final String FUSED_CLIENT = "com.google.android.gms.location.FusedLocationProviderClient";
  static final String GEOFENCING_CLIENT = "com.google.android.gms.location.GeofencingClient";
  static final String SETTINGS_CLIENT = "com.google.android.gms.location.SettingsClient";
  static final String ACTIVITY_CLIENT = "com.google.android.gms.location.ActivityRecognitionClient";

  static final String FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION";
  static final String BACKGROUND_LOCATION = "android.permission.ACCESS_BACKGROUND_LOCATION";
  static final String COARSE_LOCATION = "android.permission.ACCESS_COARSE_LOCATION";

  private GmsLocationClients() {}

  /** Matches any client proxy created by this factory (for {@code GoogleApiAvailability}). */
  public static boolean isLocationClient(Object api) {
    if (api == null || !Proxy.isProxyClass(api.getClass())) return false;
    InvocationHandler handler = Proxy.getInvocationHandler(api);
    return handler instanceof LocationProxyHandler;
  }

  public static Object fusedClient(Context context, ClassLoader loader) {
    GmsLocation engine = GmsLocation.getOrCreate(context);
    return newProxy(loader, FUSED_CLIENT, new FusedHandler(engine, loader));
  }

  public static Object geofencingClient(Context context, ClassLoader loader) {
    GmsLocation engine = GmsLocation.getOrCreate(context);
    return newProxy(loader, GEOFENCING_CLIENT, new GeofencingHandler(engine, loader));
  }

  public static Object settingsClient(Context context, ClassLoader loader) {
    GmsLocation engine = GmsLocation.getOrCreate(context);
    return newProxy(loader, SETTINGS_CLIENT, new SettingsHandler(engine, loader));
  }

  public static Object activityRecognitionClient(Context context, ClassLoader loader) {
    GmsLocation engine = GmsLocation.getOrCreate(context);
    return newProxy(loader, ACTIVITY_CLIENT, new ActivityHandler(engine, loader));
  }

  private static Object newProxy(
      ClassLoader loader, String interfaceName, LocationProxyHandler handler) {
    try {
      Class<?> iface = Class.forName(interfaceName, false, loader);
      if (!iface.isInterface()) {
        throw new IllegalStateException(
            interfaceName + " is not an interface (requires play-services-location 21+)");
      }
      return Proxy.newProxyInstance(loader, new Class<?>[] {iface}, handler);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException("Play services Location class not found: " + interfaceName, e);
    }
  }

  private abstract static class LocationProxyHandler implements InvocationHandler {
    final GmsLocation engine;
    final ClassLoader loader;
    private final String label;

    LocationProxyHandler(GmsLocation engine, ClassLoader loader, String label) {
      this.engine = engine;
      this.loader = loader;
      this.label = label;
    }

    @Override
    public final Object invoke(Object proxy, Method method, Object[] args) {
      String name = method.getName();
      if ("toString".equals(name) && method.getParameterCount() == 0) {
        return "Simulated" + label;
      }
      if ("hashCode".equals(name) && method.getParameterCount() == 0) {
        return System.identityHashCode(proxy);
      }
      if ("equals".equals(name) && method.getParameterCount() == 1) {
        return proxy == args[0];
      }
      if ("getApiKey".equals(name) && method.getParameterCount() == 0) {
        return null;
      }
      Exception gmsErr = GmsLocationTasks.playServicesError(loader);
      if (gmsErr != null && returnsTask(method)) {
        return GmsLocationTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
      }
      return handle(name, method, args == null ? new Object[0] : args);
    }

    abstract Object handle(String name, Method method, Object[] args);

    Object ok(Object value) {
      return GmsLocationTasks.deferredResult(loader, engine.mainExecutor(), value);
    }

    Object fail(Exception error) {
      return GmsLocationTasks.deferredFailure(loader, engine.mainExecutor(), error);
    }

    /**
     * The Task Play services fails with when the app holds none of {@code anyOf}, as an emulator
     * words it, or null when it holds one. The order of {@code anyOf} is the order of the message.
     */
    Object refusedWithout(String... anyOf) {
      Context context = engine.context();
      if (context == null) return null;
      for (String permission : anyOf) {
        if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
          return null;
        }
      }
      int uid = context.getApplicationInfo().uid;
      String message =
          anyOf.length == 1
              ? "uid " + uid + " does not have " + anyOf[0] + "."
              : "uid " + uid + " does not have any of [" + String.join(", ", anyOf) + "].";
      return fail(new SecurityException(message));
    }

    private static boolean returnsTask(Method method) {
      return "com.google.android.gms.tasks.Task".equals(method.getReturnType().getName());
    }
  }

  private static final class FusedHandler extends LocationProxyHandler {
    FusedHandler(GmsLocation engine, ClassLoader loader) {
      super(engine, loader, "FusedLocationProviderClient");
    }

    @Override
    Object handle(String name, Method method, Object[] args) {
      Object refused = refusal(name);
      if (refused != null) return refused;
      switch (name) {
        case "getLastLocation":
          {
            ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
                "FusedLocationProviderClient.getLastLocation", "location", "Location", "fused");
            Location cached = engine.effectiveLastLocation();
            if (cached != null && args.length > 0 && !isFreshEnough(cached, args[0])) {
              return ok(null);
            }
            return ok(cached);
          }
        case "getCurrentLocation":
          ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
              "FusedLocationProviderClient.getCurrentLocation", "location", "Location", "fused");
          engine.markRequested();
          return handleGetCurrentLocation(args);
        case "getLocationAvailability":
          return ok(GmsLocation.createLocationAvailability(loader, engine.isAvailableToQuery()));
        case "requestLocationUpdates":
          ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
              "FusedLocationProviderClient.requestLocationUpdates", "location", "Location", "fused");
          engine.markRequested();
          return handleRequestUpdates(args);
        case "removeLocationUpdates":
          return handleRemoveUpdates(args);
        case "flushLocations":
          engine.flushLocations();
          return ok(null);
        case "setMockMode":
          if (args.length > 0 && args[0] instanceof Boolean) {
            engine.setMockMode((Boolean) args[0]);
          }
          return ok(null);
        case "setMockLocation":
          if (!engine.isMockMode()) {
            return GmsLocationTasks.deferredFailure(
                loader,
                engine.mainExecutor(),
                GmsLocationTasks.apiException(
                    loader, 10, "Mock mode must be enabled before calling setMockLocation"));
          }
          if (args.length > 0 && args[0] instanceof Location) {
            engine.setMockLocation((Location) args[0]);
          }
          return ok(null);
        default:
          return ok(null);
      }
    }

    /** Every call but removing updates needs a location permission; flushing names them coarse first. */
    private Object refusal(String name) {
      switch (name) {
        case "getLastLocation":
        case "getCurrentLocation":
        case "getLocationAvailability":
        case "requestLocationUpdates":
          return refusedWithout(FINE_LOCATION, COARSE_LOCATION);
        case "flushLocations":
          return refusedWithout(COARSE_LOCATION, FINE_LOCATION);
        default:
          return null;
      }
    }

    private static final long DEFAULT_CURRENT_LOCATION_MAX_AGE_MS = 60_000L;

    private Object handleGetCurrentLocation(Object[] args) {
      Object req = args.length > 0 ? args[0] : null;
      Object token = args.length >= 2 ? args[1] : null;
      try {
        Class<?> tcsClass =
            Class.forName("com.google.android.gms.tasks.TaskCompletionSource", false, loader);
        Object tcs = newTaskCompletionSource(tcsClass, token, loader);
        Method trySetResult = tcsClass.getMethod("trySetResult", Object.class);
        Object task = tcsClass.getMethod("getTask").invoke(tcs);
        if (isTokenCanceled(token)) {
          return task;
        }
        Location cached = engine.effectiveLastLocation();
        if (cached != null && isFreshEnough(cached, req, DEFAULT_CURRENT_LOCATION_MAX_AGE_MS)) {
          engine
              .mainExecutor()
              .execute(
                  () -> {
                    if (isTokenCanceled(token)) return;
                    try {
                      trySetResult.invoke(tcs, cached);
                    } catch (ReflectiveOperationException ignored) {
                    }
                  });
          return task;
        }
        java.util.function.Consumer<Location> waiter =
            fix ->
                engine
                    .mainExecutor()
                    .execute(
                        () -> {
                          if (isTokenCanceled(token)) return;
                          try {
                            trySetResult.invoke(tcs, fix);
                          } catch (ReflectiveOperationException ignored) {
                          }
                        });
        engine.awaitNextLocation(waiter);
        long durationMs = readDurationMillis(req);
        if (durationMs > 0 && durationMs < Long.MAX_VALUE) {
          scheduleTimeout(
              durationMs,
              () -> {
                engine.cancelPendingLocation(waiter);
                waiter.accept(null);
              });
        }
        if (token != null) {
          try {
            Class<?> listenerIface =
                Class.forName("com.google.android.gms.tasks.OnTokenCanceledListener", false, loader);
            Object cancelListener =
                Proxy.newProxyInstance(
                    loader,
                    new Class<?>[] {listenerIface},
                    (p, m, a) -> {
                      if ("onCanceled".equals(m.getName())) {
                        engine.cancelPendingLocation(waiter);
                      }
                      return null;
                    });
            token
                .getClass()
                .getMethod("onCanceledRequested", listenerIface)
                .invoke(token, cancelListener);
          } catch (ReflectiveOperationException ignored) {
          }
        }
        return task;
      } catch (ReflectiveOperationException e) {
        return ok(null);
      }
    }

    private static boolean isTokenCanceled(Object token) {
      if (token == null) return false;
      try {
        Method m = token.getClass().getMethod("isCancellationRequested");
        m.setAccessible(true);
        return Boolean.TRUE.equals(m.invoke(token));
      } catch (ReflectiveOperationException | RuntimeException ignored) {
        return false;
      }
    }

    private static long readDurationMillis(Object request) {
      if (request == null || request instanceof Integer) return 30_000L;
      try {
        Method m = request.getClass().getMethod("getDurationMillis");
        m.setAccessible(true);
        Object val = m.invoke(request);
        if (val instanceof Number) return ((Number) val).longValue();
      } catch (ReflectiveOperationException | RuntimeException ignored) {
      }
      return 30_000L;
    }

    private static void scheduleTimeout(long delayMs, Runnable onTimeout) {
      try {
        Looper mainLooper = Looper.getMainLooper();
        if (mainLooper != null) {
          new Handler(mainLooper).postDelayed(onTimeout, delayMs);
        }
      } catch (RuntimeException ignored) {
      }
    }

    private static boolean isFreshEnough(Location cached, Object request) {
      return isFreshEnough(cached, request, Long.MAX_VALUE);
    }

    private static boolean isFreshEnough(Location cached, Object request, long defaultMaxAgeMs) {
      long maxAgeMs = defaultMaxAgeMs;
      if (request != null && !(request instanceof Integer)) {
        try {
          Method m = request.getClass().getMethod("getMaxUpdateAgeMillis");
          m.setAccessible(true);
          Object val = m.invoke(request);
          if (val instanceof Number) {
            maxAgeMs = ((Number) val).longValue();
          }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
      }
      if (maxAgeMs == Long.MAX_VALUE) return true;
      if (maxAgeMs <= 0L) return false;
      try {
        long fixElapsedNs = cached.getElapsedRealtimeNanos();
        long nowElapsedNs = android.os.SystemClock.elapsedRealtimeNanos();
        if (fixElapsedNs > 0L && nowElapsedNs >= fixElapsedNs) {
          return (nowElapsedNs - fixElapsedNs) / 1_000_000L <= maxAgeMs;
        }
      } catch (RuntimeException | LinkageError ignored) {
      }
      long ageMs = ee.schimke.composeai.simulator.SimulatorHooks.currentTimeMillis() - cached.getTime();
      return ageMs <= maxAgeMs;
    }

    private static Object newTaskCompletionSource(
        Class<?> tcsClass, Object token, ClassLoader loader) throws ReflectiveOperationException {
      if (token != null) {
        try {
          Class<?> tokenCls =
              Class.forName("com.google.android.gms.tasks.CancellationToken", false, loader);
          return tcsClass.getDeclaredConstructor(tokenCls).newInstance(token);
        } catch (ReflectiveOperationException ignored) {
        }
      }
      return tcsClass.getDeclaredConstructor().newInstance();
    }

    private Object handleRequestUpdates(Object[] args) {
      Object req = args.length > 0 ? args[0] : null;
      int maxUpdates = readMaxUpdates(req);
      long durationMs = readRequestDurationMillis(req);
      float minDistanceMeters = readMinDistanceMeters(req);
      long minIntervalMs = readMinUpdateIntervalMillis(req);
      Location cached = engine.effectiveLastLocation();
      boolean replayCached = cached != null && isFreshEnough(cached, req);
      Executor exec = engine.mainExecutor();
      for (Object arg : args) {
        if (arg instanceof Executor) {
          exec = (Executor) arg;
        } else if (arg instanceof Looper) {
          Handler h = new Handler((Looper) arg);
          exec = h::post;
        }
      }
      for (Object arg : args) {
        if (arg == null) continue;
        if (arg instanceof PendingIntent) {
          engine.registerLocationPendingIntent(
              (PendingIntent) arg, maxUpdates, durationMs, minDistanceMeters, minIntervalMs);
          return ok(null);
        }
        if (isLocationCallback(arg)) {
          engine.registerLocationCallback(
              arg, exec, maxUpdates, durationMs, minDistanceMeters, minIntervalMs, replayCached);
          return ok(null);
        }
        if (isLocationListener(arg)) {
          engine.registerLocationListener(
              arg, exec, maxUpdates, durationMs, minDistanceMeters, minIntervalMs);
          return ok(null);
        }
      }
      return ok(null);
    }

    private static long readMinUpdateIntervalMillis(Object request) {
      if (request == null) return 0L;
      for (String method : new String[] {"getMinUpdateIntervalMillis", "getFastestInterval"}) {
        try {
          Method m = request.getClass().getMethod(method);
          m.setAccessible(true);
          Object val = m.invoke(request);
          if (val instanceof Number) {
            long ms = ((Number) val).longValue();
            return ms > 0L ? ms : 0L;
          }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
      }
      return 0L;
    }

    private static float readMinDistanceMeters(Object request) {
      if (request == null) return 0f;
      for (String method : new String[] {"getMinUpdateDistanceMeters", "getSmallestDisplacement"}) {
        try {
          Method m = request.getClass().getMethod(method);
          m.setAccessible(true);
          Object val = m.invoke(request);
          if (val instanceof Number) {
            float d = ((Number) val).floatValue();
            if (d > 0f) return d;
          }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
      }
      return 0f;
    }

    private static long readRequestDurationMillis(Object request) {
      if (request == null) return Long.MAX_VALUE;
      for (String method : new String[] {"getDurationMillis", "getExpirationDuration"}) {
        try {
          Method m = request.getClass().getMethod(method);
          m.setAccessible(true);
          Object val = m.invoke(request);
          if (val instanceof Number) {
            long d = ((Number) val).longValue();
            if (d > 0) return d;
          }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
      }
      return Long.MAX_VALUE;
    }

    private static int readMaxUpdates(Object request) {
      if (request == null) return Integer.MAX_VALUE;
      for (String method : new String[] {"getMaxUpdates", "getNumUpdates"}) {
        try {
          Method m = request.getClass().getMethod(method);
          m.setAccessible(true);
          Object val = m.invoke(request);
          if (val instanceof Number) {
            int n = ((Number) val).intValue();
            if (n > 0) return n;
          }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
      }
      return Integer.MAX_VALUE;
    }

    private Object handleRemoveUpdates(Object[] args) {
      for (Object arg : args) {
        if (arg == null) continue;
        if (arg instanceof PendingIntent) {
          engine.unregisterLocationPendingIntent((PendingIntent) arg);
        } else if (isLocationCallback(arg)) {
          engine.unregisterLocationCallback(arg);
        } else if (isLocationListener(arg)) {
          engine.unregisterLocationListener(arg);
        }
      }
      return ok(null);
    }

    private static boolean isLocationCallback(Object obj) {
      for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
        if ("com.google.android.gms.location.LocationCallback".equals(c.getName())) return true;
      }
      return false;
    }

    private static boolean isLocationListener(Object obj) {
      for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
        for (Class<?> iface : c.getInterfaces()) {
          if ("com.google.android.gms.location.LocationListener".equals(iface.getName())) {
            return true;
          }
        }
      }
      return false;
    }
  }

  private static final class GeofencingHandler extends LocationProxyHandler {
    GeofencingHandler(GmsLocation engine, ClassLoader loader) {
      super(engine, loader, "GeofencingClient");
    }

    @Override
    @SuppressWarnings("unchecked")
    Object handle(String name, Method method, Object[] args) {
      switch (name) {
        case "addGeofences":
          {
            // Coarse location is not enough for a geofence.
            Object refused = refusedWithout(FINE_LOCATION);
            if (refused != null) return refused;
            if (ee.schimke.composeai.simulator.PlayServices.onWatch()) {
              // A watch has no geofencing (Wear OS 6): without background location
              // GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION, with it GEOFENCE_NOT_AVAILABLE.
              Context context = engine.context();
              boolean background =
                  context != null
                      && context.checkSelfPermission(BACKGROUND_LOCATION)
                          == PackageManager.PERMISSION_GRANTED;
              return fail(GmsLocationTasks.apiException(loader, background ? 1000 : 1004, ""));
            }
          }
          if (args.length >= 2 && args[1] instanceof PendingIntent) {
            engine.addGeofences(args[0], (PendingIntent) args[1]);
          }
          return ok(null);
        case "removeGeofences":
          if (args.length >= 1) {
            if (args[0] instanceof PendingIntent) {
              engine.removeGeofencesByPendingIntent((PendingIntent) args[0]);
            } else if (args[0] instanceof List<?>) {
              engine.removeGeofencesByIds((List<String>) args[0]);
            }
          }
          return ok(null);
        default:
          return ok(null);
      }
    }
  }

  private static final class SettingsHandler extends LocationProxyHandler {
    SettingsHandler(GmsLocation engine, ClassLoader loader) {
      super(engine, loader, "SettingsClient");
    }

    @Override
    Object handle(String name, Method method, Object[] args) {
      if ("checkLocationSettings".equals(name)) {
        if (!engine.isSettingsEnabled()) {
          PendingIntent resolution = null;
          if (engine.context() != null) {
            resolution =
                PendingIntent.getActivity(
                    engine.context(),
                    0,
                    new Intent("android.settings.LOCATION_SOURCE_SETTINGS"),
                    PendingIntent.FLAG_IMMUTABLE);
          }
          return fail(
              GmsLocationTasks.resolvableApiException(
                  loader,
                  GmsLocationTasks.STATUS_RESOLUTION_REQUIRED,
                  "Location settings are not satisfied",
                  resolution));
        }
        return ok(GmsLocation.createLocationSettingsResponse(loader, true));
      }
      return ok(null);
    }
  }

  private static final class ActivityHandler extends LocationProxyHandler {
    ActivityHandler(GmsLocation engine, ClassLoader loader) {
      super(engine, loader, "ActivityRecognitionClient");
    }

    @Override
    Object handle(String name, Method method, Object[] args) {
      if (!mayRecognizeActivity()) {
        // Every call, removing updates too.
        return fail(
            new SecurityException(
                "Activity detection usage requires the ACTIVITY_RECOGNITION permission"));
      }
      PendingIntent pi = findPendingIntent(args);
      switch (name) {
        case "requestActivityUpdates":
          engine.registerActivityUpdates(pi);
          return ok(null);
        case "removeActivityUpdates":
          engine.unregisterActivityUpdates(pi);
          return ok(null);
        case "requestActivityTransitionUpdates":
          engine.registerActivityTransitions(args.length > 0 ? args[0] : null, pi);
          return ok(null);
        case "removeActivityTransitionUpdates":
          engine.unregisterActivityTransitions(pi);
          return ok(null);
        default:
          return ok(null);
      }
    }

    /**
     * Android 10's runtime permission, or before an app targets it, Play services' own install-time
     * one.
     */
    private boolean mayRecognizeActivity() {
      Context context = engine.context();
      if (context == null) return true;
      String permission =
          context.getApplicationInfo().targetSdkVersion >= 29
              ? "android.permission.ACTIVITY_RECOGNITION"
              : "com.google.android.gms.permission.ACTIVITY_RECOGNITION";
      return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private static PendingIntent findPendingIntent(Object[] args) {
      for (Object arg : args) {
        if (arg instanceof PendingIntent) return (PendingIntent) arg;
      }
      return null;
    }
  }
}

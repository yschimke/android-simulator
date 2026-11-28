package ee.schimke.composeai.simulator.gms.maps;

import android.content.Context;
import android.view.ViewGroup;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * Reflection & dynamic-proxy bridge between Play services' {@code GoogleMap} / {@code MapView} /
 * {@code MapsInitializer} / {@code CameraUpdateFactory} and per-view {@link GmsMaps} engines.
 */
public final class GmsMapsDelegates {

  private static final String GOOGLE_MAP = "com.google.android.gms.maps.GoogleMap";
  private static final String CAMERA_UPDATE = "com.google.android.gms.maps.CameraUpdate";
  private static final String IOBJECT_WRAPPER = "com.google.android.gms.dynamic.IObjectWrapper";
  private static final String IGOOGLE_MAP_DELEGATE =
      "com.google.android.gms.maps.internal.IGoogleMapDelegate";
  private static final String IUI_SETTINGS_DELEGATE =
      "com.google.android.gms.maps.internal.IUiSettingsDelegate";
  private static final String LAT_LNG = "com.google.android.gms.maps.model.LatLng";
  private static final String LAT_LNG_BOUNDS = "com.google.android.gms.maps.model.LatLngBounds";
  private static final String VISIBLE_REGION = "com.google.android.gms.maps.model.VisibleRegion";
  private static final String CAMERA_POSITION = "com.google.android.gms.maps.model.CameraPosition";
  private static final String BITMAP_DESCRIPTOR_FACTORY =
      "com.google.android.gms.maps.model.BitmapDescriptorFactory";
  private static final String OBJECT_WRAPPER = "com.google.android.gms.dynamic.ObjectWrapper";

  public static final class OverlayRef<T> {
    public final GmsMaps engine;
    public final T record;

    OverlayRef(GmsMaps engine, T record) {
      this.engine = engine;
      this.record = record;
    }
  }

  private static final Map<ViewGroup, GmsMaps> enginesByView =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<ViewGroup, Object> mapsByView =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Object, Consumer<GmsMaps>> cameraUpdates =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Object, OverlayRef<GmsMaps.MarkerRecord>> markerRefsByDelegate =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Object, OverlayRef<GmsMaps.PolylineRecord>> polylineRefsByDelegate =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Object, OverlayRef<GmsMaps.CircleRecord>> circleRefsByDelegate =
      Collections.synchronizedMap(new WeakHashMap<>());

  private GmsMapsDelegates() {}

  public static OverlayRef<GmsMaps.MarkerRecord> markerRefFor(Object wrapper) {
    return findOverlayRef(wrapper, markerRefsByDelegate);
  }

  public static OverlayRef<GmsMaps.PolylineRecord> polylineRefFor(Object wrapper) {
    return findOverlayRef(wrapper, polylineRefsByDelegate);
  }

  public static OverlayRef<GmsMaps.CircleRecord> circleRefFor(Object wrapper) {
    return findOverlayRef(wrapper, circleRefsByDelegate);
  }

  private static <T> OverlayRef<T> findOverlayRef(
      Object wrapper, Map<Object, OverlayRef<T>> table) {
    if (wrapper == null) return null;
    OverlayRef<T> direct = table.get(wrapper);
    if (direct != null) return direct;
    for (Class<?> c = wrapper.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
      for (Field f : c.getDeclaredFields()) {
        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
        try {
          f.setAccessible(true);
          Object val = f.get(wrapper);
          if (val != null) {
            OverlayRef<T> hit = table.get(val);
            if (hit != null) return hit;
          }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
      }
    }
    return null;
  }

  /**
   * Ensures {@code BitmapDescriptorFactory}'s internal delegate is initialized so calls like {@code
   * BitmapDescriptorFactory.defaultMarker(hue)} or {@code fromBitmap(bitmap)} succeed after {@code
   * MapsInitializer.initialize} or {@code onMapReady}.
   */
  public static void ensureBitmapDescriptorFactoryInitialized(ClassLoader loader) {
    if (loader == null) return;
    try {
      Class<?> factoryCls = Class.forName(BITMAP_DESCRIPTOR_FACTORY, false, loader);
      for (Method m : factoryCls.getDeclaredMethods()) {
        if (java.lang.reflect.Modifier.isStatic(m.getModifiers())
            && m.getParameterCount() == 1
            && m.getReturnType() == void.class
            && m.getParameterTypes()[0].isInterface()) {
          Class<?> delegateIface = m.getParameterTypes()[0];
          Object proxy =
              Proxy.newProxyInstance(
                  loader,
                  new Class<?>[] {delegateIface},
                  (p, method, args) -> {
                    if (IOBJECT_WRAPPER.equals(method.getReturnType().getName())) {
                      Object payload = (args != null && args.length > 0 && args[0] != null)
                          ? args[0]
                          : new Object();
                      return wrapObject(loader, payload);
                    }
                    return defaultReturn(method.getReturnType());
                  });
          m.setAccessible(true);
          m.invoke(null, proxy);
          return;
        }
      }
    } catch (ReflectiveOperationException | RuntimeException ignored) {
    }
  }

  private static Object wrapObject(ClassLoader loader, Object value) {
    try {
      Class<?> wrapperCls = Class.forName(OBJECT_WRAPPER, false, loader);
      Method wrap = wrapperCls.getMethod("wrap", Object.class);
      wrap.setAccessible(true);
      return wrap.invoke(null, value);
    } catch (ReflectiveOperationException ignored) {
    }
    try {
      Class<?> iface = Class.forName(IOBJECT_WRAPPER, false, loader);
      if (iface.isInterface()) {
        return Proxy.newProxyInstance(
            loader, new Class<?>[] {iface}, (p, m, a) -> defaultReturn(m.getReturnType()));
      }
    } catch (ClassNotFoundException ignored) {
    }
    return null;
  }

  private static Object unwrapObject(ClassLoader loader, Object wrapper) {
    if (wrapper == null) return null;
    try {
      Class<?> wrapperCls = Class.forName(OBJECT_WRAPPER, false, loader);
      Class<?> iface = Class.forName(IOBJECT_WRAPPER, false, loader);
      Method unwrap = wrapperCls.getMethod("unwrap", iface);
      unwrap.setAccessible(true);
      return unwrap.invoke(null, wrapper);
    } catch (ReflectiveOperationException | RuntimeException ignored) {
    }
    return null;
  }

  /** Returns the dedicated {@link GmsMaps} engine for {@code mapView}, creating one if needed. */
  static GmsMaps engineFor(ViewGroup mapView) {
    if (mapView == null) return GmsMaps.getOrCreate();
    synchronized (enginesByView) {
      GmsMaps engine = enginesByView.get(mapView);
      if (engine == null) {
        engine = GmsMaps.newInstance();
        enginesByView.put(mapView, engine);
      } else {
        GmsMaps.setCurrent(engine);
      }
      return engine;
    }
  }

  /** Answers {@code MapsInitializer.initialize} and invokes {@code callback} if provided. */
  public static int initialize(Context context, Object callback) {
    int status = PlayServices.status(0);
    GmsMaps engine = GmsMaps.getOrCreate();
    if (status == PlayServices.SUCCESS) {
      ClassLoader loader =
          callback != null
              ? callback.getClass().getClassLoader()
              : (context != null ? context.getClassLoader() : GmsMapsDelegates.class.getClassLoader());
      ensureBitmapDescriptorFactoryInitialized(loader);
    }
    if (status == PlayServices.SUCCESS && callback != null) {
      ClassLoader loader = callback.getClass().getClassLoader();
      engine
          .mainExecutor()
          .execute(
              () -> {
                try {
                  Class<?> rendererCls =
                      Class.forName(
                          "com.google.android.gms.maps.MapsInitializer$Renderer", false, loader);
                  Object latest = Enum.valueOf(rendererCls.asSubclass(Enum.class), "LATEST");
                  Method cbMethod = null;
                  try {
                    Class<?> cbIface =
                        Class.forName(
                            "com.google.android.gms.maps.OnMapsSdkInitializedCallback",
                            false,
                            loader);
                    if (cbIface.isInstance(callback)) {
                      cbMethod = cbIface.getMethod("onMapsSdkInitialized", rendererCls);
                    }
                  } catch (ClassNotFoundException ignored) {
                  }
                  if (cbMethod == null) {
                    cbMethod = callback.getClass().getMethod("onMapsSdkInitialized", rendererCls);
                  }
                  cbMethod.setAccessible(true);
                  cbMethod.invoke(callback, latest);
                } catch (ReflectiveOperationException ignored) {
                }
              });
    }
    return status;
  }

  /** Attaches a {@link SimulatedMapCanvasView} inside a shadowed {@code MapView}. */
  public static void attachCanvas(ViewGroup mapView) {
    if (mapView == null) return;
    GmsMaps engine = engineFor(mapView);
    for (int i = 0; i < mapView.getChildCount(); i++) {
      if (mapView.getChildAt(i) instanceof SimulatedMapCanvasView) return;
    }
    SimulatedMapCanvasView canvasView = new SimulatedMapCanvasView(mapView.getContext(), engine);
    canvasView.setLayoutParams(
        new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    mapView.addView(canvasView);
  }

  /** Dispatches {@code OnMapReadyCallback.onMapReady(GoogleMap)} on the main executor. */
  public static void getMapAsync(ViewGroup mapView, Object callback) {
    if (callback == null) return;
    GmsMaps engine = engineFor(mapView);
    ClassLoader loader =
        mapView != null && mapView.getContext() != null
            ? mapView.getContext().getClassLoader()
            : callback.getClass().getClassLoader();
    engine
        .mainExecutor()
        .execute(
            () -> {
              Object googleMap = getOrCreateGoogleMap(mapView, engine, loader);
              if (googleMap == null) return;
              try {
                for (Method m : callback.getClass().getMethods()) {
                  if ("onMapReady".equals(m.getName()) && m.getParameterCount() == 1) {
                    m.setAccessible(true);
                    m.invoke(callback, googleMap);
                    return;
                  }
                }
              } catch (ReflectiveOperationException ignored) {
              }
            });
  }

  private static Object getOrCreateGoogleMap(
      ViewGroup mapView, GmsMaps engine, ClassLoader loader) {
    if (mapView == null) return createGoogleMap(engine, loader);
    synchronized (mapsByView) {
      Object existing = mapsByView.get(mapView);
      if (existing != null) return existing;
      Object created = createGoogleMap(engine, loader);
      if (created != null) mapsByView.put(mapView, created);
      return created;
    }
  }

  // ---- CameraUpdateFactory helpers ----

  public static Object cameraUpdateNewLatLng(Object latLng) {
    if (latLng == null) return null;
    double[] ll = readLatLng(latLng);
    return wrapCameraUpdate(
        latLng.getClass().getClassLoader(),
        e -> e.setCamera(ll[0], ll[1], e.cameraZoom(), e.cameraTilt(), e.cameraBearing()));
  }

  public static Object cameraUpdateNewLatLngZoom(Object latLng, float zoom) {
    if (latLng == null) return null;
    double[] ll = readLatLng(latLng);
    return wrapCameraUpdate(
        latLng.getClass().getClassLoader(),
        e -> e.setCamera(ll[0], ll[1], zoom, e.cameraTilt(), e.cameraBearing()));
  }

  public static Object cameraUpdateNewCameraPosition(Object cameraPosition) {
    if (cameraPosition == null) return null;
    ClassLoader loader = cameraPosition.getClass().getClassLoader();
    double[] ll = readLatLng(readField(cameraPosition, "target"));
    float zoom = readFloat(readField(cameraPosition, "zoom"), 12f);
    float tilt = readFloat(readField(cameraPosition, "tilt"), 0f);
    float bearing = readFloat(readField(cameraPosition, "bearing"), 0f);
    return wrapCameraUpdate(loader, e -> e.setCamera(ll[0], ll[1], zoom, tilt, bearing));
  }

  public static Object cameraUpdateNewLatLngBounds(
      Object bounds, int width, int height, int padding) {
    if (bounds == null) return null;
    ClassLoader loader = bounds.getClass().getClassLoader();
    Object swObj = readField(bounds, "southwest");
    Object neObj = readField(bounds, "northeast");
    if (swObj != null && neObj != null) {
      double[] sw = readLatLng(swObj);
      double[] ne = readLatLng(neObj);
      return wrapCameraUpdate(
          loader, e -> e.fitBounds(sw[0], sw[1], ne[0], ne[1], width, height, padding));
    }
    Object center = invokeNoArg(bounds, "getCenter");
    double[] ll = readLatLng(center);
    return wrapCameraUpdate(
        loader, e -> e.setCamera(ll[0], ll[1], e.cameraZoom(), e.cameraTilt(), e.cameraBearing()));
  }

  public static Object cameraUpdateZoomTo(ClassLoader loader, float zoom) {
    return wrapCameraUpdate(
        loader,
        e -> e.setCamera(e.cameraLat(), e.cameraLng(), zoom, e.cameraTilt(), e.cameraBearing()));
  }

  public static Object cameraUpdateZoomBy(ClassLoader loader, float delta) {
    return wrapCameraUpdate(
        loader,
        e ->
            e.setCamera(
                e.cameraLat(),
                e.cameraLng(),
                e.cameraZoom() + delta,
                e.cameraTilt(),
                e.cameraBearing()));
  }

  static Object wrapCameraUpdate(ClassLoader loader, Consumer<GmsMaps> action) {
    try {
      Class<?> wrapperIface = Class.forName(IOBJECT_WRAPPER, false, loader);
      Object wrapper =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {wrapperIface},
              (p, m, a) -> {
                if ("equals".equals(m.getName()) && a != null && a.length == 1) return p == a[0];
                if ("hashCode".equals(m.getName())) return System.identityHashCode(p);
                if ("toString".equals(m.getName())) return "SimulatedCameraUpdateWrapper";
                return defaultReturn(m.getReturnType());
              });
      cameraUpdates.put(wrapper, action);
      Class<?> updateCls = Class.forName(CAMERA_UPDATE, false, loader);
      Constructor<?> ctor = updateCls.getDeclaredConstructor(wrapperIface);
      ctor.setAccessible(true);
      return ctor.newInstance(wrapper);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  /** Constructs a {@code GoogleMap} backed by a simulated {@code IGoogleMapDelegate} proxy. */
  public static Object createGoogleMap(GmsMaps engine, ClassLoader loader) {
    ensureBitmapDescriptorFactoryInitialized(loader);
    try {
      Class<?> delegateIface = Class.forName(IGOOGLE_MAP_DELEGATE, false, loader);
      Object delegate =
          Proxy.newProxyInstance(
              loader, new Class<?>[] {delegateIface}, new GoogleMapDelegateHandler(engine, loader));
      Class<?> mapCls = Class.forName(GOOGLE_MAP, false, loader);
      Constructor<?> ctor = mapCls.getDeclaredConstructor(delegateIface);
      ctor.setAccessible(true);
      return ctor.newInstance(delegate);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static final class GoogleMapDelegateHandler implements InvocationHandler {
    private final GmsMaps engine;
    private final ClassLoader loader;
    private final Object uiSettingsProxy;
    private final Map<String, Object> markerDelegates =
        Collections.synchronizedMap(new HashMap<>());
    private volatile Object pendingMapLoadedCallback;

    GoogleMapDelegateHandler(GmsMaps engine, ClassLoader loader) {
      this.engine = engine;
      this.loader = loader;
      this.uiSettingsProxy = createUiSettingsProxy(loader);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
      String name = method.getName();
      Object[] safeArgs = args == null ? new Object[0] : args;
      switch (name) {
        case "toString":
          return "SimulatedIGoogleMapDelegate";
        case "hashCode":
          return System.identityHashCode(proxy);
        case "equals":
          return safeArgs.length == 1 && proxy == safeArgs[0];
        case "getCameraPosition":
          return buildCameraPosition(loader, engine);
        case "moveCamera":
        case "animateCamera":
        case "animateCameraWithCallback":
        case "animateCameraWithDurationAndCallback":
          handleCameraUpdate(safeArgs);
          return null;
        case "getMapType":
          return engine.mapType();
        case "setMapType":
          if (safeArgs.length > 0 && safeArgs[0] instanceof Integer) {
            engine.setMapType((Integer) safeArgs[0]);
          }
          return null;
        case "setMyLocationEnabled":
          if (safeArgs.length > 0 && safeArgs[0] instanceof Boolean) {
            engine.setMyLocationEnabled((Boolean) safeArgs[0]);
          }
          return null;
        case "getUiSettings":
          return uiSettingsProxy;
        case "getProjection":
          return createProjectionProxy(method.getReturnType(), engine, loader);
        case "addMarker":
          return handleAddMarker(method.getReturnType(), safeArgs);
        case "addPolyline":
          return handleAddPolyline(method.getReturnType(), safeArgs);
        case "addCircle":
          return handleAddCircle(method.getReturnType(), safeArgs);
        case "clear":
          markerDelegates.clear();
          engine.clearOverlays();
          return null;
        case "setOnMapClickListener":
          handleSetMapClickListener(safeArgs.length > 0 ? safeArgs[0] : null);
          return null;
        case "setOnMarkerClickListener":
          handleSetMarkerClickListener(safeArgs.length > 0 ? safeArgs[0] : null);
          return null;
        case "setOnCameraIdleListener":
          handleSetCameraIdleListener(safeArgs.length > 0 ? safeArgs[0] : null);
          return null;
        case "setOnMapLoadedCallback":
          handleSetMapLoadedCallback(safeArgs.length > 0 ? safeArgs[0] : null);
          return null;
        default:
          return defaultReturn(method.getReturnType());
      }
    }

    private void handleCameraUpdate(Object[] args) {
      if (args.length == 0 || args[0] == null) return;
      Consumer<GmsMaps> action = cameraUpdates.get(args[0]);
      if (action != null) {
        action.accept(engine);
      }
      // Invoke CancelableCallback.onFinish() if supplied (last argument).
      Object last = args[args.length - 1];
      if (last != null && last != args[0]) {
        for (Method m : last.getClass().getMethods()) {
          if (("onFinish".equals(m.getName()) || "zzc".equals(m.getName()))
              && m.getParameterCount() == 0) {
            try {
              m.setAccessible(true);
              m.invoke(last);
              return;
            } catch (ReflectiveOperationException ignored) {
            }
          }
        }
      }
    }

    private Object handleAddMarker(Class<?> returnType, Object[] args) {
      if (args.length == 0 || args[0] == null) return null;
      Object opts = args[0];
      double[] ll = readLatLng(invokeNoArg(opts, "getPosition"));
      String title = (String) invokeNoArg(opts, "getTitle");
      String snippet = (String) invokeNoArg(opts, "getSnippet");
      Object visObj = invokeNoArg(opts, "isVisible");
      boolean visible = !(visObj instanceof Boolean) || (Boolean) visObj;
      GmsMaps.MarkerRecord rec = engine.addMarker(ll[0], ll[1], title, snippet, visible);
      if (!returnType.isInterface()) return null;
      Object markerProxy =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {returnType},
              (p, m, a) -> {
                switch (m.getName()) {
                  case "getId":
                    return rec.id;
                  case "getTitle":
                    return rec.title;
                  case "setTitle":
                    if (a != null && a.length > 0) rec.title = (String) a[0];
                    engine.notifyChanged();
                    return null;
                  case "getSnippet":
                    return rec.snippet;
                  case "getPosition":
                    return buildLatLng(loader, rec.lat, rec.lng);
                  case "setPosition":
                    if (a != null && a.length > 0) {
                      double[] pos = readLatLng(a[0]);
                      rec.lat = pos[0];
                      rec.lng = pos[1];
                      engine.notifyChanged();
                    }
                    return null;
                  case "isVisible":
                    return rec.visible;
                  case "setVisible":
                    if (a != null && a.length > 0 && a[0] instanceof Boolean) {
                      rec.visible = (Boolean) a[0];
                      engine.notifyChanged();
                    }
                    return null;
                  case "remove":
                    markerDelegates.remove(rec.id);
                    engine.removeMarker(rec.id);
                    return null;
                  case "hashCode":
                    return rec.id.hashCode();
                  case "equals":
                    return a != null && a.length == 1 && p == a[0];
                  case "toString":
                    return "SimulatedMarker(" + rec.id + ")";
                  default:
                    return defaultReturn(m.getReturnType());
                }
              });
      markerDelegates.put(rec.id, markerProxy);
      markerRefsByDelegate.put(markerProxy, new OverlayRef<>(engine, rec));
      return markerProxy;
    }

    private Object handleAddPolyline(Class<?> returnType, Object[] args) {
      if (args.length == 0 || args[0] == null) return null;
      Object opts = args[0];
      List<double[]> pts = new ArrayList<>();
      Object rawPts = invokeNoArg(opts, "getPoints");
      if (rawPts instanceof List<?>) {
        for (Object item : (List<?>) rawPts) pts.add(readLatLng(item));
      }
      int color = readInt(invokeNoArg(opts, "getColor"), 0xFF1A73E8);
      float width = readFloat(invokeNoArg(opts, "getWidth"), 6f);
      Object visObj = invokeNoArg(opts, "isVisible");
      GmsMaps.PolylineRecord rec = engine.addPolyline(pts, color, width);
      if (visObj instanceof Boolean && !(Boolean) visObj) {
        rec.visible = false;
        engine.notifyChanged();
      }
      if (!returnType.isInterface()) return null;
      Object polylineProxy =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {returnType},
              (p, m, a) -> {
                switch (m.getName()) {
                  case "getId":
                    return rec.id;
                  case "getPoints":
                    {
                      List<Object> out = new ArrayList<>();
                      synchronized (rec.points) {
                        for (double[] ll : rec.points) {
                          out.add(buildLatLng(loader, ll[0], ll[1]));
                        }
                      }
                      return out;
                    }
                  case "setPoints":
                    if (a != null && a.length > 0 && a[0] instanceof List<?>) {
                      synchronized (rec.points) {
                        rec.points.clear();
                        for (Object item : (List<?>) a[0]) rec.points.add(readLatLng(item));
                      }
                      engine.notifyChanged();
                    }
                    return null;
                  case "getColor":
                    return rec.color;
                  case "setColor":
                    if (a != null && a.length > 0 && a[0] instanceof Integer) {
                      rec.color = (Integer) a[0];
                      engine.notifyChanged();
                    }
                    return null;
                  case "getWidth":
                    return rec.width;
                  case "setWidth":
                    if (a != null && a.length > 0 && a[0] instanceof Number) {
                      rec.width = ((Number) a[0]).floatValue();
                      engine.notifyChanged();
                    }
                    return null;
                  case "remove":
                    engine.removePolyline(rec.id);
                    return null;
                  case "isVisible":
                    return rec.visible;
                  case "setVisible":
                    if (a != null && a.length > 0 && a[0] instanceof Boolean) {
                      rec.visible = (Boolean) a[0];
                      engine.notifyChanged();
                    }
                    return null;
                  default:
                    return defaultReturn(m.getReturnType());
                }
              });
      polylineRefsByDelegate.put(polylineProxy, new OverlayRef<>(engine, rec));
      return polylineProxy;
    }

    private Object handleAddCircle(Class<?> returnType, Object[] args) {
      if (args.length == 0 || args[0] == null) return null;
      Object opts = args[0];
      double[] ll = readLatLng(invokeNoArg(opts, "getCenter"));
      double radius = readDouble(invokeNoArg(opts, "getRadius"), 100.0);
      int stroke = readInt(invokeNoArg(opts, "getStrokeColor"), 0xFF1A73E8);
      int fill = readInt(invokeNoArg(opts, "getFillColor"), 0x331A73E8);
      Object visObj = invokeNoArg(opts, "isVisible");
      GmsMaps.CircleRecord rec = engine.addCircle(ll[0], ll[1], radius, stroke, fill);
      if (visObj instanceof Boolean && !(Boolean) visObj) {
        rec.visible = false;
        engine.notifyChanged();
      }
      if (!returnType.isInterface()) return null;
      Object circleProxy =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {returnType},
              (p, m, a) -> {
                switch (m.getName()) {
                  case "getId":
                    return rec.id;
                  case "getCenter":
                    return buildLatLng(loader, rec.lat, rec.lng);
                  case "setCenter":
                    if (a != null && a.length > 0) {
                      double[] pos = readLatLng(a[0]);
                      rec.lat = pos[0];
                      rec.lng = pos[1];
                      engine.notifyChanged();
                    }
                    return null;
                  case "getRadius":
                    return rec.radiusMeters;
                  case "setRadius":
                    if (a != null && a.length > 0 && a[0] instanceof Number) {
                      rec.radiusMeters = ((Number) a[0]).doubleValue();
                      engine.notifyChanged();
                    }
                    return null;
                  case "getStrokeColor":
                    return rec.strokeColor;
                  case "setStrokeColor":
                    if (a != null && a.length > 0 && a[0] instanceof Integer) {
                      rec.strokeColor = (Integer) a[0];
                      engine.notifyChanged();
                    }
                    return null;
                  case "getFillColor":
                    return rec.fillColor;
                  case "setFillColor":
                    if (a != null && a.length > 0 && a[0] instanceof Integer) {
                      rec.fillColor = (Integer) a[0];
                      engine.notifyChanged();
                    }
                    return null;
                  case "remove":
                    engine.removeCircle(rec.id);
                    return null;
                  case "isVisible":
                    return rec.visible;
                  case "setVisible":
                    if (a != null && a.length > 0 && a[0] instanceof Boolean) {
                      rec.visible = (Boolean) a[0];
                      engine.notifyChanged();
                    }
                    return null;
                  default:
                    return defaultReturn(m.getReturnType());
                }
              });
      circleRefsByDelegate.put(circleProxy, new OverlayRef<>(engine, rec));
      return circleProxy;
    }

    private void handleSetMapClickListener(Object listener) {
      if (listener == null) {
        engine.setMapClickBridge(null);
        return;
      }
      engine.setMapClickBridge(
          (lat, lng) -> {
            Object ll = buildLatLng(loader, lat, lng);
            if (ll == null) return;
            for (Method m : listener.getClass().getMethods()) {
              if (m.getParameterCount() == 1
                  && LAT_LNG.equals(m.getParameterTypes()[0].getName())) {
                try {
                  m.setAccessible(true);
                  m.invoke(listener, ll);
                  return;
                } catch (ReflectiveOperationException ignored) {
                }
              }
            }
          });
    }

    private void handleSetMarkerClickListener(Object listener) {
      if (listener == null) {
        engine.setMarkerClickBridge(null);
        return;
      }
      engine.setMarkerClickBridge(
          marker -> {
            Object markerDelegate = markerDelegates.get(marker.id);
            if (markerDelegate == null) return false;
            for (Method m : listener.getClass().getMethods()) {
              if (m.getParameterCount() == 1
                  && m.getParameterTypes()[0].isInstance(markerDelegate)
                  && (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class)) {
                try {
                  m.setAccessible(true);
                  Object result = m.invoke(listener, markerDelegate);
                  return Boolean.TRUE.equals(result);
                } catch (ReflectiveOperationException ignored) {
                }
              }
            }
            return false;
          });
    }

    private void handleSetCameraIdleListener(Object listener) {
      if (listener == null) {
        engine.setCameraIdleBridge(null);
        return;
      }
      engine.setCameraIdleBridge(
          () -> {
            for (Method m : listener.getClass().getMethods()) {
              if (m.getParameterCount() == 0
                  && ("onCameraIdle".equals(m.getName()) || "zzb".equals(m.getName()))) {
                try {
                  m.setAccessible(true);
                  m.invoke(listener);
                  return;
                } catch (ReflectiveOperationException ignored) {
                }
              }
            }
          });
    }

    private void handleSetMapLoadedCallback(Object callback) {
      pendingMapLoadedCallback = callback;
      if (callback == null) return;
      engine
          .mainExecutor()
          .execute(
              () -> {
                if (pendingMapLoadedCallback != callback) return;
                pendingMapLoadedCallback = null;
                for (Method m : callback.getClass().getMethods()) {
                  if (m.getParameterCount() == 0
                      && ("onMapLoaded".equals(m.getName()) || "zzb".equals(m.getName()))) {
                    try {
                      m.setAccessible(true);
                      m.invoke(callback);
                      return;
                    } catch (ReflectiveOperationException ignored) {
                    }
                  }
                }
              });
    }
  }

  private static Object createUiSettingsProxy(ClassLoader loader) {
    try {
      Class<?> iface = Class.forName(IUI_SETTINGS_DELEGATE, false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader, new Class<?>[] {iface}, (p, m, a) -> defaultReturn(m.getReturnType()));
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private static Object createProjectionProxy(
      Class<?> returnType, GmsMaps engine, ClassLoader loader) {
    if (returnType == null || !returnType.isInterface()) return null;
    return Proxy.newProxyInstance(
        loader,
        new Class<?>[] {returnType},
        (p, m, a) -> {
          String name = m.getName();
          Object[] safeArgs = a == null ? new Object[0] : a;
          int w = engine.viewportWidth();
          int h = engine.viewportHeight();
          if ("fromScreenLocation".equals(name)
              || (safeArgs.length == 1 && LAT_LNG.equals(m.getReturnType().getName()))) {
            Object unwrapped =
                safeArgs.length > 0
                    ? (safeArgs[0] instanceof android.graphics.Point
                        ? safeArgs[0]
                        : unwrapObject(loader, safeArgs[0]))
                    : null;
            float x = unwrapped instanceof android.graphics.Point ? ((android.graphics.Point) unwrapped).x : w / 2f;
            float y = unwrapped instanceof android.graphics.Point ? ((android.graphics.Point) unwrapped).y : h / 2f;
            double[] ll = engine.screenToLatLng(x, y, w, h);
            return buildLatLng(loader, ll[0], ll[1]);
          }
          if ("toScreenLocation".equals(name)
              || (safeArgs.length == 1 && IOBJECT_WRAPPER.equals(m.getReturnType().getName()))) {
            double[] ll = safeArgs.length > 0 ? readLatLng(safeArgs[0]) : new double[] {0.0, 0.0};
            float[] px = engine.latLngToScreen(ll[0], ll[1], w, h);
            android.graphics.Point pt = new android.graphics.Point(Math.round(px[0]), Math.round(px[1]));
            return IOBJECT_WRAPPER.equals(m.getReturnType().getName()) ? wrapObject(loader, pt) : pt;
          }
          if ("getVisibleRegion".equals(name)
              || (safeArgs.length == 0 && VISIBLE_REGION.equals(m.getReturnType().getName()))) {
            return buildVisibleRegion(loader, engine, w, h);
          }
          return defaultReturn(m.getReturnType());
        });
  }

  private static Object buildVisibleRegion(ClassLoader loader, GmsMaps engine, int w, int h) {
    try {
      double[] nl = engine.screenToLatLng(0f, h, w, h);
      double[] nr = engine.screenToLatLng(w, h, w, h);
      double[] fl = engine.screenToLatLng(0f, 0f, w, h);
      double[] fr = engine.screenToLatLng(w, 0f, w, h);
      Object nearLeft = buildLatLng(loader, nl[0], nl[1]);
      Object nearRight = buildLatLng(loader, nr[0], nr[1]);
      Object farLeft = buildLatLng(loader, fl[0], fl[1]);
      Object farRight = buildLatLng(loader, fr[0], fr[1]);
      if (nearLeft == null || nearRight == null || farLeft == null || farRight == null) return null;
      double minLat = Math.min(Math.min(nl[0], nr[0]), Math.min(fl[0], fr[0]));
      double maxLat = Math.max(Math.max(nl[0], nr[0]), Math.max(fl[0], fr[0]));
      double minLng = Math.min(Math.min(nl[1], nr[1]), Math.min(fl[1], fr[1]));
      double maxLng = Math.max(Math.max(nl[1], nr[1]), Math.max(fl[1], fr[1]));
      Object sw = buildLatLng(loader, minLat, minLng);
      Object ne = buildLatLng(loader, maxLat, maxLng);
      Class<?> latLngCls = Class.forName(LAT_LNG, false, loader);
      Class<?> boundsCls = Class.forName(LAT_LNG_BOUNDS, false, loader);
      Constructor<?> boundsCtor = boundsCls.getDeclaredConstructor(latLngCls, latLngCls);
      boundsCtor.setAccessible(true);
      Object bounds = boundsCtor.newInstance(sw, ne);
      Class<?> vrCls = Class.forName(VISIBLE_REGION, false, loader);
      Constructor<?> vrCtor =
          vrCls.getDeclaredConstructor(latLngCls, latLngCls, latLngCls, latLngCls, boundsCls);
      vrCtor.setAccessible(true);
      return vrCtor.newInstance(nearLeft, nearRight, farLeft, farRight, bounds);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  public static Object buildLatLng(ClassLoader loader, double lat, double lng) {
    try {
      Class<?> cls = Class.forName(LAT_LNG, false, loader);
      Constructor<?> ctor = cls.getDeclaredConstructor(double.class, double.class);
      ctor.setAccessible(true);
      return ctor.newInstance(lat, lng);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object buildCameraPosition(ClassLoader loader, GmsMaps engine) {
    try {
      Object target = buildLatLng(loader, engine.cameraLat(), engine.cameraLng());
      if (target == null) return null;
      Class<?> cls = Class.forName(CAMERA_POSITION, false, loader);
      Constructor<?> ctor =
          cls.getDeclaredConstructor(target.getClass(), float.class, float.class, float.class);
      ctor.setAccessible(true);
      return ctor.newInstance(
          target, engine.cameraZoom(), engine.cameraTilt(), engine.cameraBearing());
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  public static double[] readLatLng(Object latLng) {
    if (latLng == null) return new double[] {0.0, 0.0};
    try {
      Field latF = latLng.getClass().getField("latitude");
      Field lngF = latLng.getClass().getField("longitude");
      return new double[] {latF.getDouble(latLng), lngF.getDouble(latLng)};
    } catch (ReflectiveOperationException e) {
      return new double[] {0.0, 0.0};
    }
  }

  private static Object readField(Object target, String fieldName) {
    if (target == null) return null;
    try {
      Field f = target.getClass().getField(fieldName);
      f.setAccessible(true);
      return f.get(target);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object invokeNoArg(Object target, String method) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(method);
      m.setAccessible(true);
      return m.invoke(target);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static int readInt(Object v, int fallback) {
    return v instanceof Number ? ((Number) v).intValue() : fallback;
  }

  private static float readFloat(Object v, float fallback) {
    return v instanceof Number ? ((Number) v).floatValue() : fallback;
  }

  private static double readDouble(Object v, double fallback) {
    return v instanceof Number ? ((Number) v).doubleValue() : fallback;
  }

  private static Object defaultReturn(Class<?> type) {
    if (type == boolean.class) return false;
    if (type == int.class) return 0;
    if (type == long.class) return 0L;
    if (type == float.class) return 0f;
    if (type == double.class) return 0.0;
    return null;
  }
}

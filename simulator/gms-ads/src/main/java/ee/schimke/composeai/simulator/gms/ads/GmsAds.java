package ee.schimke.composeai.simulator.gms.ads;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import ee.schimke.composeai.simulator.PlayServices;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Stateful simulation engine for Google Play services Ads &amp; Ad ID ({@code
 * com.google.android.gms.ads.identifier.AdvertisingIdClient}, {@code
 * com.google.android.gms.ads.MobileAds}, and {@code com.google.android.gms.ads.BaseAdView}).
 *
 * <p>Controlled via the simulator {@code ads} command to configure the deterministic Advertising ID,
 * limit-ad-tracking opt-out (Android 12+ all-zeros contract), banner load outcome/error code, and
 * placeholder rendering.
 */
public final class GmsAds {

  public static final String DEFAULT_AD_ID = "00000000-0000-4000-8000-000000000001";
  public static final String OPT_OUT_AD_ID = "00000000-0000-0000-0000-000000000000";

  public static final int ERROR_CODE_INTERNAL_ERROR = 0;
  public static final int ERROR_CODE_INVALID_REQUEST = 1;
  public static final int ERROR_CODE_NETWORK_ERROR = 2;
  public static final int ERROR_CODE_NO_FILL = 3;
  public static final int DEFAULT_ERROR_CODE = ERROR_CODE_NO_FILL;

  private static final String AD_ERROR_DOMAIN = "com.google.android.gms.ads";

  private static volatile GmsAds active;

  private volatile Application app;
  private final Executor main;

  private volatile String adId = DEFAULT_AD_ID;
  private volatile boolean limitAdTrackingEnabled = false;
  private volatile String adOutcome = "ok"; // ok, error
  private volatile int errorCode = DEFAULT_ERROR_CODE;
  private volatile boolean placeholderEnabled = true;

  private volatile boolean initialized = false;
  private volatile ClassLoader lastLoader;
  private final AtomicInteger loadedBannerCount = new AtomicInteger(0);
  private final AtomicInteger failedBannerCount = new AtomicInteger(0);
  private volatile String lastAdSize;
  private volatile String lastAdUnitId;

  private GmsAds(Application app, Executor main) {
    this.app = app;
    this.main = main;
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
    ee.schimke.composeai.simulator.SimulatorHooks.addPrivacyCanaryListener(
        (email, displayName, advertisingId) -> {
          if (advertisingId != null && !advertisingId.isEmpty()) {
            this.adId = advertisingId;
            this.limitAdTrackingEnabled = false;
          }
        });
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("ads");

  public static GmsAds install(Application app) {
    GmsAds existing = active;
    if (existing != null && (existing.app == app || existing.app == null)) {
      existing.app = app;
      return existing;
    }
    Handler handler = new Handler(Looper.getMainLooper());
    GmsAds engine = new GmsAds(app, handler::post);
    active = engine;
    return engine;
  }

  static GmsAds installForTest(Executor main) {
    GmsAds engine = new GmsAds(null, main);
    active = engine;
    return engine;
  }

  public static GmsAds current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static GmsAds getOrCreate() {
    GmsAds cur = active;
    if (cur != null) return cur;
    GmsAds created = new GmsAds(null, defaultMainExecutor());
    active = created;
    return created;
  }

  private static Executor defaultMainExecutor() {
    try {
      Looper mainLooper = Looper.getMainLooper();
      if (mainLooper != null) {
        Handler h = new Handler(mainLooper);
        return h::post;
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    return Runnable::run;
  }

  Executor mainExecutor() {
    return main;
  }

  /**
   * Returns the effective Advertising ID, honoring Android 12+'s all-zeros opt-out contract when
   * {@link #isLimitAdTrackingEnabled()} is {@code true}.
   */
  public String effectiveAdId() {
    return limitAdTrackingEnabled ? OPT_OUT_AD_ID : adId;
  }

  public String configuredAdId() {
    return adId;
  }

  public boolean isLimitAdTrackingEnabled() {
    return limitAdTrackingEnabled;
  }

  public String adOutcome() {
    return adOutcome;
  }

  public int errorCode() {
    return errorCode;
  }

  public boolean isPlaceholderEnabled() {
    return placeholderEnabled;
  }

  public boolean isInitialized() {
    return initialized;
  }

  public int loadedBannerCount() {
    return loadedBannerCount.get();
  }

  public int failedBannerCount() {
    return failedBannerCount.get();
  }

  // ---- AdvertisingIdClient ----

  /**
   * Answers {@code AdvertisingIdClient.getAdvertisingIdInfo(Context)}.
   *
   * <p>Respects {@link PlayServices#status(int)}: throws {@code
   * GooglePlayServicesNotAvailableException} (or {@link IOException} if that class is absent) when
   * Play services are unavailable.
   */
  public Object getAdvertisingIdInfo(Context context) throws Exception {
    ClassLoader loader = resolveClassLoader(context, null);
    return getAdvertisingIdInfo(loader);
  }

  public Object getAdvertisingIdInfo(ClassLoader loader) throws Exception {
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "AdvertisingIdClient.getAdvertisingIdInfo",
        "advertising_id",
        "Device or other IDs",
        null);
    int status = PlayServices.status(0);
    if (status != PlayServices.SUCCESS) {
      throw playServicesUnavailableException(loader, status);
    }
    if (PlayServices.onWatch()) {
      // A watch's Play services has no advertising ID service: the client's bind fails.
      throw new IOException(
          "AdvertisingIdClient cannot reconnect.", new IOException("Connection failure"));
    }
    String id = effectiveAdId();
    boolean lat = limitAdTrackingEnabled;
    Class<?> infoCls =
        Class.forName("com.google.android.gms.ads.identifier.AdvertisingIdClient$Info", false, loader);
    Constructor<?> ctor = infoCls.getConstructor(String.class, boolean.class);
    ctor.setAccessible(true);
    return ctor.newInstance(id, lat);
  }

  private static Exception playServicesUnavailableException(ClassLoader loader, int status) {
    try {
      Class<?> exCls =
          Class.forName(
              "com.google.android.gms.common.GooglePlayServicesNotAvailableException", false, loader);
      Constructor<?> ctor = exCls.getConstructor(int.class);
      ctor.setAccessible(true);
      Object ex = ctor.newInstance(status);
      if (ex instanceof Exception) {
        return (Exception) ex;
      }
    } catch (ReflectiveOperationException ignored) {
    }
    return new IOException("Google Play services not available: status=" + status);
  }

  // ---- MobileAds ----

  /**
   * Answers {@code MobileAds.initialize(Context)} and {@code MobileAds.initialize(Context,
   * OnInitializationCompleteListener)} without making network calls.
   */
  public void initialize(Context context, Object listener) {
    initialized = true;
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordSdkTelemetry(
        "com.google.android.gms.ads",
        "googleads.g.doubleclick.net",
        "ads",
        "MobileAds.initialize",
        effectiveAdId());
    ClassLoader loader = resolveClassLoader(context, listener);
    lastLoader = loader;
    if (listener == null) return;
    main.execute(() -> invokeInitializationListener(loader, listener));
  }

  /** Returns a simulated {@code InitializationStatus} if {@link #initialize} has been called. */
  public Object getInitializationStatus() {
    if (!initialized) return null;
    ClassLoader loader = lastLoader;
    if (loader == null) {
      loader = Thread.currentThread().getContextClassLoader();
    }
    if (loader == null) {
      loader = GmsAds.class.getClassLoader();
    }
    return buildInitializationStatus(loader);
  }

  /** Returns a simulated {@code InitializationStatus} if {@link #initialize} has been called. */
  public Object getInitializationStatus(ClassLoader loader) {
    if (!initialized) return null;
    return buildInitializationStatus(loader);
  }

  private static void invokeInitializationListener(ClassLoader loader, Object listener) {
    Object status = buildInitializationStatus(loader);
    try {
      for (Method m : listener.getClass().getMethods()) {
        if ("onInitializationComplete".equals(m.getName()) && m.getParameterCount() == 1) {
          m.setAccessible(true);
          Class<?> paramType = m.getParameterTypes()[0];
          Object arg = (status != null && paramType.isInstance(status)) ? status : null;
          m.invoke(listener, arg);
          return;
        }
      }
    } catch (ReflectiveOperationException ignored) {
    }
  }

  static Object buildInitializationStatus(ClassLoader loader) {
    try {
      Class<?> initStatusIface =
          Class.forName(
              "com.google.android.gms.ads.initialization.InitializationStatus", false, loader);
      if (!initStatusIface.isInterface()) return null;
      Object adapterStatus = buildAdapterStatus(loader);
      Map<String, Object> adapterMap = new LinkedHashMap<>();
      if (adapterStatus != null) {
        adapterMap.put("com.google.android.gms.ads.MobileAds", adapterStatus);
      }
      Map<String, Object> unmodifiable = Collections.unmodifiableMap(adapterMap);
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {initStatusIface},
          (proxy, method, args) -> {
            switch (method.getName()) {
              case "getAdapterStatusMap":
                return unmodifiable;
              case "toString":
                return "SimulatedInitializationStatus";
              case "hashCode":
                return System.identityHashCode(proxy);
              case "equals":
                return args != null && args.length == 1 && proxy == args[0];
              default:
                return null;
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private static Object buildAdapterStatus(ClassLoader loader) {
    try {
      Class<?> adapterIface =
          Class.forName("com.google.android.gms.ads.initialization.AdapterStatus", false, loader);
      if (!adapterIface.isInterface()) return null;
      Object readyState = null;
      try {
        Class<?> stateCls =
            Class.forName(
                "com.google.android.gms.ads.initialization.AdapterStatus$State", false, loader);
        if (stateCls.isEnum()) {
          readyState = Enum.valueOf(stateCls.asSubclass(Enum.class), "READY");
        }
      } catch (ReflectiveOperationException ignored) {
      }
      Object finalReadyState = readyState;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {adapterIface},
          (proxy, method, args) -> {
            switch (method.getName()) {
              case "getInitializationState":
                return finalReadyState;
              case "getDescription":
                return "Simulated Mobile Ads SDK";
              case "getLatency":
                return 0;
              case "toString":
                return "SimulatedAdapterStatus(READY)";
              case "hashCode":
                return System.identityHashCode(proxy);
              case "equals":
                return args != null && args.length == 1 && proxy == args[0];
              default:
                return null;
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  // ---- BaseAdView / AdView ----

  /**
   * Handles {@code BaseAdView.loadAd(AdRequest)}: renders/updates a labeled placeholder view
   * matching {@code adSize} when {@link #isPlaceholderEnabled()} is {@code true} and invokes {@code
   * AdListener.onAdLoaded()} or {@code AdListener.onAdFailedToLoad(...)}.
   */
  public void handleLoadAd(
      ViewGroup adView, Object adSize, String adUnitId, Object adListener, Object adRequest) {
    AdSizeSpec spec = resolveAdSize(adView != null ? adView.getContext() : null, adSize);
    this.lastAdSize = spec.label();
    this.lastAdUnitId = adUnitId;

    boolean fail = "error".equals(adOutcome);
    int code = this.errorCode;

    if (adView != null) {
      if (!fail && placeholderEnabled) {
        attachOrUpdatePlaceholder(adView, spec, adUnitId);
      } else {
        detachPlaceholder(adView);
      }
    }

    if (fail) {
      failedBannerCount.incrementAndGet();
      if (adListener != null) {
        ClassLoader loader = resolveClassLoader(adView != null ? adView.getContext() : null, adListener);
        main.execute(() -> invokeOnAdFailedToLoad(loader, adListener, code));
      }
    } else {
      loadedBannerCount.incrementAndGet();
      if (adListener != null) {
        main.execute(() -> invokeOnAdLoaded(adListener));
      }
    }
  }

  /** Attaches or updates a {@link SimulatedAdPlaceholderView} inside {@code adView}. */
  public static void attachOrUpdatePlaceholder(
      ViewGroup adView, Object adSize, String adUnitId) {
    if (adView == null) return;
    AdSizeSpec spec = resolveAdSize(adView.getContext(), adSize);
    attachOrUpdatePlaceholder(adView, spec, adUnitId);
  }

  private static void attachOrUpdatePlaceholder(
      ViewGroup adView, AdSizeSpec spec, String adUnitId) {
    SimulatedAdPlaceholderView placeholder = findPlaceholder(adView);
    if (placeholder == null) {
      placeholder = new SimulatedAdPlaceholderView(adView.getContext());
      placeholder.setLayoutParams(
          new ViewGroup.LayoutParams(
              spec.widthPx > 0 ? spec.widthPx : ViewGroup.LayoutParams.MATCH_PARENT,
              spec.heightPx > 0 ? spec.heightPx : ViewGroup.LayoutParams.WRAP_CONTENT));
      adView.addView(placeholder);
    } else {
      ViewGroup.LayoutParams lp = placeholder.getLayoutParams();
      if (lp != null) {
        lp.width = spec.widthPx > 0 ? spec.widthPx : ViewGroup.LayoutParams.MATCH_PARENT;
        lp.height = spec.heightPx > 0 ? spec.heightPx : ViewGroup.LayoutParams.WRAP_CONTENT;
        placeholder.setLayoutParams(lp);
      }
    }
    placeholder.configure(spec.widthDp, spec.heightDp, spec.widthPx, spec.heightPx, adUnitId);
    adView.requestLayout();
  }

  /** Removes any {@link SimulatedAdPlaceholderView} attached inside {@code adView}. */
  public static void detachPlaceholder(ViewGroup adView) {
    if (adView == null) return;
    SimulatedAdPlaceholderView existing = findPlaceholder(adView);
    if (existing != null) {
      adView.removeView(existing);
    }
  }

  private static SimulatedAdPlaceholderView findPlaceholder(ViewGroup adView) {
    for (int i = 0; i < adView.getChildCount(); i++) {
      View child = adView.getChildAt(i);
      if (child instanceof SimulatedAdPlaceholderView) {
        return (SimulatedAdPlaceholderView) child;
      }
    }
    return null;
  }

  /**
   * Measures a shadowed {@code BaseAdView} using its child placeholder (if attached) or the
   * requested {@code AdSize} dimensions.
   */
  public static void measureAdView(
      ViewGroup adView, Object adSize, int widthMeasureSpec, int heightMeasureSpec) {
    if (adView == null) return;
    AdSizeSpec spec = resolveAdSize(adView.getContext(), adSize);
    int desiredW = spec.widthPx > 0 ? spec.widthPx : View.MeasureSpec.getSize(widthMeasureSpec);
    int desiredH = spec.heightPx > 0 ? spec.heightPx : 0;

    if (adView.getChildCount() > 0) {
      View child = adView.getChildAt(0);
      if (child != null && child.getVisibility() != View.GONE) {
        int childWSpec =
            spec.widthPx > 0
                ? View.MeasureSpec.makeMeasureSpec(spec.widthPx, View.MeasureSpec.EXACTLY)
                : widthMeasureSpec;
        int childHSpec =
            spec.heightPx > 0
                ? View.MeasureSpec.makeMeasureSpec(spec.heightPx, View.MeasureSpec.EXACTLY)
                : heightMeasureSpec;
        child.measure(childWSpec, childHSpec);
        desiredW = child.getMeasuredWidth();
        desiredH = child.getMeasuredHeight();
      }
    }

    int measuredW = View.resolveSize(Math.max(desiredW, adView.getMinimumWidth()), widthMeasureSpec);
    int measuredH =
        View.resolveSize(Math.max(desiredH, adView.getMinimumHeight()), heightMeasureSpec);
    invokeSetMeasuredDimension(adView, measuredW, measuredH);
  }

  /** Lays out children of a shadowed {@code BaseAdView} within its bounds. */
  public static void layoutAdView(ViewGroup adView, int left, int top, int right, int bottom) {
    if (adView == null) return;
    int w = right - left;
    int h = bottom - top;
    for (int i = 0; i < adView.getChildCount(); i++) {
      View child = adView.getChildAt(i);
      if (child != null && child.getVisibility() != View.GONE) {
        int cw = child.getMeasuredWidth() > 0 ? Math.min(child.getMeasuredWidth(), w) : w;
        int ch = child.getMeasuredHeight() > 0 ? Math.min(child.getMeasuredHeight(), h) : h;
        int cl = Math.max(0, (w - cw) / 2);
        int ct = Math.max(0, (h - ch) / 2);
        child.layout(cl, ct, cl + cw, ct + ch);
      }
    }
  }

  private static void invokeSetMeasuredDimension(View view, int width, int height) {
    try {
      Method m = View.class.getDeclaredMethod("setMeasuredDimension", int.class, int.class);
      m.setAccessible(true);
      m.invoke(view, width, height);
    } catch (ReflectiveOperationException ignored) {
    }
  }

  private static void invokeOnAdLoaded(Object adListener) {
    try {
      Method m = adListener.getClass().getMethod("onAdLoaded");
      m.setAccessible(true);
      m.invoke(adListener);
    } catch (ReflectiveOperationException ignored) {
    }
  }

  private static void invokeOnAdFailedToLoad(ClassLoader loader, Object adListener, int code) {
    try {
      for (Method m : adListener.getClass().getMethods()) {
        if ("onAdFailedToLoad".equals(m.getName()) && m.getParameterCount() == 1) {
          m.setAccessible(true);
          Class<?> paramType = m.getParameterTypes()[0];
          if (paramType == int.class || paramType == Integer.class) {
            m.invoke(adListener, code);
          } else {
            Object err = buildLoadAdError(loader, paramType, code);
            m.invoke(adListener, err);
          }
          return;
        }
      }
    } catch (ReflectiveOperationException ignored) {
    }
  }

  static Object buildLoadAdError(ClassLoader loader, Class<?> expectedType, int code) {
    String message = "Simulated ad load failure (code=" + code + ")";
    Class<?> targetCls = expectedType;
    if (targetCls == null || targetCls == Object.class) {
      try {
        targetCls = Class.forName("com.google.android.gms.ads.LoadAdError", false, loader);
      } catch (ClassNotFoundException e) {
        return null;
      }
    }
    // 1. Standard play-services-ads LoadAdError(int, String, String, AdError, ResponseInfo)
    for (Constructor<?> ctor : targetCls.getConstructors()) {
      Class<?>[] p = ctor.getParameterTypes();
      if (p.length == 5 && p[0] == int.class && p[1] == String.class && p[2] == String.class) {
        try {
          ctor.setAccessible(true);
          return ctor.newInstance(code, message, AD_ERROR_DOMAIN, null, null);
        } catch (ReflectiveOperationException ignored) {
        }
      }
    }
    // 2. Simpler 3-arg (int, String, String)
    for (Constructor<?> ctor : targetCls.getConstructors()) {
      Class<?>[] p = ctor.getParameterTypes();
      if (p.length == 3 && p[0] == int.class && p[1] == String.class && p[2] == String.class) {
        try {
          ctor.setAccessible(true);
          return ctor.newInstance(code, message, AD_ERROR_DOMAIN);
        } catch (ReflectiveOperationException ignored) {
        }
      }
    }
    // 3. 2-arg (int, String)
    for (Constructor<?> ctor : targetCls.getConstructors()) {
      Class<?>[] p = ctor.getParameterTypes();
      if (p.length == 2 && p[0] == int.class && p[1] == String.class) {
        try {
          ctor.setAccessible(true);
          return ctor.newInstance(code, message);
        } catch (ReflectiveOperationException ignored) {
        }
      }
    }
    // 4. 1-arg (int)
    for (Constructor<?> ctor : targetCls.getConstructors()) {
      Class<?>[] p = ctor.getParameterTypes();
      if (p.length == 1 && p[0] == int.class) {
        try {
          ctor.setAccessible(true);
          return ctor.newInstance(code);
        } catch (ReflectiveOperationException ignored) {
        }
      }
    }
    return null;
  }

  static AdSizeSpec resolveAdSize(Context context, Object adSize) {
    int widthDp = 320;
    int heightDp = 50;
    int widthPx = -1;
    int heightPx = -1;
    if (adSize != null) {
      Integer w = invokeIntMethod(adSize, "getWidth");
      Integer h = invokeIntMethod(adSize, "getHeight");
      if (w != null && w > 0) widthDp = w;
      if (h != null && h > 0) heightDp = h;
      if (context != null) {
        Integer wpx = invokeIntMethod(adSize, "getWidthInPixels", Context.class, context);
        Integer hpx = invokeIntMethod(adSize, "getHeightInPixels", Context.class, context);
        if (wpx != null && wpx > 0) widthPx = wpx;
        if (hpx != null && hpx > 0) heightPx = hpx;
      }
    }
    float density = 1f;
    if (context != null && context.getResources() != null && context.getResources().getDisplayMetrics() != null) {
      float d = context.getResources().getDisplayMetrics().density;
      if (d > 0f) density = d;
    }
    if (widthPx <= 0) widthPx = Math.round(widthDp * density);
    if (heightPx <= 0) heightPx = Math.round(heightDp * density);
    return new AdSizeSpec(widthDp, heightDp, widthPx, heightPx);
  }

  private static Integer invokeIntMethod(Object target, String name) {
    try {
      Method m = target.getClass().getMethod(name);
      m.setAccessible(true);
      Object res = m.invoke(target);
      return res instanceof Integer ? (Integer) res : null;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Integer invokeIntMethod(
      Object target, String name, Class<?> paramType, Object arg) {
    try {
      Method m = target.getClass().getMethod(name, paramType);
      m.setAccessible(true);
      Object res = m.invoke(target, arg);
      return res instanceof Integer ? (Integer) res : null;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static ClassLoader resolveClassLoader(Context context, Object fallback) {
    if (fallback != null && fallback.getClass().getClassLoader() != null) {
      return fallback.getClass().getClassLoader();
    }
    if (context != null && context.getClassLoader() != null) {
      return context.getClassLoader();
    }
    return GmsAds.class.getClassLoader();
  }

  static final class AdSizeSpec {
    final int widthDp;
    final int heightDp;
    final int widthPx;
    final int heightPx;

    AdSizeSpec(int widthDp, int heightDp, int widthPx, int heightPx) {
      this.widthDp = widthDp;
      this.heightDp = heightDp;
      this.widthPx = widthPx;
      this.heightPx = heightPx;
    }

    String label() {
      return widthDp + "x" + heightDp;
    }
  }

  // ---- Control-channel command ("ads") ----

  /**
   * Handles the simulator {@code ads} control command:
   *
   * <ul>
   *   <li>{@code adId}: string — deterministic Advertising ID (ignored in favor of all-zeros when
   *       {@code limitAdTracking} is {@code true})
   *   <li>{@code limitAdTracking}: boolean — toggles Android 12+ opt-out all-zeros Ad ID
   *   <li>{@code adOutcome}: {@code ok} | {@code error}
   *   <li>{@code errorCode}: int — error code delivered to {@code AdListener.onAdFailedToLoad}
   *   <li>{@code placeholder}: boolean — enables/disables banner placeholder box rendering
   *   <li>{@code action: "clear"} (or {@code clear: true}) resets defaults and counters
   *   <li>{@code action: "state"} returns current state without modifying it
   * </ul>
   */
  public JSONObject command(JSONObject c) throws JSONException {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
    String action = c.optString("action", "").trim().toLowerCase(Locale.ROOT);
    if ("clear".equals(action) || c.optBoolean("clear", false)) {
      adId = DEFAULT_AD_ID;
      limitAdTrackingEnabled = false;
      adOutcome = "ok";
      errorCode = DEFAULT_ERROR_CODE;
      placeholderEnabled = true;
      initialized = false;
      loadedBannerCount.set(0);
      failedBannerCount.set(0);
      lastAdSize = null;
      lastAdUnitId = null;
      return describe();
    }
    if ("state".equals(action)) {
      return describe();
    }
    if (c.has("adId")) {
      adId = c.getString("adId");
    }
    if (c.has("limitAdTracking")) {
      limitAdTrackingEnabled = c.getBoolean("limitAdTracking");
    }
    if (c.has("adOutcome")) {
      String normalized = c.getString("adOutcome").trim().toLowerCase(Locale.ROOT);
      switch (normalized) {
        case "ok":
          adOutcome = "ok";
          break;
        case "error":
          adOutcome = "error";
          break;
        default:
          throw new IllegalArgumentException("Unknown ads adOutcome: " + normalized);
      }
    }
    if (c.has("errorCode")) {
      errorCode = c.getInt("errorCode");
    }
    if (c.has("placeholder")) {
      placeholderEnabled = c.getBoolean("placeholder");
    }
    return describe();
  }

  public JSONObject describe() throws JSONException {
    JSONObject out =
        new JSONObject()
            .put("adId", effectiveAdId())
            .put("limitAdTracking", limitAdTrackingEnabled)
            .put("adOutcome", adOutcome)
            .put("errorCode", errorCode)
            .put("placeholder", placeholderEnabled)
            .put("initialized", initialized)
            .put("loadedBannerCount", loadedBannerCount.get())
            .put("failedBannerCount", failedBannerCount.get());
    if (lastAdSize != null) out.put("lastAdSize", lastAdSize);
    if (lastAdUnitId != null) out.put("lastAdUnitId", lastAdUnitId);
    return out;
  }
}

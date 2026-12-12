package ee.schimke.composeai.simulator.gms.cast;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import sun.misc.Unsafe;

/**
 * Stateful simulation engine for Google Cast ({@code play-services-cast} and {@code
 * play-services-cast-framework}).
 *
 * <p>Pre-populates a default {@code "Living Room TV"} virtual receiver so media apps immediately
 * unlock Cast buttons, route pickers, mini-controllers, and expanded casting UI. Controlled via the
 * simulator {@code cast} command.
 */
public final class GmsCast {

  // com.google.android.gms.cast.framework.CastState constants
  public static final int CAST_STATE_NO_DEVICES_AVAILABLE = 1;
  public static final int CAST_STATE_NOT_CONNECTED = 2;
  public static final int CAST_STATE_CONNECTING = 3;
  public static final int CAST_STATE_CONNECTED = 4;

  // com.google.android.gms.cast.MediaStatus player state constants
  public static final int PLAYER_STATE_UNKNOWN = 0;
  public static final int PLAYER_STATE_IDLE = 1;
  public static final int PLAYER_STATE_PLAYING = 2;
  public static final int PLAYER_STATE_PAUSED = 3;
  public static final int PLAYER_STATE_BUFFERING = 4;
  public static final int PLAYER_STATE_LOADING = 5;

  // com.google.android.gms.cast.MediaStatus idle reason constants
  public static final int IDLE_REASON_NONE = 0;
  public static final int IDLE_REASON_FINISHED = 1;
  public static final int IDLE_REASON_CANCELED = 2;
  public static final int IDLE_REASON_INTERRUPTED = 3;
  public static final int IDLE_REASON_ERROR = 4;

  // com.google.android.gms.cast.MediaSeekOptions resume state constants
  public static final int RESUME_STATE_UNCHANGED = 0;
  public static final int RESUME_STATE_PLAY = 1;
  public static final int RESUME_STATE_PAUSE = 2;

  public static final String DEFAULT_DEVICE_ID = "sim-cast-living-room-tv";
  public static final String DEFAULT_FRIENDLY_NAME = "Living Room TV";
  public static final String DEFAULT_MODEL_NAME = "Chromecast";
  public static final String DEFAULT_DEVICE_VERSION = "1.56";

  private static final String CAST_CONTEXT_CLASS =
      "com.google.android.gms.cast.framework.CastContext";
  private static final String SESSION_MANAGER_CLASS =
      "com.google.android.gms.cast.framework.SessionManager";
  private static final String CAST_SESSION_CLASS =
      "com.google.android.gms.cast.framework.CastSession";
  private static final String CAST_DEVICE_CLASS = "com.google.android.gms.cast.CastDevice";
  private static final String REMOTE_MEDIA_CLIENT_CLASS =
      "com.google.android.gms.cast.framework.media.RemoteMediaClient";

  static {
    PlayServices.registerSimulatedApi(GmsCast::isCastClient);
  }

  static boolean isCastClient(Object api) {
    if (api == null) return false;
    String cls = api.getClass().getName();
    return cls.startsWith("com.google.android.gms.cast.");
  }

  /** Immutable metadata describing a virtual Cast receiver. */
  public static final class VirtualDevice {
    private final String deviceId;
    private final String friendlyName;
    private final String modelName;
    private final String deviceVersion;

    public VirtualDevice(
        String deviceId, String friendlyName, String modelName, String deviceVersion) {
      this.deviceId = deviceId;
      this.friendlyName = friendlyName;
      this.modelName = modelName;
      this.deviceVersion = deviceVersion;
    }

    public String deviceId() {
      return deviceId;
    }

    public String friendlyName() {
      return friendlyName;
    }

    public String modelName() {
      return modelName;
    }

    public String deviceVersion() {
      return deviceVersion;
    }

    JSONObject toJson() throws JSONException {
      return new JSONObject()
          .put("deviceId", deviceId)
          .put("friendlyName", friendlyName)
          .put("modelName", modelName)
          .put("deviceVersion", deviceVersion);
    }
  }

  public static final long DEFAULT_PROGRESS_INTERVAL_MS = 1000L;

  /** The app's {@code MediaRouter} routes for the receivers ({@link CastMediaRoutes}). */
  interface RouteBridge {
    /** The receivers, the session or the volume changed. */
    void changed();
  }

  /** {@code CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID}. */
  static final String DEFAULT_RECEIVER_APP_ID = "CC1AD845";

  private static final String OPTIONS_PROVIDER_KEY =
      "com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME";

  interface Cancellable {
    void cancel();
  }

  interface Scheduler {
    void post(Runnable task);

    Cancellable scheduleDelayed(Runnable task, long delayMs);

    long nowMs();
  }

  private static final class ProgressListenerEntry {
    final Object listener;
    final long intervalMs;
    long generation;
    Cancellable scheduled;

    ProgressListenerEntry(Object listener, long intervalMs) {
      this.listener = listener;
      this.intervalMs = intervalMs;
    }

    void cancel() {
      generation++;
      if (scheduled != null) {
        scheduled.cancel();
        scheduled = null;
      }
    }
  }

  private static final class SessionListenerEntry {
    final Object listener;
    final Class<?> sessionClass;

    SessionListenerEntry(Object listener, Class<?> sessionClass) {
      this.listener = listener;
      this.sessionClass = sessionClass;
    }

    boolean matches(Object session) {
      if (sessionClass == null || session == null) return true;
      return sessionClass.isInstance(session);
    }
  }

  private static volatile GmsCast active;

  private final Application app;
  private final Scheduler scheduler;
  private final Executor main;
  private final AtomicInteger sessionCounter = new AtomicInteger();
  private final Object progressLock = new Object();

  private final List<VirtualDevice> devices = Collections.synchronizedList(new ArrayList<>());
  private final Map<Object, VirtualDevice> deviceBindings =
      Collections.synchronizedMap(new WeakHashMap<>());

  private final List<Object> castStateListeners = new CopyOnWriteArrayList<>();
  private final List<SessionListenerEntry> sessionManagerListeners = new CopyOnWriteArrayList<>();
  private final List<Object> mediaCallbacks = new CopyOnWriteArrayList<>();
  private final List<ProgressListenerEntry> progressListeners = new CopyOnWriteArrayList<>();

  private volatile ClassLoader lastLoader;
  private volatile Object castContextInstance;
  private volatile Object sessionManagerInstance;
  private volatile Object remoteMediaClientInstance;

  private volatile int castState = CAST_STATE_NOT_CONNECTED;
  private volatile boolean connecting = false;
  private volatile boolean connected = false;
  private volatile boolean disconnecting = false;
  private volatile boolean suspended = false;
  private volatile String activeSessionId = null;
  private volatile VirtualDevice activeDevice = null;
  private volatile Object activeCastSession = null;
  private volatile Object activeCastDeviceObject = null;

  private volatile RouteBridge routes;
  private volatile String receiverAppId;

  /** Whether the receiver fetches what it is loaded with ({@link CastReceiver}). */
  private volatile boolean fetch = false;

  private volatile long bufferAheadMs = CastReceiver.DEFAULT_BUFFER_AHEAD_MS;

  /** The receiver's fetch of the current load, or null; the last one stays for {@code state}. */
  private volatile CastReceiver receiver;

  private volatile CastReceiver lastReceiver;

  /** Whether to autoplay once the receiver's fetch has loaded. */
  private volatile boolean pendingAutoplay;

  /** A seek asked for while the receiver's fetch was loading, or -1. */
  private volatile long pendingSeekMs = -1L;

  /** The simulator's control channel, for {@code cast} events: null in tests. */
  private volatile java.util.function.BiConsumer<String, JSONObject> events;

  /** Whether the app's Cast calls must be on the main thread, as Play services checks. */
  private volatile boolean enforceMainThread = true;

  /** Whether discovery found no receivers for want of {@code ACCESS_LOCAL_NETWORK}. */
  private volatile boolean discoveryBlocked;

  private volatile double volume = 0.5;
  private volatile boolean mute = false;

  private volatile Object currentMediaInfo = null;
  private volatile String contentId = null;
  private volatile String mediaTitle = null;
  private volatile int playerState = PLAYER_STATE_IDLE;
  private volatile int idleReason = IDLE_REASON_NONE;
  private volatile long streamPositionMs = 0L;
  private volatile long streamDurationMs = 0L;
  private volatile long playbackAnchorMs = -1L;

  private GmsCast(Application app, Scheduler scheduler) {
    this.app = app;
    this.scheduler = scheduler;
    this.main = scheduler::post;
    this.devices.add(defaultDevice());
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("cast");

  private static VirtualDevice defaultDevice() {
    return new VirtualDevice(
        DEFAULT_DEVICE_ID, DEFAULT_FRIENDLY_NAME, DEFAULT_MODEL_NAME, DEFAULT_DEVICE_VERSION);
  }

  public static GmsCast install(Application app) {
    GmsCast existing = active;
    if (existing != null && existing.app == app) {
      return existing;
    }
    Handler handler = new Handler(Looper.getMainLooper());
    GmsCast engine = new GmsCast(app, handlerScheduler(handler));
    active = engine;
    return engine;
  }

  static GmsCast installForTest(Executor main) {
    return installForTest(executorScheduler(main));
  }

  static GmsCast installForTest(Scheduler scheduler) {
    GmsCast prev = active;
    if (prev != null) {
      prev.cancelAllProgressTimers();
    }
    GmsCast engine = new GmsCast(null, scheduler);
    active = engine;
    return engine;
  }

  /**
   * Play services' {@code Preconditions.checkMainThread}: the Cast framework's {@code CastContext},
   * {@code SessionManager}, {@code Session} and {@code RemoteMediaClient} calls throw off the main
   * thread, {@code IllegalStateException: Must be called from the main thread.}
   */
  public static void checkMainThread() {
    GmsCast engine = active;
    if (engine != null && !engine.enforceMainThread) return;
    boolean main;
    try {
      main = Looper.myLooper() == Looper.getMainLooper();
    } catch (RuntimeException | LinkageError noLooper) {
      return; // Unit tests on android.jar's stubs.
    }
    if (!main) throw new IllegalStateException("Must be called from the main thread.");
  }

  /** Where {@code cast} events go: the simulator's control channel. */
  void setEvents(java.util.function.BiConsumer<String, JSONObject> events) {
    this.events = events;
  }

  private void emit(JSONObject body) {
    java.util.function.BiConsumer<String, JSONObject> sink = events;
    if (sink != null) sink.accept("cast", body);
  }

  public static GmsCast current() {
    return active;
  }

  public static void resetCurrent() {
    GmsCast prev = active;
    if (prev != null) {
      prev.cancelAllProgressTimers();
    }
    active = null;
  }

  public static GmsCast getOrCreate() {
    GmsCast cur = active;
    if (cur != null) return cur;
    GmsCast created = new GmsCast(null, defaultScheduler());
    active = created;
    return created;
  }

  private static Scheduler defaultScheduler() {
    try {
      Looper mainLooper = Looper.getMainLooper();
      if (mainLooper != null) {
        return handlerScheduler(new Handler(mainLooper));
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    return executorScheduler(Runnable::run);
  }

  private static Scheduler handlerScheduler(Handler handler) {
    return new Scheduler() {
      @Override
      public void post(Runnable task) {
        handler.post(task);
      }

      @Override
      public Cancellable scheduleDelayed(Runnable task, long delayMs) {
        handler.postDelayed(task, delayMs);
        return () -> handler.removeCallbacks(task);
      }

      @Override
      public long nowMs() {
        try {
          return SystemClock.uptimeMillis();
        } catch (RuntimeException | LinkageError ignored) {
          return System.currentTimeMillis();
        }
      }
    };
  }

  private static Scheduler executorScheduler(Executor executor) {
    return new Scheduler() {
      @Override
      public void post(Runnable task) {
        executor.execute(task);
      }

      @Override
      public Cancellable scheduleDelayed(Runnable task, long delayMs) {
        return () -> {};
      }

      @Override
      public long nowMs() {
        return 0L;
      }
    };
  }

  private ClassLoader resolveLoader(ClassLoader candidate) {
    if (candidate != null) {
      lastLoader = candidate;
      return candidate;
    }
    if (lastLoader != null) return lastLoader;
    if (app != null && app.getClassLoader() != null) return app.getClassLoader();
    return getClass().getClassLoader();
  }

  // ---- CastContext & SessionManager accessors ----

  public Object getSharedInstance(ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    if (PlayServices.status(0) != PlayServices.SUCCESS) {
      throw new IllegalStateException("Play Services unavailable (" + PlayServices.status(0) + ")");
    }
    Object instance = castContextInstance;
    if (instance == null || !isSameLoader(instance, resolved)) {
      instance = allocateInstance(CAST_CONTEXT_CLASS, resolved);
      castContextInstance = instance;
    }
    attachRoutes(resolved);
    return instance;
  }

  /**
   * {@code CastContext.getMergedSelector()}: the {@code MediaRouteSelector} for receivers running
   * the app's receiver app, or null when the app has no {@code androidx.mediarouter}.
   */
  public Object getMergedSelector(ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    if (!hasMediaRouter(resolved)) return null;
    return CastMediaRoutes.selector(receiverAppId(resolved));
  }

  /** The receiver app id the app's {@code OptionsProvider} names, or the Default Media Receiver. */
  String receiverAppId(ClassLoader loader) {
    String id = receiverAppId;
    if (id != null) return id;
    id = DEFAULT_RECEIVER_APP_ID;
    if (app != null) {
      try {
        android.content.pm.ApplicationInfo info =
            app.getPackageManager()
                .getApplicationInfo(
                    app.getPackageName(), android.content.pm.PackageManager.GET_META_DATA);
        String provider = info.metaData == null ? null : info.metaData.getString(OPTIONS_PROVIDER_KEY);
        if (provider != null) {
          Object instance = Class.forName(provider, true, loader).getDeclaredConstructor().newInstance();
          Object options =
              instance
                  .getClass()
                  .getMethod("getCastOptions", android.content.Context.class)
                  .invoke(instance, app);
          Object named = invokeNoArg(options, "getReceiverApplicationId");
          if (named instanceof String s && !s.isEmpty()) id = s;
        }
      } catch (ReflectiveOperationException
          | android.content.pm.PackageManager.NameNotFoundException
          | RuntimeException
          | LinkageError ignored) {
        // No options provider to read, or one that needs more than the simulator has.
      }
    }
    receiverAppId = id;
    return id;
  }

  /** Whether [loader] has the app's {@code androidx.mediarouter}, which the routes extend. */
  static boolean hasMediaRouter(ClassLoader loader) {
    try {
      Class.forName("androidx.mediarouter.media.MediaRouteProvider", false, loader);
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /** Publishes the receivers as the app's {@code MediaRouter} routes, once, when it can. */
  private synchronized void attachRoutes(ClassLoader loader) {
    if (routes != null || app == null || !hasMediaRouter(loader)) return;
    // Android 17: a media router whose discovery starts before ACCESS_LOCAL_NETWORK is granted
    // gets no network routes, and is not sent them once it is: until the process restarts.
    if (!hasLocalNetworkAccess()) {
      discoveryBlocked = true;
      if (!connected && !connecting) setCastState(CAST_STATE_NO_DEVICES_AVAILABLE);
    }
    try {
      routes = CastMediaRoutes.attach(app, this, receiverAppId(loader));
    } catch (RuntimeException | LinkageError e) {
      // An app whose androidx.mediarouter differs from the one the routes were written for.
      routes = () -> {};
    }
  }

  /** Whether the app may discover receivers on the local network now (Android 17's permission). */
  private boolean hasLocalNetworkAccess() {
    try {
      if (android.os.Build.VERSION.SDK_INT < 37) return true;
      return app.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK")
          == android.content.pm.PackageManager.PERMISSION_GRANTED;
    } catch (RuntimeException | LinkageError e) {
      return true;
    }
  }

  /** The receivers the app's discovery sees: none when it started without local network access. */
  List<VirtualDevice> discoveredDevices() {
    return discoveryBlocked ? new ArrayList<>() : devicesSnapshot();
  }

  public boolean isDiscoveryBlocked() {
    return discoveryBlocked;
  }

  private void routesChanged() {
    RouteBridge bridge = routes;
    if (bridge != null) bridge.changed();
  }

  public Object getSharedInstanceAsync(ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    Exception psErr = GmsCastTasks.playServicesError(resolved);
    if (psErr != null) {
      return GmsCastTasks.deferredFailure(resolved, main, psErr);
    }
    Object instance = getSharedInstance(resolved);
    return GmsCastTasks.deferredResult(resolved, main, instance);
  }

  public Object getSessionManager(ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    Object instance = sessionManagerInstance;
    if (instance == null || !isSameLoader(instance, resolved)) {
      instance = allocateInstance(SESSION_MANAGER_CLASS, resolved);
      sessionManagerInstance = instance;
    }
    return instance;
  }

  public Object getCurrentSession() {
    return connected || connecting ? activeCastSession : null;
  }

  public Object getCurrentCastSession() {
    return connected || connecting ? activeCastSession : null;
  }

  public int getCastState() {
    return castState;
  }

  public boolean isConnected() {
    return connected;
  }

  /**
   * How many cast state, session, media and progress listeners the app has registered now: with a
   * session, its control panel's "in use".
   */
  public int listenerCount() {
    return castStateListeners.size()
        + sessionManagerListeners.size()
        + mediaCallbacks.size()
        + progressListeners.size();
  }

  public boolean isConnecting() {
    return connecting;
  }

  public boolean isDisconnected() {
    return !connected && !connecting;
  }

  public boolean isDisconnecting() {
    return disconnecting;
  }

  public boolean isSuspended() {
    return suspended;
  }

  public String getSessionId() {
    return activeSessionId;
  }

  public double getVolume() {
    return volume;
  }

  public void setVolume(double newVolume) {
    double clamped = Math.max(0.0, Math.min(1.0, newVolume));
    if (clamped == this.volume) return;
    this.volume = clamped;
    routesChanged();
  }

  public boolean isMute() {
    return mute;
  }

  public void setMute(boolean mute) {
    this.mute = mute;
  }

  public Object getActiveCastDevice(ClassLoader loader) {
    VirtualDevice dev = activeDevice;
    if (dev == null) return null;
    ClassLoader resolved = resolveLoader(loader);
    Object existing = activeCastDeviceObject;
    if (existing != null && isSameLoader(existing, resolved)) {
      return existing;
    }
    Object allocated = allocateInstance(CAST_DEVICE_CLASS, resolved);
    if (allocated != null) {
      deviceBindings.put(allocated, dev);
      activeCastDeviceObject = allocated;
    }
    return allocated;
  }

  public VirtualDevice deviceFor(Object castDeviceObject) {
    if (castDeviceObject != null) {
      VirtualDevice bound = deviceBindings.get(castDeviceObject);
      if (bound != null) return bound;
    }
    VirtualDevice current = activeDevice;
    if (current != null) return current;
    synchronized (devices) {
      return devices.isEmpty() ? null : devices.get(0);
    }
  }

  public Object getRemoteMediaClient(ClassLoader loader) {
    if (!connected && !connecting) return null;
    ClassLoader resolved = resolveLoader(loader);
    Object instance = remoteMediaClientInstance;
    if (instance == null || !isSameLoader(instance, resolved)) {
      instance = allocateInstance(REMOTE_MEDIA_CLIENT_CLASS, resolved);
      remoteMediaClientInstance = instance;
    }
    return instance;
  }

  public List<VirtualDevice> devicesSnapshot() {
    synchronized (devices) {
      return new ArrayList<>(devices);
    }
  }

  public VirtualDevice activeDevice() {
    return activeDevice;
  }

  // ---- Listeners ----

  public void addCastStateListener(Object listener) {
    if (listener != null && !castStateListeners.contains(listener)) {
      castStateListeners.add(listener);
    }
  }

  public void removeCastStateListener(Object listener) {
    if (listener != null) {
      castStateListeners.remove(listener);
    }
  }

  public void addSessionManagerListener(Object listener, Class<?> sessionClass) {
    if (listener == null) return;
    for (SessionListenerEntry entry : sessionManagerListeners) {
      if (entry.listener == listener && entry.sessionClass == sessionClass) {
        return;
      }
    }
    sessionManagerListeners.add(new SessionListenerEntry(listener, sessionClass));
  }

  public void removeSessionManagerListener(Object listener, Class<?> sessionClass) {
    if (listener == null) return;
    sessionManagerListeners.removeIf(
        entry ->
            entry.listener == listener
                && (sessionClass == null || entry.sessionClass == sessionClass));
  }

  public void registerMediaCallback(Object callback) {
    if (callback != null && !mediaCallbacks.contains(callback)) {
      mediaCallbacks.add(callback);
    }
  }

  public void unregisterMediaCallback(Object callback) {
    if (callback != null) {
      mediaCallbacks.remove(callback);
    }
  }

  public boolean addProgressListener(Object listener) {
    return addProgressListener(listener, DEFAULT_PROGRESS_INTERVAL_MS);
  }

  public boolean addProgressListener(Object listener, long intervalMs) {
    if (listener == null || intervalMs <= 0L) return false;
    synchronized (progressLock) {
      removeProgressListenerLocked(listener);
      ProgressListenerEntry entry = new ProgressListenerEntry(listener, intervalMs);
      progressListeners.add(entry);
      if (playerState == PLAYER_STATE_PLAYING) {
        scheduleProgressEntryLocked(entry);
      }
    }
    return true;
  }

  public void removeProgressListener(Object listener) {
    if (listener == null) return;
    synchronized (progressLock) {
      removeProgressListenerLocked(listener);
    }
  }

  private void removeProgressListenerLocked(Object listener) {
    for (ProgressListenerEntry entry : progressListeners) {
      if (entry.listener == listener || entry.listener.equals(listener)) {
        entry.cancel();
        progressListeners.remove(entry);
      }
    }
  }

  // ---- Device & session lifecycle ----

  public VirtualDevice addDevice(
      String deviceId, String friendlyName, String modelName, String deviceVersion) {
    String name =
        friendlyName != null && !friendlyName.trim().isEmpty()
            ? friendlyName.trim()
            : DEFAULT_FRIENDLY_NAME;
    String id =
        deviceId != null && !deviceId.trim().isEmpty()
            ? deviceId.trim()
            : "sim-cast-" + slugify(name);
    String model =
        modelName != null && !modelName.trim().isEmpty() ? modelName.trim() : DEFAULT_MODEL_NAME;
    String version =
        deviceVersion != null && !deviceVersion.trim().isEmpty()
            ? deviceVersion.trim()
            : DEFAULT_DEVICE_VERSION;
    VirtualDevice dev = new VirtualDevice(id, name, model, version);
    synchronized (devices) {
      devices.removeIf(d -> d.deviceId.equalsIgnoreCase(id));
      devices.add(dev);
    }
    if (!connected && !connecting && !discoveryBlocked) {
      setCastState(CAST_STATE_NOT_CONNECTED);
    }
    routesChanged();
    return dev;
  }

  public boolean removeDevice(String query) {
    if (query == null || query.trim().isEmpty()) return false;
    String target = query.trim();
    VirtualDevice removed = null;
    synchronized (devices) {
      for (int i = 0; i < devices.size(); i++) {
        VirtualDevice d = devices.get(i);
        if (d.deviceId.equalsIgnoreCase(target) || d.friendlyName.equalsIgnoreCase(target)) {
          removed = devices.remove(i);
          break;
        }
      }
    }
    if (removed == null) return false;
    if (activeDevice != null && activeDevice.deviceId.equalsIgnoreCase(removed.deviceId)) {
      disconnect(true, null);
    } else if (!connected && !connecting && devices.isEmpty()) {
      setCastState(CAST_STATE_NO_DEVICES_AVAILABLE);
    }
    routesChanged();
    return true;
  }

  public void clearDevices() {
    if (connected || connecting) {
      disconnect(true, null);
    }
    devices.clear();
    setCastState(CAST_STATE_NO_DEVICES_AVAILABLE);
    routesChanged();
  }

  public void connect(String deviceQuery, ClassLoader loader) {
    VirtualDevice target = findDevice(deviceQuery);
    if (connected || connecting) {
      disconnect(true, loader);
    }
    ClassLoader resolved = resolveLoader(loader);
    Object session = allocateInstance(CAST_SESSION_CLASS, resolved);
    Object castDeviceObj = allocateInstance(CAST_DEVICE_CLASS, resolved);
    if (castDeviceObj != null) {
      deviceBindings.put(castDeviceObj, target);
    }
    String sessionId = "sim-cast-session-" + sessionCounter.incrementAndGet();

    activeDevice = target;
    activeCastSession = session;
    activeCastDeviceObject = castDeviceObj;
    activeSessionId = sessionId;
    connecting = true;
    connected = false;
    disconnecting = false;
    suspended = false;

    setCastState(CAST_STATE_CONNECTING);
    notifySessionLifecycle("onSessionStarting", session);

    connecting = false;
    connected = true;
    setCastState(CAST_STATE_CONNECTED);
    notifySessionLifecycle("onSessionStarted", session, sessionId);
    routesChanged();
  }

  public void disconnect(boolean stopCasting, ClassLoader loader) {
    if (!connected && !connecting) return;
    Object prevSession = activeCastSession;
    disconnecting = true;
    notifySessionLifecycle("onSessionEnding", prevSession);

    connected = false;
    connecting = false;
    disconnecting = false;
    suspended = false;
    activeDevice = null;
    activeCastSession = null;
    activeCastDeviceObject = null;
    activeSessionId = null;

    if (stopCasting) cancelReceiver();
    synchronized (progressLock) {
      if (stopCasting) {
        playerState = PLAYER_STATE_IDLE;
        idleReason = IDLE_REASON_NONE;
        streamPositionMs = 0L;
        currentMediaInfo = null;
        contentId = null;
        mediaTitle = null;
        streamDurationMs = 0L;
      } else if (playerState == PLAYER_STATE_PLAYING) {
        streamPositionMs = currentStreamPositionMsLocked();
      }
      playbackAnchorMs = -1L;
      cancelAllProgressTimersLocked();
    }

    setCastState(devices.isEmpty() ? CAST_STATE_NO_DEVICES_AVAILABLE : CAST_STATE_NOT_CONNECTED);
    notifySessionLifecycle("onSessionEnded", prevSession, 0);
    routesChanged();
  }

  public void suspendSession(int reason) {
    if (!connected || suspended) return;
    suspended = true;
    notifySessionLifecycle("onSessionSuspended", activeCastSession, reason);
  }

  public void resumeSession() {
    if (!connected || !suspended) return;
    suspended = false;
    notifySessionLifecycle("onSessionResumed", activeCastSession, true);
  }

  private VirtualDevice findDevice(String query) {
    synchronized (devices) {
      if (devices.isEmpty()) {
        throw new IllegalStateException("No Cast devices available");
      }
      if (query == null || query.trim().isEmpty()) {
        return devices.get(0);
      }
      String trimmed = query.trim();
      for (VirtualDevice d : devices) {
        if (d.deviceId.equalsIgnoreCase(trimmed) || d.friendlyName.equalsIgnoreCase(trimmed)) {
          return d;
        }
      }
      throw new IllegalArgumentException("Cast device not found: " + trimmed);
    }
  }

  private void setCastState(int newState) {
    if (this.castState == newState) return;
    this.castState = newState;
    for (Object listener : castStateListeners) {
      main.execute(() -> invokeCastStateListener(listener, newState));
    }
  }

  private static void invokeCastStateListener(Object listener, int newState) {
    try {
      Method m = listener.getClass().getMethod("onCastStateChanged", int.class);
      m.setAccessible(true);
      m.invoke(listener, newState);
    } catch (ReflectiveOperationException | RuntimeException ignored) {
    }
  }

  private void notifySessionLifecycle(String methodName, Object session, Object... extraArgs) {
    for (SessionListenerEntry entry : sessionManagerListeners) {
      if (!entry.matches(session)) continue;
      main.execute(() -> invokeSessionListener(entry.listener, methodName, session, extraArgs));
    }
  }

  private static void invokeSessionListener(
      Object listener, String methodName, Object session, Object... extraArgs) {
    int expectedParams = 1 + extraArgs.length;
    Object[] callArgs = new Object[expectedParams];
    callArgs[0] = session;
    System.arraycopy(extraArgs, 0, callArgs, 1, extraArgs.length);
    for (Method m : listener.getClass().getMethods()) {
      if (!methodName.equals(m.getName()) || m.getParameterCount() != expectedParams) continue;
      try {
        m.setAccessible(true);
        m.invoke(listener, callArgs);
        return;
      } catch (ReflectiveOperationException | IllegalArgumentException ignored) {
      }
    }
  }

  // ---- RemoteMediaClient operations ----

  public Object loadMediaRequest(Object mediaLoadRequestData, ClassLoader loader) {
    Object mediaInfo = invokeNoArg(mediaLoadRequestData, "getMediaInfo");
    Boolean autoplayObj = asBoolean(invokeNoArg(mediaLoadRequestData, "getAutoplay"));
    boolean autoplay = autoplayObj == null || autoplayObj;
    Long currentTime = asLong(invokeNoArg(mediaLoadRequestData, "getCurrentTime"));
    long requested = currentTime != null && currentTime >= 0 ? currentTime : -1L;
    return loadMedia(mediaInfo, autoplay, Math.max(0L, requested), requested, loader);
  }

  public Object loadMediaWithOptions(Object mediaInfo, Object mediaLoadOptions, ClassLoader loader) {
    Boolean autoplayObj = asBoolean(invokeNoArg(mediaLoadOptions, "getAutoplay"));
    boolean autoplay = autoplayObj == null || autoplayObj;
    Long playPos = asLong(invokeNoArg(mediaLoadOptions, "getPlayPosition"));
    long requested = playPos != null && playPos >= 0 ? playPos : -1L;
    return loadMedia(mediaInfo, autoplay, Math.max(0L, requested), requested, loader);
  }

  public Object loadMedia(
      Object mediaInfo, boolean autoplay, long playPositionMs, ClassLoader loader) {
    return loadMedia(mediaInfo, autoplay, playPositionMs, playPositionMs, loader);
  }

  /** [requestedStartMs] is -1 when the load names no start: a live stream joins at its edge. */
  Object loadMedia(
      Object mediaInfo,
      boolean autoplay,
      long playPositionMs,
      long requestedStartMs,
      ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    cancelReceiver();
    CastReceiver.Request fetchRequest = fetch ? receiverRequest(mediaInfo, requestedStartMs) : null;
    if (fetchRequest != null) {
      synchronized (progressLock) {
        this.currentMediaInfo = mediaInfo;
        extractMediaInfo(mediaInfo);
        this.streamPositionMs = clampPosition(playPositionMs);
        this.playerState = PLAYER_STATE_LOADING;
        this.idleReason = IDLE_REASON_NONE;
        this.playbackAnchorMs = -1L;
        this.pendingAutoplay = autoplay;
        this.pendingSeekMs = -1L;
        cancelAllProgressTimersLocked();
      }
      CastReceiver r =
          new CastReceiver(
              fetchRequest,
              receiverListener,
              this::getApproximateStreamPosition,
              senderAddresses(),
              bufferAheadMs);
      receiver = r;
      lastReceiver = r;
      notifyMediaCallbacks("onMetadataUpdated");
      notifyMediaCallbacks("onStatusUpdated");
      r.start();
      return GmsCastTasks.mediaChannelPendingResult(resolved, true);
    }
    synchronized (progressLock) {
      this.currentMediaInfo = mediaInfo;
      extractMediaInfo(mediaInfo);
      this.streamPositionMs = clampPosition(playPositionMs);
      this.playerState = autoplay ? PLAYER_STATE_PLAYING : PLAYER_STATE_PAUSED;
      if (autoplay) {
        this.playbackAnchorMs = scheduler.nowMs();
        rescheduleAllProgressTimersLocked();
      } else {
        this.playbackAnchorMs = -1L;
        cancelAllProgressTimersLocked();
      }
    }
    notifyMediaCallbacks("onMetadataUpdated");
    notifyMediaCallbacks("onStatusUpdated");
    notifyProgressListeners();
    return GmsCastTasks.mediaChannelPendingResult(resolved, true);
  }

  public Object playMedia(ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    if (deferWhileLoading(true, -1L)) return GmsCastTasks.mediaChannelPendingResult(resolved, true);
    synchronized (progressLock) {
      if (this.playerState == PLAYER_STATE_PLAYING) {
        this.streamPositionMs = currentStreamPositionMsLocked();
      }
      this.playerState = PLAYER_STATE_PLAYING;
      this.playbackAnchorMs = scheduler.nowMs();
      rescheduleAllProgressTimersLocked();
    }
    notifyMediaCallbacks("onStatusUpdated");
    return GmsCastTasks.mediaChannelPendingResult(resolved, true);
  }

  public Object pauseMedia(ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    if (deferWhileLoading(false, -1L)) return GmsCastTasks.mediaChannelPendingResult(resolved, true);
    synchronized (progressLock) {
      if (this.playerState == PLAYER_STATE_PLAYING) {
        this.streamPositionMs = currentStreamPositionMsLocked();
      }
      this.playbackAnchorMs = -1L;
      this.playerState = PLAYER_STATE_PAUSED;
      cancelAllProgressTimersLocked();
    }
    notifyMediaCallbacks("onStatusUpdated");
    return GmsCastTasks.mediaChannelPendingResult(resolved, true);
  }

  public Object stopMedia(ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    cancelReceiver();
    synchronized (progressLock) {
      this.playbackAnchorMs = -1L;
      this.playerState = PLAYER_STATE_IDLE;
      this.idleReason = IDLE_REASON_CANCELED;
      this.streamPositionMs = 0L;
      cancelAllProgressTimersLocked();
    }
    notifyMediaCallbacks("onStatusUpdated");
    notifyProgressListeners();
    return GmsCastTasks.mediaChannelPendingResult(resolved, true);
  }

  public Object seekMedia(long positionMs, int resumeState, ClassLoader loader) {
    ClassLoader resolved = resolveLoader(loader);
    Boolean resume =
        resumeState == RESUME_STATE_PLAY ? Boolean.TRUE : resumeState == RESUME_STATE_PAUSE ? Boolean.FALSE : null;
    if (deferWhileLoading(resume, Math.max(0L, positionMs))) {
      return GmsCastTasks.mediaChannelPendingResult(resolved, true);
    }
    synchronized (progressLock) {
      this.streamPositionMs = clampPosition(positionMs);
      if (resumeState == RESUME_STATE_PLAY) {
        this.playerState = PLAYER_STATE_PLAYING;
      } else if (resumeState == RESUME_STATE_PAUSE) {
        this.playerState = PLAYER_STATE_PAUSED;
      }
      if (this.playerState == PLAYER_STATE_PLAYING) {
        this.playbackAnchorMs = scheduler.nowMs();
        rescheduleAllProgressTimersLocked();
      } else {
        this.playbackAnchorMs = -1L;
        cancelAllProgressTimersLocked();
      }
    }
    notifyMediaCallbacks("onStatusUpdated");
    notifyProgressListeners();
    return GmsCastTasks.mediaChannelPendingResult(resolved, true);
  }

  public Object seekMediaWithOptions(Object seekOptions, ClassLoader loader) {
    Long position = asLong(invokeNoArg(seekOptions, "getPosition"));
    Integer resume = asInt(invokeNoArg(seekOptions, "getResumeState"));
    return seekMedia(
        position != null ? position : getApproximateStreamPosition(),
        resume != null ? resume : RESUME_STATE_UNCHANGED,
        loader);
  }

  public Object togglePlayback(ClassLoader loader) {
    return isPlaying() ? pauseMedia(loader) : playMedia(loader);
  }

  /** What the receiver is asked to fetch, from the app's {@code MediaInfo}; null with no URL. */
  private CastReceiver.Request receiverRequest(Object mediaInfo, long requestedStartMs) {
    if (mediaInfo == null) return null;
    Object url = invokeNoArg(mediaInfo, "getContentUrl");
    if (!(url instanceof String) || ((String) url).isEmpty()) url = invokeNoArg(mediaInfo, "getContentId");
    if (!(url instanceof String) || ((String) url).isEmpty()) return null;
    Object type = invokeNoArg(mediaInfo, "getContentType");
    Object segment = invokeNoArg(mediaInfo, "getHlsSegmentFormat");
    Object videoSegment = invokeNoArg(mediaInfo, "getHlsVideoSegmentFormat");
    Integer streamType = asInt(invokeNoArg(mediaInfo, "getStreamType"));
    Long duration = asLong(invokeNoArg(mediaInfo, "getStreamDuration"));
    return new CastReceiver.Request(
        (String) url,
        type instanceof String ? (String) type : null,
        segment instanceof String ? (String) segment : null,
        videoSegment instanceof String ? (String) videoSegment : null,
        streamType != null && streamType == 2, // MediaInfo.STREAM_TYPE_LIVE
        duration != null && duration > 0 ? duration : 0L,
        requestedStartMs);
  }

  /** The device's own addresses: what an app serving media puts in the URL it loads. */
  private java.util.Set<String> senderAddresses() {
    java.util.Set<String> addresses = new java.util.HashSet<>();
    if (app == null) return addresses;
    try {
      android.net.ConnectivityManager cm = app.getSystemService(android.net.ConnectivityManager.class);
      for (android.net.Network network : cm.getAllNetworks()) {
        android.net.LinkProperties link = cm.getLinkProperties(network);
        if (link == null) continue;
        for (android.net.LinkAddress address : link.getLinkAddresses()) {
          addresses.add(address.getAddress().getHostAddress());
        }
      }
    } catch (RuntimeException | LinkageError ignored) {
      // No network model: URLs are fetched as they are.
    }
    return addresses;
  }

  private void cancelReceiver() {
    CastReceiver r = receiver;
    receiver = null;
    if (r != null) r.cancel();
  }

  private final CastReceiver.Listener receiverListener =
      new CastReceiver.Listener() {
        @Override
        public void loaded(CastReceiver r, long startMs, long durationMs, boolean live) {
          main.execute(() -> receiverLoaded(r, startMs, durationMs));
        }

        @Override
        public void buffering(CastReceiver r, boolean stalled) {
          main.execute(() -> receiverBuffering(r, stalled));
        }

        @Override
        public void duration(CastReceiver r, long durationMs) {
          main.execute(
              () -> {
                if (r != receiver) return;
                synchronized (progressLock) {
                  if (streamDurationMs == 0L) streamDurationMs = durationMs;
                }
                notifyMediaCallbacks("onStatusUpdated");
              });
        }

        @Override
        public void failed(CastReceiver r, String reason) {
          main.execute(() -> receiverFailed(r, reason));
        }
      };

  /**
   * While the receiver's fetch is still loading, a play, pause or seek is what the player does once
   * it has loaded, as a receiver queues them: true when it was deferred.
   */
  private boolean deferWhileLoading(Boolean play, long seekMs) {
    synchronized (progressLock) {
      if (playerState != PLAYER_STATE_LOADING || receiver == null) return false;
      if (play != null) pendingAutoplay = play;
      if (seekMs >= 0L) {
        pendingSeekMs = seekMs;
        streamPositionMs = seekMs;
      }
    }
    return true;
  }

  private void receiverLoaded(CastReceiver r, long startMs, long durationMs) {
    if (r != receiver || playerState != PLAYER_STATE_LOADING) return;
    synchronized (progressLock) {
      if (streamDurationMs == 0L && durationMs > 0L) streamDurationMs = durationMs;
      streamPositionMs = clampPosition(pendingSeekMs >= 0L ? pendingSeekMs : startMs);
      pendingSeekMs = -1L;
      if (pendingAutoplay) {
        playerState = PLAYER_STATE_PLAYING;
        playbackAnchorMs = scheduler.nowMs();
        rescheduleAllProgressTimersLocked();
      } else {
        playerState = PLAYER_STATE_PAUSED;
      }
    }
    notifyMediaCallbacks("onStatusUpdated");
    notifyProgressListeners();
    try {
      emit(new JSONObject().put("state", "receiverLoaded").put("receiver", r.describe()));
    } catch (JSONException ignored) {
    }
  }

  private void receiverBuffering(CastReceiver r, boolean stalled) {
    if (r != receiver) return;
    synchronized (progressLock) {
      if (stalled && playerState == PLAYER_STATE_PLAYING) {
        streamPositionMs = currentStreamPositionMsLocked();
        playbackAnchorMs = -1L;
        playerState = PLAYER_STATE_BUFFERING;
        cancelAllProgressTimersLocked();
      } else if (!stalled && playerState == PLAYER_STATE_BUFFERING) {
        playerState = PLAYER_STATE_PLAYING;
        playbackAnchorMs = scheduler.nowMs();
        rescheduleAllProgressTimersLocked();
      } else {
        return;
      }
    }
    notifyMediaCallbacks("onStatusUpdated");
    try {
      emit(new JSONObject().put("state", stalled ? "receiverBuffering" : "receiverPlaying"));
    } catch (JSONException ignored) {
    }
  }

  private void receiverFailed(CastReceiver r, String reason) {
    if (r != receiver) return;
    receiver = null;
    failMedia();
    try {
      emit(
          new JSONObject()
              .put("state", "receiverError")
              .put("error", reason)
              .put("receiver", r.describe()));
    } catch (JSONException ignored) {
    }
  }

  public long getApproximateStreamPosition() {
    synchronized (progressLock) {
      return currentStreamPositionMsLocked();
    }
  }

  public long getStreamDuration() {
    return streamDurationMs;
  }

  public boolean isPlaying() {
    return playerState == PLAYER_STATE_PLAYING;
  }

  public boolean isPaused() {
    return playerState == PLAYER_STATE_PAUSED;
  }

  public boolean isBuffering() {
    return playerState == PLAYER_STATE_BUFFERING;
  }

  public boolean hasMediaSession() {
    return connected && playerState != PLAYER_STATE_IDLE && playerState != PLAYER_STATE_UNKNOWN;
  }

  public int getPlayerState() {
    return playerState;
  }

  /** {@code RemoteMediaClient.getIdleReason()}: why the player is idle, while it is. */
  public int getIdleReason() {
    return playerState == PLAYER_STATE_IDLE ? idleReason : IDLE_REASON_NONE;
  }

  /**
   * The receiver failing to play what it was given, as a missing or undecodable stream makes it:
   * idle, with {@code IDLE_REASON_ERROR}.
   */
  public void failMedia() {
    cancelReceiver();
    synchronized (progressLock) {
      if (playerState != PLAYER_STATE_IDLE) streamPositionMs = currentStreamPositionMsLocked();
      playbackAnchorMs = -1L;
      playerState = PLAYER_STATE_IDLE;
      idleReason = IDLE_REASON_ERROR;
      cancelAllProgressTimersLocked();
    }
    notifyMediaCallbacks("onStatusUpdated");
  }

  public Object getMediaInfo() {
    return currentMediaInfo;
  }

  private long currentStreamPositionMsLocked() {
    if (playerState == PLAYER_STATE_PLAYING && playbackAnchorMs >= 0L) {
      long elapsed = Math.max(0L, scheduler.nowMs() - playbackAnchorMs);
      return clampPosition(streamPositionMs + elapsed);
    }
    return streamPositionMs;
  }

  private long clampPosition(long positionMs) {
    long pos = Math.max(0L, positionMs);
    long dur = streamDurationMs;
    if (dur > 0L && pos > dur) {
      pos = dur;
    }
    return pos;
  }

  private void extractMediaInfo(Object mediaInfo) {
    if (mediaInfo == null) {
      this.contentId = null;
      this.mediaTitle = null;
      this.streamDurationMs = 0L;
      return;
    }
    Object cid = invokeNoArg(mediaInfo, "getContentId");
    this.contentId = cid instanceof String ? (String) cid : null;
    Long dur = asLong(invokeNoArg(mediaInfo, "getStreamDuration"));
    this.streamDurationMs = dur != null && dur > 0L ? dur : 0L;
    Object metadata = invokeNoArg(mediaInfo, "getMetadata");
    if (metadata != null) {
      try {
        Method getString = metadata.getClass().getMethod("getString", String.class);
        getString.setAccessible(true);
        Object title = getString.invoke(metadata, "com.google.android.gms.cast.metadata.TITLE");
        this.mediaTitle = title instanceof String ? (String) title : null;
      } catch (ReflectiveOperationException | RuntimeException ignored) {
        this.mediaTitle = null;
      }
    } else {
      this.mediaTitle = null;
    }
  }

  private void notifyMediaCallbacks(String methodName) {
    for (Object cb : mediaCallbacks) {
      main.execute(
          () -> {
            try {
              Method m = cb.getClass().getMethod(methodName);
              m.setAccessible(true);
              m.invoke(cb);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
            }
          });
    }
  }

  private void notifyProgressListeners() {
    long pos;
    long dur;
    synchronized (progressLock) {
      pos = currentStreamPositionMsLocked();
      dur = streamDurationMs;
    }
    for (ProgressListenerEntry entry : progressListeners) {
      main.execute(() -> invokeProgressListener(entry.listener, pos, dur));
    }
  }

  private static void invokeProgressListener(Object listener, long pos, long dur) {
    try {
      Method m = listener.getClass().getMethod("onProgressUpdated", long.class, long.class);
      m.setAccessible(true);
      m.invoke(listener, pos, dur);
    } catch (ReflectiveOperationException | RuntimeException ignored) {
    }
  }

  private void cancelAllProgressTimers() {
    synchronized (progressLock) {
      cancelAllProgressTimersLocked();
    }
  }

  private void cancelAllProgressTimersLocked() {
    for (ProgressListenerEntry entry : progressListeners) {
      entry.cancel();
    }
  }

  private void rescheduleAllProgressTimersLocked() {
    for (ProgressListenerEntry entry : progressListeners) {
      scheduleProgressEntryLocked(entry);
    }
  }

  private void scheduleProgressEntryLocked(ProgressListenerEntry entry) {
    entry.cancel();
    long gen = entry.generation;
    entry.scheduled =
        scheduler.scheduleDelayed(() -> onProgressTick(entry, gen), entry.intervalMs);
  }

  private void onProgressTick(ProgressListenerEntry entry, long gen) {
    long pos;
    long dur;
    boolean reachedEnd;
    synchronized (progressLock) {
      if (entry.generation != gen
          || !progressListeners.contains(entry)
          || playerState != PLAYER_STATE_PLAYING) {
        return;
      }
      long now = scheduler.nowMs();
      if (playbackAnchorMs >= 0L) {
        long elapsed = Math.max(0L, now - playbackAnchorMs);
        streamPositionMs = clampPosition(streamPositionMs + elapsed);
      }
      playbackAnchorMs = now;
      pos = streamPositionMs;
      dur = streamDurationMs;
      reachedEnd = dur > 0L && pos >= dur;
      if (reachedEnd) {
        playerState = PLAYER_STATE_IDLE;
        idleReason = IDLE_REASON_FINISHED;
        playbackAnchorMs = -1L;
        cancelAllProgressTimersLocked();
      }
    }
    invokeProgressListener(entry.listener, pos, dur);
    if (reachedEnd) {
      notifyMediaCallbacks("onStatusUpdated");
      return;
    }
    synchronized (progressLock) {
      if (entry.generation == gen
          && progressListeners.contains(entry)
          && playerState == PLAYER_STATE_PLAYING) {
        entry.scheduled =
            scheduler.scheduleDelayed(() -> onProgressTick(entry, gen), entry.intervalMs);
      }
    }
  }

  // ---- Reflection & allocation helpers ----

  private static boolean isSameLoader(Object instance, ClassLoader loader) {
    if (instance == null || loader == null) return false;
    return instance.getClass().getClassLoader() == loader;
  }

  private static Object allocateInstance(String className, ClassLoader loader) {
    if (loader == null) return null;
    try {
      Class<?> cls = Class.forName(className, false, loader);
      if (cls.isInterface()) {
        return Proxy.newProxyInstance(loader, new Class<?>[] {cls}, (p, m, a) -> null);
      }
      if (!Modifier.isAbstract(cls.getModifiers())) {
        try {
          Constructor<?> noArg = cls.getDeclaredConstructor();
          noArg.setAccessible(true);
          return noArg.newInstance();
        } catch (NoSuchMethodException | InstantiationException ignored) {
        }
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Unsafe unsafe = (Unsafe) f.get(null);
        return unsafe.allocateInstance(cls);
      }
      return null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Object invokeNoArg(Object target, String methodName) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(methodName);
      m.setAccessible(true);
      return m.invoke(target);
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      return null;
    }
  }

  private static Boolean asBoolean(Object value) {
    return value instanceof Boolean ? (Boolean) value : null;
  }

  private static Long asLong(Object value) {
    return value instanceof Number ? ((Number) value).longValue() : null;
  }

  private static Integer asInt(Object value) {
    return value instanceof Number ? ((Number) value).intValue() : null;
  }

  private static String slugify(String input) {
    String lower = input.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
    lower = lower.replaceAll("^-+|-+$", "");
    return lower.isEmpty() ? "device" : lower;
  }

  // ---- Control command ----

  /**
   * Handles the simulator {@code cast} control command:
   *
   * <ul>
   *   <li>{@code action: "connect"} (optional {@code device} / {@code deviceId} / {@code name})
   *   <li>{@code action: "disconnect"} (optional {@code stopCasting}, default {@code true})
   *   <li>{@code action: "suspend"} (optional {@code reason}) / {@code action: "resume"}
   *   <li>{@code action: "addDevice"} ({@code name}/{@code friendlyName}, optional {@code
   *       deviceId}/{@code id}, {@code modelName}/{@code model})
   *   <li>{@code action: "removeDevice"} ({@code device}/{@code deviceId}/{@code name})
   *   <li>{@code action: "clearDevices"}
   *   <li>{@code action: "play"} / {@code "pause"} / {@code "stop"} / {@code "seek"} ({@code
   *       position}/{@code positionMs})
   *   <li>{@code action: "error"}: the receiver fails to play the media (idle, {@code
   *       IDLE_REASON_ERROR})
   *   <li>{@code action: "volume"} ({@code volume}) / {@code action: "mute"} ({@code mute})
   *   <li>{@code action: "clear"} resets defaults and restores {@code "Living Room TV"}
   *   <li>{@code action: "state"} returns current state snapshot
   * </ul>
   */
  public JSONObject command(JSONObject c) throws JSONException {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
    String action = c.optString("action", "").trim().toLowerCase(Locale.ROOT);
    switch (action) {
      case "clear":
        resetToDefaults();
        return describe();
      case "state":
        return describe();
      case "connect":
        connect(extractDeviceQuery(c), null);
        return describe();
      case "disconnect":
        disconnect(c.optBoolean("stopCasting", true), null);
        return describe();
      case "suspend":
        suspendSession(c.optInt("reason", 0));
        return describe();
      case "resume":
        resumeSession();
        return describe();
      case "adddevice":
      case "add_device":
        addDevice(
            c.has("deviceId") ? c.optString("deviceId", "") : c.optString("id", ""),
            c.has("friendlyName") ? c.optString("friendlyName", "") : c.optString("name", ""),
            c.has("modelName") ? c.optString("modelName", "") : c.optString("model", ""),
            c.optString("deviceVersion", ""));
        return describe();
      case "removedevice":
      case "remove_device":
        removeDevice(extractDeviceQuery(c));
        return describe();
      case "cleardevices":
      case "clear_devices":
        clearDevices();
        return describe();
      case "play":
        if (c.has("durationMs")) streamDurationMs = Math.max(0L, c.getLong("durationMs"));
        if (c.has("duration")) streamDurationMs = Math.max(0L, c.getLong("duration"));
        playMedia(null);
        return describe();
      case "pause":
        pauseMedia(null);
        return describe();
      case "stop":
        stopMedia(null);
        return describe();
      case "error":
        failMedia();
        return describe();
      case "seek":
        long pos = c.has("positionMs") ? c.getLong("positionMs") : c.optLong("position", 0L);
        seekMedia(pos, RESUME_STATE_UNCHANGED, null);
        return describe();
      case "volume":
        if (c.has("volume")) setVolume(c.getDouble("volume"));
        return describe();
      case "receiver":
        configureReceiver(c);
        return describe();
      case "mute":
        setMute(c.optBoolean("mute", true));
        return describe();
      case "":
        // Allow direct property updates without an explicit action.
        if (c.has("volume")) setVolume(c.getDouble("volume"));
        if (c.has("mute")) setMute(c.getBoolean("mute"));
        configureReceiver(c);
        if (c.has("durationMs")) streamDurationMs = Math.max(0L, c.getLong("durationMs"));
        if (c.has("duration")) streamDurationMs = Math.max(0L, c.getLong("duration"));
        if (c.has("positionMs")) {
          seekMedia(c.getLong("positionMs"), RESUME_STATE_UNCHANGED, null);
        } else if (c.has("position")) {
          seekMedia(c.getLong("position"), RESUME_STATE_UNCHANGED, null);
        }
        return describe();
      default:
        throw new IllegalArgumentException("Unknown cast action: " + action);
    }
  }

  /** {@code fetch}, {@code bufferAheadMs} and {@code mainThread}: the receiver and the checks. */
  private void configureReceiver(JSONObject c) throws JSONException {
    if (c.has("fetch")) {
      fetch = c.getBoolean("fetch");
      if (!fetch) cancelReceiver();
    }
    if (c.has("bufferAheadMs")) bufferAheadMs = Math.max(1L, c.getLong("bufferAheadMs"));
    if (c.has("mainThread")) enforceMainThread = c.getBoolean("mainThread");
  }

  private static String extractDeviceQuery(JSONObject c) {
    if (c.has("device")) return c.optString("device", "");
    if (c.has("deviceId")) return c.optString("deviceId", "");
    if (c.has("friendlyName")) return c.optString("friendlyName", "");
    if (c.has("name")) return c.optString("name", "");
    return "";
  }

  private void resetToDefaults() {
    if (connected || connecting) {
      disconnect(true, null);
    }
    synchronized (devices) {
      devices.clear();
      devices.add(defaultDevice());
    }
    volume = 0.5;
    mute = false;
    cancelReceiver();
    lastReceiver = null;
    fetch = false;
    bufferAheadMs = CastReceiver.DEFAULT_BUFFER_AHEAD_MS;
    enforceMainThread = true;
    synchronized (progressLock) {
      currentMediaInfo = null;
      contentId = null;
      mediaTitle = null;
      playerState = PLAYER_STATE_IDLE;
      idleReason = IDLE_REASON_NONE;
      streamPositionMs = 0L;
      streamDurationMs = 0L;
      playbackAnchorMs = -1L;
      cancelAllProgressTimersLocked();
    }
    setCastState(CAST_STATE_NOT_CONNECTED);
    routesChanged();
  }

  public JSONObject describe() throws JSONException {
    JSONArray devicesArr = new JSONArray();
    synchronized (devices) {
      for (VirtualDevice d : devices) {
        devicesArr.put(d.toJson());
      }
    }
    VirtualDevice curDev = activeDevice;
    return new JSONObject()
        .put("castState", castState)
        .put("castStateName", castStateName(castState))
        .put("connected", connected)
        .put("suspended", suspended)
        .put("sessionId", activeSessionId == null ? JSONObject.NULL : activeSessionId)
        .put("activeDevice", curDev == null ? JSONObject.NULL : curDev.toJson())
        .put("devices", devicesArr)
        .put("volume", volume)
        .put("mute", mute)
        .put("playerState", playerState)
        .put("playerStateName", playerStateName(playerState))
        .put("idleReason", idleReasonName(getIdleReason()))
        .put("streamPositionMs", getApproximateStreamPosition())
        .put("streamDurationMs", streamDurationMs)
        .put("contentId", contentId == null ? JSONObject.NULL : contentId)
        .put("mediaTitle", mediaTitle == null ? JSONObject.NULL : mediaTitle)
        .put("discoveryBlocked", discoveryBlocked)
        .put("receiver", describeReceiver());
  }

  private JSONObject describeReceiver() throws JSONException {
    JSONObject o =
        new JSONObject()
            .put("fetch", fetch)
            .put("bufferAheadMs", bufferAheadMs)
            .put("mainThread", enforceMainThread);
    CastReceiver r = lastReceiver;
    if (r != null) o.put("load", r.describe());
    return o;
  }

  private static String castStateName(int state) {
    switch (state) {
      case CAST_STATE_NO_DEVICES_AVAILABLE:
        return "NO_DEVICES_AVAILABLE";
      case CAST_STATE_NOT_CONNECTED:
        return "NOT_CONNECTED";
      case CAST_STATE_CONNECTING:
        return "CONNECTING";
      case CAST_STATE_CONNECTED:
        return "CONNECTED";
      default:
        return "UNKNOWN";
    }
  }

  private static String idleReasonName(int reason) {
    switch (reason) {
      case IDLE_REASON_FINISHED:
        return "FINISHED";
      case IDLE_REASON_CANCELED:
        return "CANCELED";
      case IDLE_REASON_INTERRUPTED:
        return "INTERRUPTED";
      case IDLE_REASON_ERROR:
        return "ERROR";
      default:
        return "NONE";
    }
  }

  private static String playerStateName(int state) {
    switch (state) {
      case PLAYER_STATE_IDLE:
        return "IDLE";
      case PLAYER_STATE_PLAYING:
        return "PLAYING";
      case PLAYER_STATE_PAUSED:
        return "PAUSED";
      case PLAYER_STATE_BUFFERING:
        return "BUFFERING";
      case PLAYER_STATE_LOADING:
        return "LOADING";
      default:
        return "UNKNOWN";
    }
  }
}

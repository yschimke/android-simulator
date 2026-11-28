package ee.schimke.composeai.simulator.play.core;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.Navigator;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONException;
import org.json.JSONObject;
import sun.misc.Unsafe;

/**
 * Stateful simulation engine for Google Play Core In-App Updates ({@code
 * com.google.android.play:app-update}) and In-App Reviews ({@code
 * com.google.android.play:review}).
 *
 * <p>Controlled via the simulator {@code playCore} command.
 */
public final class PlayCore {

  // com.google.android.play.core.install.model.UpdateAvailability constants
  public static final int UPDATE_AVAILABILITY_UNKNOWN = 0;
  public static final int UPDATE_NOT_AVAILABLE = 1;
  public static final int UPDATE_AVAILABLE = 2;
  public static final int DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS = 3;

  // com.google.android.play.core.install.model.AppUpdateType constants
  public static final int APP_UPDATE_TYPE_FLEXIBLE = 0;
  public static final int APP_UPDATE_TYPE_IMMEDIATE = 1;

  // com.google.android.play.core.install.model.InstallStatus constants
  public static final int INSTALL_STATUS_UNKNOWN = 0;
  public static final int INSTALL_STATUS_PENDING = 1;
  public static final int INSTALL_STATUS_DOWNLOADING = 2;
  public static final int INSTALL_STATUS_INSTALLING = 3;
  public static final int INSTALL_STATUS_INSTALLED = 4;
  public static final int INSTALL_STATUS_FAILED = 5;
  public static final int INSTALL_STATUS_CANCELED = 6;
  public static final int INSTALL_STATUS_DOWNLOADED = 11;

  private static volatile PlayCore active;

  private final Application app;
  private final Executor main;
  private volatile Navigator navigator;

  private volatile int updateAvailability = UPDATE_NOT_AVAILABLE;
  private volatile int availableVersionCode = 0;
  private volatile Integer stalenessDays = null;
  private volatile int updatePriority = 0;
  private volatile boolean allowFlexible = true;
  private volatile boolean allowImmediate = true;
  private volatile int installStatus = INSTALL_STATUS_UNKNOWN;
  private volatile long bytesDownloaded = 0L;
  private volatile long totalBytesToDownload = 10_000_000L;
  private volatile String updateFlowOutcome = "ok"; // ok, canceled, error
  private volatile String reviewOutcome = "ok"; // ok, error

  private final AtomicInteger reviewPromptCount = new AtomicInteger();
  private final List<Object> installStateListeners = new CopyOnWriteArrayList<>();

  private PlayCore(Application app, Executor main) {
    this.app = app;
    this.main = main;
  }

  public static PlayCore install(Application app) {
    return install(app, null);
  }

  public static PlayCore install(Application app, Navigator navigator) {
    PlayCore existing = active;
    PlayCore engine;
    if (existing != null && existing.app == app) {
      engine = existing;
    } else {
      Handler handler = new Handler(Looper.getMainLooper());
      engine = new PlayCore(app, handler::post);
      active = engine;
    }
    if (navigator != null) {
      engine.navigator = navigator;
    }
    return engine;
  }

  static PlayCore installForTest(Executor main) {
    PlayCore engine = new PlayCore(null, main);
    active = engine;
    return engine;
  }

  public static PlayCore current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static PlayCore getOrCreate() {
    PlayCore cur = active;
    if (cur != null) return cur;
    PlayCore created = new PlayCore(null, defaultMainExecutor());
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

  // ---- Accessors for ShadowAppUpdateInfo & tests ----

  public int updateAvailability() {
    return updateAvailability;
  }

  public int availableVersionCode() {
    return availableVersionCode;
  }

  public Integer stalenessDays() {
    return stalenessDays;
  }

  public int updatePriority() {
    return updatePriority;
  }

  public int installStatus() {
    return installStatus;
  }

  public long bytesDownloaded() {
    return bytesDownloaded;
  }

  public long totalBytesToDownload() {
    return totalBytesToDownload;
  }

  public boolean isUpdateTypeAllowed(int updateType) {
    if (updateAvailability != UPDATE_AVAILABLE
        && updateAvailability != DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS) {
      return false;
    }
    return updateType == APP_UPDATE_TYPE_IMMEDIATE ? allowImmediate : allowFlexible;
  }

  public int reviewPromptCount() {
    return reviewPromptCount.get();
  }

  // ---- Simulated AppUpdateManager proxy ----

  public Object createAppUpdateManager(ClassLoader loader) {
    try {
      Class<?> iface =
          Class.forName("com.google.android.play.core.appupdate.AppUpdateManager", false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = args == null ? new Object[0] : args;
            switch (name) {
              case "toString":
                return "SimulatedAppUpdateManager";
              case "hashCode":
                return System.identityHashCode(p);
              case "equals":
                return safeArgs.length == 1 && p == safeArgs[0];
              case "getAppUpdateInfo":
                return handleGetAppUpdateInfo(loader);
              case "startUpdateFlowForResult":
                return handleStartUpdateFlowForResult(safeArgs, loader);
              case "startUpdateFlow":
                return handleStartUpdateFlowTask(safeArgs, loader);
              case "completeUpdate":
                return handleCompleteUpdate(loader);
              case "registerListener":
                if (safeArgs.length > 0 && safeArgs[0] != null) {
                  installStateListeners.add(safeArgs[0]);
                }
                return null;
              case "unregisterListener":
                if (safeArgs.length > 0 && safeArgs[0] != null) {
                  installStateListeners.remove(safeArgs[0]);
                }
                return null;
              default:
                return defaultReturn(method.getReturnType(), loader);
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object handleGetAppUpdateInfo(ClassLoader loader) {
    Exception psErr = PlayCoreTasks.playServicesError(loader);
    if (psErr != null) {
      return PlayCoreTasks.deferredFailure(loader, main, psErr);
    }
    Object info = allocateInstance("com.google.android.play.core.appupdate.AppUpdateInfo", loader);
    return PlayCoreTasks.deferredResult(loader, main, info);
  }

  private boolean handleStartUpdateFlowForResult(Object[] args, ClassLoader loader) {
    int updateType = extractUpdateType(args);
    if (!isUpdateTypeAllowed(updateType)) return false;
    Activity activity = null;
    int requestCode = 0;
    for (Object arg : args) {
      if (arg instanceof Activity) activity = (Activity) arg;
      else if (arg instanceof Integer) requestCode = (Integer) arg;
    }
    int resultCode = runUpdateFlow(updateType, loader);
    Navigator nav = this.navigator;
    if (nav != null && activity != null) {
      Activity finalActivity = activity;
      int finalCode = requestCode;
      main.execute(() -> nav.deliverResult(finalActivity, finalCode, resultCode, new Intent()));
    }
    return true;
  }

  private Object handleStartUpdateFlowTask(Object[] args, ClassLoader loader) {
    Exception psErr = PlayCoreTasks.playServicesError(loader);
    if (psErr != null) {
      return PlayCoreTasks.deferredFailure(loader, main, psErr);
    }
    int updateType = extractUpdateType(args);
    int resultCode = runUpdateFlow(updateType, loader);
    return PlayCoreTasks.deferredResult(loader, main, resultCode);
  }

  private int runUpdateFlow(int updateType, ClassLoader loader) {
    switch (updateFlowOutcome) {
      case "canceled":
        installStatus = INSTALL_STATUS_CANCELED;
        notifyInstallState(loader);
        return Activity.RESULT_CANCELED;
      case "error":
        installStatus = INSTALL_STATUS_FAILED;
        notifyInstallState(loader);
        return Activity.RESULT_FIRST_USER;
      default:
        if (updateType == APP_UPDATE_TYPE_FLEXIBLE) {
          installStatus = INSTALL_STATUS_DOWNLOADING;
          bytesDownloaded = totalBytesToDownload / 2;
          notifyInstallState(loader);
          installStatus = INSTALL_STATUS_DOWNLOADED;
          bytesDownloaded = totalBytesToDownload;
          notifyInstallState(loader);
        } else {
          installStatus = INSTALL_STATUS_INSTALLED;
          bytesDownloaded = totalBytesToDownload;
          updateAvailability = UPDATE_NOT_AVAILABLE;
          notifyInstallState(loader);
        }
        return Activity.RESULT_OK;
    }
  }

  private Object handleCompleteUpdate(ClassLoader loader) {
    Exception psErr = PlayCoreTasks.playServicesError(loader);
    if (psErr != null) {
      return PlayCoreTasks.deferredFailure(loader, main, psErr);
    }
    installStatus = INSTALL_STATUS_INSTALLED;
    updateAvailability = UPDATE_NOT_AVAILABLE;
    notifyInstallState(loader);
    return PlayCoreTasks.deferredResult(loader, main, null);
  }

  private void notifyInstallState(ClassLoader loader) {
    if (installStateListeners.isEmpty()) return;
    Object state = createInstallState(loader);
    if (state == null) return;
    for (Object listener : installStateListeners) {
      main.execute(
          () -> {
            for (Method m : listener.getClass().getMethods()) {
              if ("onStateUpdate".equals(m.getName()) && m.getParameterCount() == 1) {
                try {
                  m.setAccessible(true);
                  m.invoke(listener, state);
                  return;
                } catch (ReflectiveOperationException ignored) {
                }
              }
            }
          });
    }
  }

  private Object createInstallState(ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName("com.google.android.play.core.install.InstallState", false, loader);
      String pkg = app != null ? app.getPackageName() : "app";
      for (Method m : cls.getDeclaredMethods()) {
        Class<?>[] p = m.getParameterTypes();
        if (java.lang.reflect.Modifier.isStatic(m.getModifiers())
            && p.length == 5
            && p[0] == int.class
            && p[1] == long.class
            && p[2] == long.class
            && p[3] == int.class
            && p[4] == String.class) {
          m.setAccessible(true);
          return m.invoke(null, installStatus, bytesDownloaded, totalBytesToDownload, 0, pkg);
        }
      }
    } catch (ReflectiveOperationException ignored) {
    }
    return null;
  }

  private static int extractUpdateType(Object[] args) {
    for (Object arg : args) {
      if (arg == null) continue;
      if (arg instanceof Integer) {
        int v = (Integer) arg;
        if (v == APP_UPDATE_TYPE_FLEXIBLE || v == APP_UPDATE_TYPE_IMMEDIATE) return v;
      }
      try {
        Method m = arg.getClass().getMethod("appUpdateType");
        m.setAccessible(true);
        Object val = m.invoke(arg);
        if (val instanceof Number) return ((Number) val).intValue();
      } catch (ReflectiveOperationException | RuntimeException ignored) {
      }
    }
    return APP_UPDATE_TYPE_FLEXIBLE;
  }

  // ---- Simulated ReviewManager proxy ----

  public Object createReviewManager(ClassLoader loader) {
    try {
      Class<?> iface =
          Class.forName("com.google.android.play.core.review.ReviewManager", false, loader);
      if (!iface.isInterface()) return null;
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = args == null ? new Object[0] : args;
            switch (name) {
              case "toString":
                return "SimulatedReviewManager";
              case "hashCode":
                return System.identityHashCode(p);
              case "equals":
                return safeArgs.length == 1 && p == safeArgs[0];
              case "requestReviewFlow":
                return handleRequestReviewFlow(loader);
              case "launchReviewFlow":
                return handleLaunchReviewFlow(loader);
              default:
                return defaultReturn(method.getReturnType(), loader);
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object handleRequestReviewFlow(ClassLoader loader) {
    Exception psErr = PlayCoreTasks.playServicesError(loader);
    if (psErr != null) {
      return PlayCoreTasks.deferredFailure(loader, main, psErr);
    }
    if ("error".equals(reviewOutcome)) {
      return PlayCoreTasks.deferredFailure(
          loader, main, new IllegalStateException("Simulated Play Review error"));
    }
    Object reviewInfo = allocateInstance("com.google.android.play.core.review.ReviewInfo", loader);
    return PlayCoreTasks.deferredResult(loader, main, reviewInfo);
  }

  private Object handleLaunchReviewFlow(ClassLoader loader) {
    Exception psErr = PlayCoreTasks.playServicesError(loader);
    if (psErr != null) {
      return PlayCoreTasks.deferredFailure(loader, main, psErr);
    }
    reviewPromptCount.incrementAndGet();
    return PlayCoreTasks.deferredResult(loader, main, null);
  }

  private static Object allocateInstance(String className, ClassLoader loader) {
    try {
      Class<?> cls = Class.forName(className, false, loader);
      if (cls.isInterface()) {
        return Proxy.newProxyInstance(
            loader, new Class<?>[] {cls}, (p, m, a) -> null);
      }
      try {
        Constructor<?> noArg = cls.getDeclaredConstructor();
        noArg.setAccessible(true);
        return noArg.newInstance();
      } catch (NoSuchMethodException ignored) {
      }
      if (java.lang.reflect.Modifier.isAbstract(cls.getModifiers())) {
        // Abstract ReviewInfo in play:review 2.x has a package-private subclass zza.
        try {
          Class<?> sub = Class.forName(cls.getPackage().getName() + ".zza", false, loader);
          if (cls.isAssignableFrom(sub)) cls = sub;
        } catch (ClassNotFoundException ignored) {
        }
      }
      Field f = Unsafe.class.getDeclaredField("theUnsafe");
      f.setAccessible(true);
      Unsafe unsafe = (Unsafe) f.get(null);
      return unsafe.allocateInstance(cls);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private Object defaultReturn(Class<?> returnType, ClassLoader loader) {
    if ("com.google.android.gms.tasks.Task".equals(returnType.getName())) {
      return PlayCoreTasks.deferredResult(loader, main, null);
    }
    if (returnType == boolean.class) return false;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    return null;
  }

  // ---- Control command ----

  public JSONObject command(JSONObject c) throws JSONException {
    String action = c.optString("action", "");
    if ("clear".equalsIgnoreCase(action)) {
      updateAvailability = UPDATE_NOT_AVAILABLE;
      availableVersionCode = 0;
      stalenessDays = null;
      updatePriority = 0;
      allowFlexible = true;
      allowImmediate = true;
      installStatus = INSTALL_STATUS_UNKNOWN;
      bytesDownloaded = 0L;
      totalBytesToDownload = 10_000_000L;
      updateFlowOutcome = "ok";
      reviewOutcome = "ok";
      reviewPromptCount.set(0);
      return describe();
    }
    if (c.has("updateAvailable")) {
      updateAvailability = c.getBoolean("updateAvailable") ? UPDATE_AVAILABLE : UPDATE_NOT_AVAILABLE;
    }
    if (c.has("updateAvailability")) {
      Object v = c.get("updateAvailability");
      if (v instanceof Number) {
        updateAvailability = ((Number) v).intValue();
      } else if (v instanceof String) {
        switch (((String) v).trim().toLowerCase(Locale.ROOT)) {
          case "available":
            updateAvailability = UPDATE_AVAILABLE;
            break;
          case "in_progress":
            updateAvailability = DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS;
            break;
          default:
            updateAvailability = UPDATE_NOT_AVAILABLE;
            break;
        }
      }
    }
    if (c.has("availableVersionCode")) availableVersionCode = c.getInt("availableVersionCode");
    if (c.has("stalenessDays")) {
      stalenessDays = c.isNull("stalenessDays") ? null : c.getInt("stalenessDays");
    }
    if (c.has("priority")) updatePriority = c.getInt("priority");
    if (c.has("allowFlexible")) allowFlexible = c.getBoolean("allowFlexible");
    if (c.has("allowImmediate")) allowImmediate = c.getBoolean("allowImmediate");
    if (c.has("bytesDownloaded")) bytesDownloaded = c.getLong("bytesDownloaded");
    if (c.has("totalBytesToDownload")) totalBytesToDownload = c.getLong("totalBytesToDownload");
    if (c.has("updateFlowOutcome")) {
      updateFlowOutcome = c.getString("updateFlowOutcome").trim().toLowerCase(Locale.ROOT);
    }
    if (c.has("reviewOutcome")) {
      reviewOutcome = c.getString("reviewOutcome").trim().toLowerCase(Locale.ROOT);
    }
    if (c.has("installStatus")) {
      Object v = c.get("installStatus");
      if (v instanceof Number) {
        installStatus = ((Number) v).intValue();
      } else if (v instanceof String) {
        installStatus = parseInstallStatus((String) v);
      }
      ClassLoader loader = app != null ? app.getClassLoader() : getClass().getClassLoader();
      notifyInstallState(loader);
    }
    return describe();
  }

  private static int parseInstallStatus(String name) {
    switch (name.trim().toLowerCase(Locale.ROOT)) {
      case "pending":
        return INSTALL_STATUS_PENDING;
      case "downloading":
        return INSTALL_STATUS_DOWNLOADING;
      case "downloaded":
        return INSTALL_STATUS_DOWNLOADED;
      case "installing":
        return INSTALL_STATUS_INSTALLING;
      case "installed":
        return INSTALL_STATUS_INSTALLED;
      case "failed":
        return INSTALL_STATUS_FAILED;
      case "canceled":
      case "cancelled":
        return INSTALL_STATUS_CANCELED;
      default:
        return INSTALL_STATUS_UNKNOWN;
    }
  }

  public JSONObject describe() throws JSONException {
    return new JSONObject()
        .put("updateAvailability", updateAvailability)
        .put("availableVersionCode", availableVersionCode)
        .put("stalenessDays", stalenessDays == null ? JSONObject.NULL : stalenessDays)
        .put("priority", updatePriority)
        .put("allowFlexible", allowFlexible)
        .put("allowImmediate", allowImmediate)
        .put("installStatus", installStatus)
        .put("bytesDownloaded", bytesDownloaded)
        .put("totalBytesToDownload", totalBytesToDownload)
        .put("updateFlowOutcome", updateFlowOutcome)
        .put("reviewOutcome", reviewOutcome)
        .put("reviewPromptCount", reviewPromptCount.get());
  }
}

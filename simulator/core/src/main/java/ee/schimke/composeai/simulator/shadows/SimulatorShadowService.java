package ee.schimke.composeai.simulator.shadows;

import android.app.Application;
import android.app.ForegroundServiceStartNotAllowedException;
import android.app.MissingForegroundServiceTypeException;
import android.app.Notification;
import android.app.Service;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.SystemClock;
import ee.schimke.composeai.simulator.Permissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowService;

/**
 * Robolectric's {@code Service} shadow enforcing Android 14–16 foreground service rules:
 *
 * <ul>
 *   <li>API 34+ (targetSdk 34+): manifest {@code android:foregroundServiceType} must be declared
 *       ({@link MissingForegroundServiceTypeException} if absent), runtime types must be a subset
 *       of manifest types, and the corresponding {@code FOREGROUND_SERVICE_*} permissions must be
 *       held (for {@code health} on targetSdk 36+, Health Connect permissions replace {@code
 *       BODY_SENSORS}).
 *   <li>API 35+ (targetSdk 35+): {@code dataSync}, {@code camera}, {@code mediaPlayback}, {@code
 *       phoneCall}, {@code mediaProjection}, and {@code microphone} foreground services cannot be
 *       started from a {@code BOOT_COMPLETED} broadcast receiver ({@link
 *       ForegroundServiceStartNotAllowedException}).
 *   <li>API 35+ (targetSdk 35+): {@code dataSync} and {@code mediaProcessing} foreground services
 *       time out after 6 hours and receive {@link Service#onTimeout(int, int)}.
 *   <li>Tracks active foreground services for background audio focus checks ({@link
 *       SimulatorShadowAudioManager}).
 * </ul>
 *
 * <p>Added to the shadow map by name, by {@link SimulatorSandbox}.
 */
@Implements(Service.class)
public class SimulatorShadowService extends ShadowService {

  /** 6-hour timeout for {@code dataSync} and {@code mediaProcessing} FGS on Android 15+. */
  public static final long DATA_SYNC_TIMEOUT_MS = 6L * 60L * 60L * 1000L;

  private static final int BOOT_RESTRICTED_API_35 =
      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
          | ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
          | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
          | ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
          | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
          | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;

  private static final int TIMED_TYPES_API_35 =
      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
          | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING;

  private static final class ActiveFgs {
    final int type;
    final long startedElapsedMs;
    boolean timedOut;

    ActiveFgs(int type, long startedElapsedMs) {
      this.type = type;
      this.startedElapsedMs = startedElapsedMs;
    }
  }

  private static final Map<Service, ActiveFgs> activeForeground =
      Collections.synchronizedMap(new IdentityHashMap<>());

  private static final ThreadLocal<Integer> bootCompletedDepth =
      ThreadLocal.withInitial(() -> 0);

  @RealObject private Service realService;
  private boolean inThreeArg;

  public static void enterBootCompleted() {
    bootCompletedDepth.set(bootCompletedDepth.get() + 1);
  }

  public static void exitBootCompleted() {
    int depth = bootCompletedDepth.get();
    bootCompletedDepth.set(Math.max(0, depth - 1));
  }

  public static boolean hasActiveForegroundService() {
    synchronized (activeForeground) {
      return !activeForeground.isEmpty();
    }
  }

  public static void clearAll() {
    synchronized (activeForeground) {
      activeForeground.clear();
    }
  }

  /** Fires {@code Service.onTimeout(int, int)} for timed FGS past their 6-hour limit on API 35+. */
  public static void checkTimeouts(long nowElapsedMs) {
    if (Build.VERSION.SDK_INT < 35) return;
    Application app = RuntimeEnvironment.getApplication();
    if (app != null && Permissions.targetSdk(app) < 35) return;
    List<Map.Entry<Service, ActiveFgs>> snapshot;
    synchronized (activeForeground) {
      snapshot = new ArrayList<>(activeForeground.entrySet());
    }
    for (Map.Entry<Service, ActiveFgs> e : snapshot) {
      ActiveFgs fgs = e.getValue();
      if (fgs.timedOut) continue;
      int timed = fgs.type & TIMED_TYPES_API_35;
      if (timed == 0) continue;
      if (nowElapsedMs - fgs.startedElapsedMs >= DATA_SYNC_TIMEOUT_MS) {
        fgs.timedOut = true;
        int timedType =
            (timed & ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING) != 0
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        e.getKey().onTimeout(0, timedType);
      }
    }
  }

  @Implementation
  @Override
  protected void startForeground(int id, Notification notification) throws Exception {
    if (!inThreeArg) {
      int effective = validateStartForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST, false);
      super.startForeground(id, notification);
      recordActive(effective);
      return;
    }
    super.startForeground(id, notification);
  }

  @Implementation(minSdk = Build.VERSION_CODES.Q)
  @Override
  protected void startForeground(int id, Notification notification, int foregroundServiceType)
      throws Exception {
    int effective = validateStartForeground(foregroundServiceType, true);
    inThreeArg = true;
    try {
      super.startForeground(id, notification, effective);
    } finally {
      inThreeArg = false;
    }
    recordActive(effective);
  }

  @Implementation
  @Override
  protected void stopForeground(boolean removeNotification) {
    if (realService != null) activeForeground.remove(realService);
    super.stopForeground(removeNotification);
  }

  @Implementation(minSdk = Build.VERSION_CODES.N)
  @Override
  protected void stopForeground(int flags) {
    if (realService != null) activeForeground.remove(realService);
    super.stopForeground(flags);
  }

  @Implementation
  @Override
  protected void onDestroy() {
    if (realService != null) activeForeground.remove(realService);
    super.onDestroy();
  }

  private void recordActive(int type) {
    if (realService != null) {
      activeForeground.put(realService, new ActiveFgs(type, SystemClock.elapsedRealtime()));
    }
  }

  private int validateStartForeground(int requestedType, boolean hasExplicitType) {
    Application app = RuntimeEnvironment.getApplication();
    int sdk = Build.VERSION.SDK_INT;
    if (app == null || sdk < 34) return requestedType;
    int targetSdk = Permissions.targetSdk(app);
    ServiceInfo info = serviceInfo(app);
    int manifestType = info != null ? info.getForegroundServiceType() : 0;
    int effectiveType =
        !hasExplicitType || requestedType == ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
            ? manifestType
            : requestedType;

    if (targetSdk >= 34) {
      if (info != null && effectiveType == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE) {
        throw new MissingForegroundServiceTypeException(
            "Starting FGS without a type: " + realService.getClass().getName());
      }
      if (hasExplicitType
          && info != null
          && requestedType != ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
          && requestedType != ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
          && (requestedType & ~manifestType) != 0) {
        throw new IllegalArgumentException(
            "Foreground service type 0x"
                + Integer.toHexString(requestedType)
                + " is not declared in manifest types 0x"
                + Integer.toHexString(manifestType));
      }
      if (effectiveType != ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
          && effectiveType != ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST) {
        checkTypePermissions(app, effectiveType, sdk, targetSdk);
      }
    }

    if (bootCompletedDepth.get() > 0 && sdk >= 35 && targetSdk >= 35) {
      if ((effectiveType & BOOT_RESTRICTED_API_35) != 0) {
        throw new ForegroundServiceStartNotAllowedException(
            "Foreground service type 0x"
                + Integer.toHexString(effectiveType)
                + " cannot be started from BOOT_COMPLETED on Android 15+");
      }
    }
    return effectiveType;
  }

  private ServiceInfo serviceInfo(Application app) {
    if (realService == null) return null;
    try {
      return app.getPackageManager()
          .getServiceInfo(new ComponentName(app, realService.getClass()), 0);
    } catch (PackageManager.NameNotFoundException e) {
      return null;
    }
  }

  static void checkTypePermissions(Application app, int types, int sdk, int targetSdk) {
    requireForBit(
        app, types, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, "android.permission.FOREGROUND_SERVICE_CAMERA");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        "android.permission.FOREGROUND_SERVICE_DATA_SYNC");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH,
        "android.permission.FOREGROUND_SERVICE_HEALTH");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
        "android.permission.FOREGROUND_SERVICE_LOCATION");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
        "android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        "android.permission.FOREGROUND_SERVICE_MICROPHONE");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL,
        "android.permission.FOREGROUND_SERVICE_PHONE_CALL");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
        "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        "android.permission.FOREGROUND_SERVICE_SPECIAL_USE");
    requireForBit(
        app,
        types,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
        "android.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED");

    if ((types & ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH) != 0) {
      checkHealthRuntimePermission(app, sdk, targetSdk);
    }
  }

  private static void requireForBit(Application app, int types, int bit, String permission) {
    if ((types & bit) == 0) return;
    if (app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException("Starting FGS with type requires permission " + permission);
    }
  }

  private static void checkHealthRuntimePermission(Application app, int sdk, int targetSdk) {
    if (holds(app, "android.permission.ACTIVITY_RECOGNITION")
        || holds(app, "android.permission.HIGH_SAMPLING_RATE_SENSORS")) {
      return;
    }
    if (sdk >= 36 && targetSdk >= 36) {
      // Android 16 (API 36): BODY_SENSORS no longer satisfies FOREGROUND_SERVICE_TYPE_HEALTH.
      if (holds(app, "android.permission.health.READ_HEART_RATE")
          || holds(app, "android.permission.health.READ_OXYGEN_SATURATION")
          || holds(app, "android.permission.health.READ_SKIN_TEMPERATURE")
          || holds(app, "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND")) {
        return;
      }
      throw new SecurityException(
          "Starting FGS with type health on targetSdk 36+ requires a granular health permission"
              + " (e.g. android.permission.health.READ_HEART_RATE), ACTIVITY_RECOGNITION, or"
              + " HIGH_SAMPLING_RATE_SENSORS");
    }
    if (holds(app, "android.permission.BODY_SENSORS")) return;
    throw new SecurityException(
        "Starting FGS with type health requires BODY_SENSORS, ACTIVITY_RECOGNITION, or"
            + " HIGH_SAMPLING_RATE_SENSORS");
  }

  private static boolean holds(Application app, String permission) {
    return app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }
}

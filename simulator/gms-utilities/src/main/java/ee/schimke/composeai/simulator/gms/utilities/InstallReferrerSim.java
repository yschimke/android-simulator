package ee.schimke.composeai.simulator.gms.utilities;

import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import com.android.installreferrer.api.InstallReferrerClient;
import com.android.installreferrer.api.ReferrerDetails;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Stateful simulation engine for Google Play Install Referrer ({@code
 * com.android.installreferrer.api.InstallReferrerClient}).
 *
 * <p>Controlled via the simulator {@code referrer} command to configure the install referrer
 * string, click/install timestamps, Play Instant flag, and connection response code.
 */
public final class InstallReferrerSim {

  public static final int RESPONSE_SERVICE_DISCONNECTED = -1;
  public static final int RESPONSE_OK = 0;
  public static final int RESPONSE_FEATURE_NOT_SUPPORTED = 1;
  public static final int RESPONSE_SERVICE_UNAVAILABLE = 2;
  public static final int RESPONSE_DEVELOPER_ERROR = 3;
  public static final int RESPONSE_PERMISSION_ERROR = 4;

  static final String DEFAULT_REFERRER = "utm_source=google-play&utm_medium=organic";

  private static volatile InstallReferrerSim active;

  private final Application app;
  private final Executor main;
  private final Map<Object, Context> builderContexts = new WeakHashMap<>();

  private volatile String referrer = DEFAULT_REFERRER;
  private volatile long clickTimestampSeconds = 0L;
  private volatile long installBeginTimestampSeconds = 0L;
  private volatile boolean instantParam = false;
  private volatile int responseCode = RESPONSE_OK;

  private InstallReferrerSim(Application app, Executor main) {
    this.app = app;
    this.main = main;
  }

  public static InstallReferrerSim install(Application app) {
    InstallReferrerSim existing = active;
    if (existing != null && existing.app == app) return existing;
    Handler handler = new Handler(Looper.getMainLooper());
    InstallReferrerSim engine = new InstallReferrerSim(app, handler::post);
    active = engine;
    return engine;
  }

  static InstallReferrerSim installForTest(Executor main) {
    InstallReferrerSim engine = new InstallReferrerSim(null, main);
    active = engine;
    return engine;
  }

  public static InstallReferrerSim current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static InstallReferrerSim getOrCreate() {
    InstallReferrerSim cur = active;
    if (cur != null) return cur;
    InstallReferrerSim created =
        new InstallReferrerSim(null, GmsUtilitiesTasks.defaultMainExecutor());
    active = created;
    return created;
  }

  Executor mainExecutor() {
    return main;
  }

  public void recordBuilderContext(Object builder, Context context) {
    if (builder == null) return;
    synchronized (builderContexts) {
      builderContexts.put(builder, context);
    }
  }

  public Context contextForBuilder(Object builder) {
    if (builder == null) return app;
    synchronized (builderContexts) {
      Context ctx = builderContexts.get(builder);
      return ctx != null ? ctx : app;
    }
  }

  /** Creates a concrete simulated {@link InstallReferrerClient}. */
  public InstallReferrerClient createClient(Context context) {
    return new SimulatedInstallReferrerClient(this, context);
  }

  public String referrer() {
    return referrer;
  }

  public long clickTimestampSeconds() {
    return clickTimestampSeconds;
  }

  public long installBeginTimestampSeconds() {
    return installBeginTimestampSeconds;
  }

  public boolean instantParam() {
    return instantParam;
  }

  public int responseCode() {
    return responseCode;
  }

  int effectiveResponseCode() {
    if (PlayServices.status(0) != PlayServices.SUCCESS) {
      return RESPONSE_SERVICE_UNAVAILABLE;
    }
    return responseCode;
  }

  ReferrerDetails buildReferrerDetails() {
    try {
      Bundle bundle = new Bundle();
      bundle.putString("install_referrer", referrer);
      bundle.putLong("referrer_click_timestamp_seconds", clickTimestampSeconds);
      bundle.putLong("install_begin_timestamp_seconds", installBeginTimestampSeconds);
      bundle.putLong("referrer_click_timestamp_server_seconds", clickTimestampSeconds);
      bundle.putLong("install_begin_timestamp_server_seconds", installBeginTimestampSeconds);
      bundle.putBoolean("google_play_instant", instantParam);
      return new ReferrerDetails(bundle);
    } catch (RuntimeException stubbedAndroidJar) {
      // Plain JVM unit tests run against android.jar where Bundle throws "Stub!".
      try {
        Constructor<ReferrerDetails> testCtor =
            ReferrerDetails.class.getDeclaredConstructor(
                String.class, long.class, long.class, boolean.class);
        testCtor.setAccessible(true);
        return testCtor.newInstance(
            referrer, clickTimestampSeconds, installBeginTimestampSeconds, instantParam);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("Failed to construct ReferrerDetails", e);
      }
    }
  }

  /**
   * Handles the simulator {@code referrer} control command:
   *
   * <ul>
   *   <li>{@code referrer}: string install referrer value
   *   <li>{@code clickTimestampSeconds}: long click timestamp in seconds
   *   <li>{@code installBeginTimestampSeconds}: long install begin timestamp in seconds
   *   <li>{@code instantParam}: boolean Google Play Instant flag
   *   <li>{@code responseCode}: int or named response code ({@code ok}, {@code
   *       feature_not_supported}, {@code service_unavailable}, {@code developer_error}, {@code
   *       service_disconnected}, {@code permission_error})
   *   <li>{@code action: "clear"} or {@code clear: true}: resets to defaults
   * </ul>
   */
  public JSONObject command(JSONObject c) throws JSONException {
    String action = c.optString("action", "");
    if ("clear".equalsIgnoreCase(action) || c.optBoolean("clear", false)) {
      referrer = DEFAULT_REFERRER;
      clickTimestampSeconds = 0L;
      installBeginTimestampSeconds = 0L;
      instantParam = false;
      responseCode = RESPONSE_OK;
      return describe();
    }
    if (c.has("referrer")) referrer = c.getString("referrer");
    if (c.has("clickTimestampSeconds")) {
      clickTimestampSeconds = c.getLong("clickTimestampSeconds");
    }
    if (c.has("installBeginTimestampSeconds")) {
      installBeginTimestampSeconds = c.getLong("installBeginTimestampSeconds");
    }
    if (c.has("instantParam")) instantParam = c.getBoolean("instantParam");
    if (c.has("responseCode")) {
      Object raw = c.get("responseCode");
      if (raw instanceof Number) {
        responseCode = ((Number) raw).intValue();
      } else {
        responseCode = parseResponseCode(String.valueOf(raw));
      }
    }
    return describe();
  }

  private static int parseResponseCode(String value) {
    String normalized = value.trim().toLowerCase(Locale.ROOT);
    switch (normalized) {
      case "ok":
        return RESPONSE_OK;
      case "feature_not_supported":
        return RESPONSE_FEATURE_NOT_SUPPORTED;
      case "service_unavailable":
        return RESPONSE_SERVICE_UNAVAILABLE;
      case "developer_error":
        return RESPONSE_DEVELOPER_ERROR;
      case "service_disconnected":
        return RESPONSE_SERVICE_DISCONNECTED;
      case "permission_error":
        return RESPONSE_PERMISSION_ERROR;
      default:
        try {
          return Integer.parseInt(normalized);
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("Unknown referrer responseCode: " + value);
        }
    }
  }

  public JSONObject describe() throws JSONException {
    return new JSONObject()
        .put("referrer", referrer)
        .put("clickTimestampSeconds", clickTimestampSeconds)
        .put("installBeginTimestampSeconds", installBeginTimestampSeconds)
        .put("instantParam", instantParam)
        .put("responseCode", responseCode);
  }
}

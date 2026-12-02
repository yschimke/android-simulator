package ee.schimke.composeai.simulator.gms.utilities;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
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

  private static final String INSTALL_REFERRER_CLIENT_CLASS =
      "com.android.installreferrer.api.InstallReferrerClient";
  private static final String SIMULATED_CLIENT_CLASS =
      "ee.schimke.composeai.simulator.gms.utilities.SimulatedInstallReferrerClient";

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
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("referrer");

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

  /**
   * Creates a concrete simulated {@code InstallReferrerClient}, or {@code null} when the app does
   * not bundle {@code com.android.installreferrer}.
   */
  public Object createClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : InstallReferrerSim.class.getClassLoader();
    return createClient(context, loader);
  }

  Object createClient(Context context, ClassLoader loader) {
    used = true;
    ClassLoader effectiveLoader =
        loader != null ? loader : InstallReferrerSim.class.getClassLoader();
    try {
      Class.forName(INSTALL_REFERRER_CLIENT_CLASS, false, effectiveLoader);
      Class<?> clientClass = Class.forName(SIMULATED_CLIENT_CLASS, true, effectiveLoader);
      Constructor<?> ctor =
          clientClass.getConstructor(InstallReferrerSim.class, Context.class);
      return ctor.newInstance(this, context);
    } catch (ClassNotFoundException | NoClassDefFoundError e) {
      return null;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Failed to instantiate SimulatedInstallReferrerClient", e);
    }
  }

  /** The app has built an {@code InstallReferrerClient}. */
  private volatile boolean used;

  /** Whether the app has reached the referrer service this session: its panel's "in use". */
  public boolean inUse() {
    return used;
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
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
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

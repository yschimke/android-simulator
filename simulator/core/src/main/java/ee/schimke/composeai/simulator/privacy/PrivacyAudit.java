package ee.schimke.composeai.simulator.privacy;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import ee.schimke.composeai.simulator.LaunchState;
import ee.schimke.composeai.simulator.SimulatorHooks;
import ee.schimke.composeai.simulator.inspect.HttpExchange;
import ee.schimke.composeai.simulator.inspect.HttpInspector;
import ee.schimke.composeai.simulator.net.SocketLog;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAccountManager;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowLocationManager;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowTelephonyManager;

/**
 * Runtime privacy and Data Safety audit engine: seeds marked canary values into the device ({@code
 * --privacy-canaries}), records sensitive API reads with calling stacks, scans HTTP requests,
 * Firebase/Ads SDK calls, written files, logcat lines and inter-app intents for canary egress,
 * attributes every access and egress to an SDK, and tracks pre-consent vs post-consent tracking.
 *
 * <p>Off by default with a single volatile boolean guard so normal simulator runs pay zero cost.
 */
public final class PrivacyAudit {

  /** {@code true} seeds canary data and turns on privacy auditing ({@code --privacy-canaries}). */
  public static final String CANARIES_PROPERTY = "composeai.simulator.privacyCanaries";

  private static final int MAX_RECORDS = 2000;
  private static final long MAX_SCAN_FILE_BYTES = 512 * 1024;

  /** Standard limitations reported in every audit output. */
  public static final List<String> LIMITATIONS =
      List.of(
          "Native code (JNI / C / C++ / NDK) direct syscalls and native HTTP stacks (such as Cronet native) are not observed.",
          "WebView JavaScript execution and WebView-internal network traffic are not observed.",
          "Payloads transformed with custom encryption or non-standard encoding (beyond raw, URL-encoded, Base64, Base64URL, SHA-256, SHA-1, MD5, and gzip) are not matched.",
          "Code paths that were not exercised during this run (for example behind login walls or unvisited screens) are not observed.");

  public record AccessRecord(
      long timestampMs,
      String api,
      String category,
      String dataSafetyCategory,
      String detail,
      SdkAttribution.SdkInfo sdk,
      List<String> stack,
      boolean beforeConsent) {

    public JSONObject toJson() {
      JSONObject obj = new JSONObject();
      try {
        obj.put("timestampMs", timestampMs);
        obj.put("api", api);
        obj.put("category", category);
        obj.put("dataSafetyCategory", dataSafetyCategory);
        if (detail != null && !detail.isEmpty()) obj.put("detail", detail);
        obj.put("sdk", sdk.toJson());
        obj.put("stack", new JSONArray(stack));
        obj.put("beforeConsent", beforeConsent);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      return obj;
    }
  }

  public record EgressRecord(
      long timestampMs,
      String channel,
      String destination,
      String canaryId,
      String dataSafetyCategory,
      String dataType,
      String encoding,
      String excerpt,
      SdkAttribution.SdkInfo sdk,
      List<String> stack,
      boolean beforeConsent) {

    public String summary() {
      String enc = "raw".equals(encoding) ? "" : " (" + encoding + ")";
      return sdk.id()
          + " sent "
          + dataType
          + enc
          + " via "
          + channel
          + " to "
          + destination;
    }

    public JSONObject toJson() {
      JSONObject obj = new JSONObject();
      try {
        obj.put("timestampMs", timestampMs);
        obj.put("channel", channel);
        obj.put("destination", destination);
        obj.put("canaryId", canaryId);
        obj.put("dataSafetyCategory", dataSafetyCategory);
        obj.put("dataType", dataType);
        obj.put("encoding", encoding);
        if (excerpt != null && !excerpt.isEmpty()) obj.put("excerpt", excerpt);
        obj.put("summary", summary());
        obj.put("sdk", sdk.toJson());
        obj.put("stack", new JSONArray(stack));
        obj.put("beforeConsent", beforeConsent);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      return obj;
    }
  }

  public record TrackerCallRecord(
      long timestampMs,
      String channel,
      String destination,
      String detail,
      SdkAttribution.SdkInfo sdk,
      List<String> stack,
      boolean beforeConsent) {

    public JSONObject toJson() {
      JSONObject obj = new JSONObject();
      try {
        obj.put("timestampMs", timestampMs);
        obj.put("channel", channel);
        obj.put("destination", destination);
        if (detail != null && !detail.isEmpty()) obj.put("detail", detail);
        obj.put("sdk", sdk.toJson());
        obj.put("stack", new JSONArray(stack));
        obj.put("beforeConsent", beforeConsent);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      return obj;
    }
  }

  private static volatile boolean active = false;
  private static volatile PrivacyAudit instance;
  private static final ThreadLocal<Boolean> seeding = ThreadLocal.withInitial(() -> false);

  private volatile Application app;
  private volatile String appPackage;
  private volatile Consumer<JSONObject> eventSink;
  private volatile PrivacyCanaries canaries;
  private volatile SdkAttribution attribution = SdkAttribution.defaults();
  private volatile boolean canariesSeeded;
  private volatile boolean consentGranted;
  private volatile String consentLabel;
  private volatile long consentGrantedMs;
  private volatile long consentGrantedNanos;
  private volatile File seededSharedFile;

  private final List<AccessRecord> accesses = new CopyOnWriteArrayList<>();
  private final List<EgressRecord> egress = new CopyOnWriteArrayList<>();
  private final List<TrackerCallRecord> trackerCalls = new CopyOnWriteArrayList<>();
  private final Set<Long> scannedHttpIds = ConcurrentHashMap.newKeySet();
  private final Set<String> seenEgressKeys = ConcurrentHashMap.newKeySet();
  private final Set<String> seenTrackerKeys = ConcurrentHashMap.newKeySet();
  private final Set<Integer> scannedLogIndices = ConcurrentHashMap.newKeySet();
  private boolean httpListenerInstalled;

  private PrivacyAudit() {}

  public static boolean enabled() {
    return active && !Boolean.TRUE.equals(seeding.get());
  }

  public static PrivacyAudit current() {
    return instance;
  }

  /** Resets all global state; for unit tests. */
  public static void reset() {
    active = false;
    instance = null;
    HttpInspector.captureCallerStack(false);
  }

  /**
   * Called before app {@code ContentProvider}s and {@code Application.onCreate()} so canaries and
   * hooks are in place before any SDK initializes.
   */
  public static void installBeforeProviders(Application app) {
    List<JSONObject> stateEntries = LaunchState.take("privacy");
    boolean fromProp = Boolean.getBoolean(CANARIES_PROPERTY);
    boolean fromState = !stateEntries.isEmpty();
    if (!fromProp && !fromState) {
      return;
    }
    PrivacyAudit audit = getOrCreate(app);
    JSONObject merged = new JSONObject();
    for (JSONObject entry : stateEntries) {
      copyInto(entry, merged);
    }
    boolean seed = fromProp || merged.optBoolean("canaries", true);
    audit.enable(seed ? PrivacyCanaries.fromJson(merged) : null);
  }

  /** Attaches the control channel's event sink once {@link Session} is ready. */
  public static void attachEventSink(Application app, Consumer<JSONObject> sink) {
    PrivacyAudit audit = instance;
    if (audit != null) {
      audit.app = app;
      if (app != null) audit.appPackage = app.getPackageName();
      audit.eventSink = sink;
    }
  }

  /** Creates or returns the singleton instance bound to {@code app}. */
  public static synchronized PrivacyAudit getOrCreate(Application app) {
    if (instance == null) {
      instance = new PrivacyAudit();
    }
    if (app != null) {
      instance.app = app;
      instance.appPackage = app.getPackageName();
      String sourceDir =
          app.getApplicationInfo() != null ? app.getApplicationInfo().sourceDir : null;
      if (sourceDir != null && !sourceDir.isEmpty()) {
        File apk = new File(sourceDir);
        if (apk.isFile()) {
          instance.attribution = SdkAttribution.fromApk(apk);
        }
      }
    }
    return instance;
  }

  /** Enables privacy auditing and optionally seeds {@code canarySet} into the device. */
  public void enable(PrivacyCanaries canarySet) {
    active = true;
    if (canarySet != null) {
      this.canaries = canarySet;
    } else if (this.canaries == null) {
      this.canaries = PrivacyCanaries.defaults();
    }
    installHttpListener();
    HttpInspector.captureCallerStack(true);
    HttpInspector.record(true);
    if (canarySet != null && app != null) {
      seedCanaries(app, this.canaries);
    }
  }

  /** Populates the device with all marked canary values. */
  public void seedCanaries(Application application, PrivacyCanaries c) {
    this.canaries = c;
    seeding.set(true);
    try {
      // 1. Android ID
      Settings.Secure.putString(
          application.getContentResolver(), Settings.Secure.ANDROID_ID, c.androidId);

      // 2. AccountManager Google account
      AccountManager am = application.getSystemService(AccountManager.class);
      if (am != null) {
        ShadowAccountManager shadowAm = Shadow.extract(am);
        shadowAm.addAccount(new Account(c.email, "com.google"));
      }

      // 3. TelephonyManager (phone number & IMEI-like IDs)
      TelephonyManager tm = application.getSystemService(TelephonyManager.class);
      if (tm != null) {
        ShadowTelephonyManager shadowTm = Shadow.extract(tm);
        shadowTm.setLine1Number(c.phoneNumber);
        shadowTm.setDeviceId(c.imei);
        shadowTm.setImei(c.imei);
        shadowTm.setSubscriberId("310260000147392");
      }

      // 4. Precise location (LocationManager + GMS FusedLocationProviderClient via hook)
      LocationManager lm = application.getSystemService(LocationManager.class);
      if (lm != null) {
        ShadowLocationManager shadowLm = Shadow.extract(lm);
        shadowLm.setLocationEnabled(true);
        Location fusedFix = null;
        for (String provider :
            new String[] {
              LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, "fused"
            }) {
          shadowLm.setProviderEnabled(provider, true);
          Location fix = new Location(provider);
          fix.setLatitude(c.latitude);
          fix.setLongitude(c.longitude);
          fix.setAccuracy(3.0f);
          fix.setTime(SimulatorHooks.currentTimeMillis());
          fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
          shadowLm.simulateLocation(provider, fix);
          if ("fused".equals(provider)) fusedFix = fix;
        }
        if (fusedFix != null) SimulatorHooks.notifyLocation(fusedFix);
      }

      // 5. Contacts provider
      CanaryContactsProvider contacts = new CanaryContactsProvider(c);
      contacts.onCreate();
      ShadowContentResolver.registerProviderInternal("com.android.contacts", contacts);
      ShadowContentResolver.registerProviderInternal("contacts", contacts);

      // 6. Clipboard text
      ClipboardManager cm = application.getSystemService(ClipboardManager.class);
      if (cm != null) {
        cm.setPrimaryClip(ClipData.newPlainText("canary", c.clipboard));
      }

      // 7. File in shared storage
      try {
        File docsDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
        if (docsDir != null) {
          docsDir.mkdirs();
          File file = new File(docsDir, c.sharedFileName);
          Files.writeString(file.toPath(), c.sharedFileContent, StandardCharsets.UTF_8);
          this.seededSharedFile = file.getCanonicalFile();
        }
      } catch (IOException ignored) {
      }

      // 8. Notify Play services plugins (GmsAuth email/name & GmsAds Advertising ID)
      SimulatorHooks.notifyPrivacyCanaries(c.email, c.name, c.advertisingId);
      canariesSeeded = true;
    } finally {
      seeding.set(false);
    }
  }

  /** Records a read of a sensitive API from a shadow or plugin. */
  public static void recordAccess(
      String api, String category, String dataSafetyCategory, String detail) {
    if (!enabled()) return;
    PrivacyAudit audit = instance;
    if (audit == null) return;
    StackTraceElement[] stack = Thread.currentThread().getStackTrace();
    if (!SdkAttribution.hasAppOrSdkCaller(stack)) return;
    audit.addAccess(api, category, dataSafetyCategory, detail, stack);
  }

  /**
   * Records a telemetry/ads SDK call (such as Firebase Analytics or Google Mobile Ads) whose
   * network transport is shadowed in-process, scanning its payload for canaries and logging a
   * tracker call against its nominal destination host.
   */
  public static void recordSdkTelemetry(
      String sdkPrefix,
      String destinationHost,
      String channel,
      String detail,
      String payloadText) {
    if (!enabled()) return;
    PrivacyAudit audit = instance;
    if (audit == null) return;
    StackTraceElement[] stack = Thread.currentThread().getStackTrace();
    audit.onSdkTelemetry(sdkPrefix, destinationHost, channel, detail, payloadText, stack);
  }

  /** Scans an outgoing inter-app {@link Intent} for canary values. */
  public static void recordIntent(String kind, Intent intent) {
    if (!enabled() || intent == null) return;
    PrivacyAudit audit = instance;
    if (audit == null) return;
    StackTraceElement[] stack = Thread.currentThread().getStackTrace();
    audit.scanIntent(kind, intent, stack);
  }

  void addAccess(
      String api,
      String category,
      String dataSafetyCategory,
      String detail,
      StackTraceElement[] stack) {
    List<String> frames = SdkAttribution.cleanFrames(stack, 16);
    SdkAttribution.SdkInfo sdk = attribution.attributeFrames(frames, appPackage);
    AccessRecord record =
        new AccessRecord(
            System.currentTimeMillis(),
            api,
            category,
            dataSafetyCategory,
            detail,
            sdk,
            frames,
            !consentGranted);
    if (accesses.size() < MAX_RECORDS) accesses.add(record);
    emitEvent("access", record.toJson());
  }

  void onSdkTelemetry(
      String sdkPrefix,
      String destinationHost,
      String channel,
      String detail,
      String payloadText,
      StackTraceElement[] stack) {
    List<String> frames = SdkAttribution.cleanFrames(stack, 16);
    SdkAttribution.SdkInfo sdk =
        attribution.attributeByPrefix(sdkPrefix, sdkPrefix, "analytics");
    addTrackerCall(channel, destinationHost, detail, sdk, frames);
    PrivacyCanaries c = this.canaries;
    if (c != null && payloadText != null && !payloadText.isEmpty()) {
      for (PrivacyCanaries.Match match : c.scanText(payloadText)) {
        addEgress(channel, destinationHost, match, sdk, frames);
      }
    }
  }

  void scanHttpExchange(HttpExchange exchange) {
    if (exchange == null || !scannedHttpIds.add(exchange.id)) return;
    String host = hostOf(exchange.url);
    StackTraceElement[] stack = exchange.callerStack;
    List<String> frames = SdkAttribution.cleanFrames(stack, 16);
    SdkAttribution.SdkInfo sdk = attribution.attributeFrames(frames, appPackage);
    if (sdk.isApp() && host != null) {
      String hostSdk = SdkAttribution.trackerSdkForHost(host);
      if (hostSdk != null) {
        sdk = attribution.attributeByPrefix(hostSdk, hostSdk, "analytics");
      }
    }
    if (host != null && SdkAttribution.isTrackerHost(host)) {
      addTrackerCall("http", host, exchange.method + " " + exchange.url, sdk, frames);
    }
    PrivacyCanaries c = this.canaries;
    if (c == null) return;
    String dest = host != null ? host : exchange.url;
    // URL
    for (PrivacyCanaries.Match m : c.scanText(exchange.url)) {
      addEgress("http", dest, m, sdk, frames);
    }
    // Headers
    String contentEncoding = null;
    for (HttpExchange.Header h : exchange.requestHeaders) {
      if ("content-encoding".equalsIgnoreCase(h.name())) contentEncoding = h.value();
      for (PrivacyCanaries.Match m : c.scanText(h.name() + ": " + h.value())) {
        addEgress("http", dest, m, sdk, frames);
      }
    }
    // Body
    if (exchange.requestBody != null && exchange.requestBody.length > 0) {
      for (PrivacyCanaries.Match m : c.scanBytes(exchange.requestBody, contentEncoding)) {
        addEgress("http", dest, m, sdk, frames);
      }
    }
  }

  void scanIntent(String kind, Intent intent, StackTraceElement[] stack) {
    PrivacyCanaries c = this.canaries;
    if (c == null) return;
    // Skip intra-app intents when explicitly targeting our own package.
    String targetPkg =
        intent.getComponent() != null
            ? intent.getComponent().getPackageName()
            : intent.getPackage();
    if (targetPkg != null && targetPkg.equals(appPackage)) return;

    String destination =
        targetPkg != null
            ? targetPkg
            : (intent.getAction() != null ? intent.getAction() : "implicit-intent");
    StringBuilder payload = new StringBuilder();
    if (intent.getAction() != null) payload.append(intent.getAction()).append(' ');
    if (intent.getDataString() != null) payload.append(intent.getDataString()).append(' ');
    Bundle extras = intent.getExtras();
    if (extras != null) {
      for (String key : extras.keySet()) {
        Object val = extras.get(key);
        if (val != null) payload.append(key).append('=').append(val).append(' ');
      }
    }
    List<PrivacyCanaries.Match> matches = c.scanText(payload.toString());
    if (matches.isEmpty()) return;
    List<String> frames = SdkAttribution.cleanFrames(stack, 16);
    SdkAttribution.SdkInfo sdk = attribution.attributeFrames(frames, appPackage);
    for (PrivacyCanaries.Match m : matches) {
      addEgress("intent:" + kind, destination, m, sdk, frames);
    }
  }

  /** Scans all captured logcat entries for canary values. */
  public void scanLogs() {
    PrivacyCanaries c = this.canaries;
    if (c == null) return;
    List<ShadowLog.LogItem> logs = ShadowLog.getLogs();
    SdkAttribution.SdkInfo appSdk =
        attribution.attributeFrames(Collections.emptyList(), appPackage);
    for (int i = 0; i < logs.size(); i++) {
      if (!scannedLogIndices.add(i)) continue;
      ShadowLog.LogItem item = logs.get(i);
      String line = (item.tag != null ? item.tag + ": " : "") + (item.msg != null ? item.msg : "");
      for (PrivacyCanaries.Match m : c.scanText(line)) {
        addEgress(
            "log",
            "logcat/" + (item.tag != null ? item.tag : "unknown"),
            m,
            appSdk,
            Collections.emptyList());
      }
    }
  }

  /** Scans files written inside the app's data directories for canary values. */
  public void scanFiles() {
    PrivacyCanaries c = this.canaries;
    Application application = this.app;
    if (c == null || application == null) return;
    List<File> roots = new ArrayList<>();
    if (application.getDataDir() != null) roots.add(application.getDataDir());
    if (application.getExternalFilesDir(null) != null) {
      roots.add(application.getExternalFilesDir(null));
    }
    SdkAttribution.SdkInfo appSdk =
        attribution.attributeFrames(Collections.emptyList(), appPackage);
    for (File root : roots) {
      scanDir(root, c, appSdk);
    }
  }

  private void scanDir(File dir, PrivacyCanaries c, SdkAttribution.SdkInfo appSdk) {
    if (dir == null || !dir.isDirectory()) return;
    File[] children = dir.listFiles();
    if (children == null) return;
    for (File child : children) {
      if (child.isDirectory()) {
        // Skip native library directory and code_cache
        String name = child.getName();
        if ("lib".equals(name) || "code_cache".equals(name)) continue;
        scanDir(child, c, appSdk);
      } else if (child.isFile() && child.length() > 0 && child.length() <= MAX_SCAN_FILE_BYTES) {
        try {
          if (seededSharedFile != null && child.getCanonicalFile().equals(seededSharedFile)) {
            continue;
          }
          byte[] bytes = Files.readAllBytes(child.toPath());
          for (PrivacyCanaries.Match m : c.scanBytes(bytes, null)) {
            addEgress("file", child.getPath(), m, appSdk, Collections.emptyList());
          }
        } catch (IOException ignored) {
        }
      }
    }
  }

  /** Scans raw socket connections in {@link SocketLog} for known tracker hosts. */
  public void scanSockets() {
    for (SocketLog.Event event : SocketLog.events()) {
      if (event.kind() != SocketLog.Kind.CONNECT_START
          && event.kind() != SocketLog.Kind.CONNECTED) {
        continue;
      }
      String host = event.host();
      if (host != null && SdkAttribution.isTrackerHost(host)) {
        String sdkId = SdkAttribution.trackerSdkForHost(host);
        SdkAttribution.SdkInfo sdk = attribution.attributeByPrefix(sdkId, sdkId, "analytics");
        boolean beforeConsent = !consentGranted || event.nanos() <= consentGrantedNanos;
        addTrackerCall(
            "socket", host, "TCP connect to " + host, sdk, Collections.emptyList(), beforeConsent);
      }
    }
  }

  /** Marks user consent as granted (e.g. after tapping an "Accept" button). */
  public void markConsentGranted(String label) {
    this.consentGrantedNanos = ee.schimke.composeai.simulator.net.HostClock.nanos();
    this.consentGrantedMs = System.currentTimeMillis();
    this.consentLabel = label;
    this.consentGranted = true;
  }

  /** Returns all pre-consent violations (canary egress or tracker calls before consent). */
  public List<JSONObject> preConsentViolations(
      Set<String> allowHosts, Set<String> extraTrackerHosts) {
    List<JSONObject> out = new ArrayList<>();
    for (EgressRecord hit : egress) {
      if (!hit.beforeConsent()) continue;
      if (hit.channel().startsWith("file") || hit.channel().equals("log")) continue;
      if (isAllowedHost(hit.destination(), allowHosts)) continue;
      JSONObject v = hit.toJson();
      try {
        v.put("violationType", "canary_egress");
      } catch (JSONException ignored) {
      }
      out.add(v);
    }
    for (TrackerCallRecord call : trackerCalls) {
      if (!call.beforeConsent()) continue;
      if (isAllowedHost(call.destination(), allowHosts)) continue;
      JSONObject v = call.toJson();
      try {
        v.put("violationType", "tracker_call");
      } catch (JSONException ignored) {
      }
      out.add(v);
    }
    if (extraTrackerHosts != null && !extraTrackerHosts.isEmpty()) {
      for (HttpExchange ex : HttpInspector.exchanges()) {
        if (consentGranted && ex.startedMillis > consentGrantedMs) continue;
        String host = hostOf(ex.url);
        if (host == null || isAllowedHost(host, allowHosts)) continue;
        if (!SdkAttribution.isTrackerHost(host) && matchesHostSet(host, extraTrackerHosts)) {
          JSONObject v = new JSONObject();
          try {
            v.put("violationType", "tracker_call");
            v.put("channel", "http");
            v.put("destination", host);
            v.put("detail", ex.method + " " + ex.url);
            v.put("beforeConsent", true);
          } catch (JSONException ignored) {
          }
          out.add(v);
        }
      }
    }
    return out;
  }

  /** Handles the {@code privacy} control-channel command. */
  public JSONObject command(JSONObject c) throws JSONException {
    if (c.optBoolean("clear", false)) {
      accesses.clear();
      egress.clear();
      trackerCalls.clear();
      scannedHttpIds.clear();
      seenEgressKeys.clear();
      seenTrackerKeys.clear();
      scannedLogIndices.clear();
      consentGranted = false;
      consentLabel = null;
      consentGrantedMs = 0;
      consentGrantedNanos = 0;
    }
    if (c.has("canaries")) {
      Object val = c.get("canaries");
      if (Boolean.TRUE.equals(val)) {
        enable(PrivacyCanaries.defaults());
      } else if (val instanceof JSONObject obj) {
        enable(PrivacyCanaries.fromJson(obj));
      } else if (Boolean.FALSE.equals(val)) {
        active = false;
        HttpInspector.captureCallerStack(false);
      }
    }
    if (c.optBoolean("consentGranted", false)) {
      markConsentGranted(c.optString("consentLabel", null));
    }
    if (c.optBoolean("scan", false)) {
      // Catch any HTTP exchanges that arrived before or during scan.
      for (HttpExchange ex : HttpInspector.exchanges()) scanHttpExchange(ex);
      scanLogs();
      scanFiles();
      scanSockets();
    }
    Set<String> allowHosts = stringSet(c.optJSONArray("allowHosts"));
    Set<String> extraTrackerHosts = stringSet(c.optJSONArray("extraTrackerHosts"));
    return snapshot(allowHosts, extraTrackerHosts);
  }

  public JSONObject snapshot(Set<String> allowHosts, Set<String> extraTrackerHosts) {
    JSONObject out = new JSONObject();
    try {
      out.put("enabled", active);
      out.put("canariesSeeded", canariesSeeded);
      if (appPackage != null) out.put("package", appPackage);
      if (canaries != null) out.put("canaries", canaries.toJson());
      out.put("consentGranted", consentGranted);
      if (consentLabel != null) out.put("consentLabel", consentLabel);

      JSONArray accessArr = new JSONArray();
      for (AccessRecord a : accesses) accessArr.put(a.toJson());
      out.put("accesses", accessArr);

      JSONArray egressArr = new JSONArray();
      for (EgressRecord e : egress) egressArr.put(e.toJson());
      out.put("egress", egressArr);

      JSONArray trackerArr = new JSONArray();
      for (TrackerCallRecord t : trackerCalls) trackerArr.put(t.toJson());
      out.put("trackerCalls", trackerArr);

      JSONArray violationsArr = new JSONArray();
      for (JSONObject v : preConsentViolations(allowHosts, extraTrackerHosts)) {
        violationsArr.put(v);
      }
      out.put("preConsentViolations", violationsArr);

      JSONArray apkLibs = new JSONArray();
      for (SdkAttribution.ApkLibrary lib : attribution.apkLibraries()) {
        apkLibs.put(lib.toJson());
      }
      out.put("apkLibraries", apkLibs);
      out.put("limitations", new JSONArray(LIMITATIONS));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  public List<AccessRecord> accesses() {
    return Collections.unmodifiableList(new ArrayList<>(accesses));
  }

  public List<EgressRecord> egress() {
    return Collections.unmodifiableList(new ArrayList<>(egress));
  }

  public List<TrackerCallRecord> trackerCalls() {
    return Collections.unmodifiableList(new ArrayList<>(trackerCalls));
  }

  private void installHttpListener() {
    if (httpListenerInstalled) return;
    httpListenerInstalled = true;
    HttpInspector.addListener(
        exchange -> {
          if (active && exchange != null) {
            scanHttpExchange(exchange);
          }
        });
  }

  private void addEgress(
      String channel,
      String destination,
      PrivacyCanaries.Match match,
      SdkAttribution.SdkInfo sdk,
      List<String> frames) {
    String key =
        channel + "|" + destination + "|" + match.canary().id() + "|" + match.encoding() + "|" + sdk.id();
    if (!seenEgressKeys.add(key)) return;
    EgressRecord record =
        new EgressRecord(
            System.currentTimeMillis(),
            channel,
            destination,
            match.canary().id(),
            match.canary().dataSafetyCategory(),
            match.canary().dataType(),
            match.encoding(),
            match.excerpt(),
            sdk,
            frames,
            !consentGranted);
    if (egress.size() < MAX_RECORDS) egress.add(record);
    emitEvent("egress", record.toJson());
  }

  private void addTrackerCall(
      String channel,
      String destination,
      String detail,
      SdkAttribution.SdkInfo sdk,
      List<String> frames) {
    addTrackerCall(channel, destination, detail, sdk, frames, !consentGranted);
  }

  private void addTrackerCall(
      String channel,
      String destination,
      String detail,
      SdkAttribution.SdkInfo sdk,
      List<String> frames,
      boolean beforeConsent) {
    String key = channel + "|" + destination + "|" + sdk.id() + "|" + beforeConsent;
    if (!seenTrackerKeys.add(key)) return;
    TrackerCallRecord record =
        new TrackerCallRecord(
            System.currentTimeMillis(),
            channel,
            destination,
            detail,
            sdk,
            frames,
            beforeConsent);
    if (trackerCalls.size() < MAX_RECORDS) trackerCalls.add(record);
    emitEvent("tracker", record.toJson());
  }

  private void emitEvent(String kind, JSONObject payload) {
    Consumer<JSONObject> sink = this.eventSink;
    if (sink == null) return;
    try {
      JSONObject copy = new JSONObject(payload.toString());
      copy.put("kind", kind);
      sink.accept(copy);
    } catch (JSONException ignored) {
    }
  }

  private static String hostOf(String url) {
    if (url == null || url.isEmpty()) return null;
    try {
      return URI.create(url).getHost();
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static boolean isAllowedHost(String host, Set<String> allowHosts) {
    if (host == null || allowHosts == null || allowHosts.isEmpty()) return false;
    return matchesHostSet(host, allowHosts);
  }

  private static boolean matchesHostSet(String host, Set<String> hosts) {
    String lower = host.toLowerCase(Locale.ROOT);
    for (String h : hosts) {
      String norm = h.toLowerCase(Locale.ROOT);
      if (lower.equals(norm) || lower.endsWith("." + norm)) return true;
    }
    return false;
  }

  private static Set<String> stringSet(JSONArray array) {
    if (array == null || array.length() == 0) return Collections.emptySet();
    Set<String> out = new LinkedHashSet<>();
    for (int i = 0; i < array.length(); i++) {
      String s = array.optString(i, "");
      if (!s.isEmpty()) out.add(s);
    }
    return out;
  }

  private static void copyInto(JSONObject from, JSONObject to) {
    var keys = from.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      try {
        to.put(key, from.get(key));
      } catch (JSONException ignored) {
      }
    }
  }
}

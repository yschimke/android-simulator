package ee.schimke.composeai.simulator.privacy;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Maps stack frames and network hosts to SDKs using a built-in package-prefix table enriched with
 * Maven coordinates found in the APK ({@code META-INF/*.version}, {@code META-INF/*.kotlin_module},
 * {@code META-INF/maven/.../pom.properties}, and {@code firebase-*.properties}).
 */
public final class SdkAttribution {

  /** Attributed SDK or first-party app identity. */
  public record SdkInfo(
      String id,
      String name,
      String packagePrefix,
      String mavenCoordinate,
      String version,
      String role,
      boolean isApp) {

    public JSONObject toJson() {
      JSONObject obj = new JSONObject();
      try {
        obj.put("id", id);
        obj.put("name", name);
        obj.put("packagePrefix", packagePrefix);
        if (mavenCoordinate != null) obj.put("mavenCoordinate", mavenCoordinate);
        if (version != null) obj.put("version", version);
        if (role != null) obj.put("role", role);
        obj.put("isApp", isApp);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      return obj;
    }

    public String displayLabel() {
      if (version != null && mavenCoordinate != null) {
        return id + " (" + mavenCoordinate + ":" + version + ")";
      }
      if (mavenCoordinate != null) {
        return id + " (" + mavenCoordinate + ")";
      }
      return id;
    }
  }

  /** One Maven artifact discovered from an APK's {@code META-INF/} metadata. */
  public record ApkLibrary(
      String groupId, String artifactId, String version, String source, String inferredPrefix) {

    public String coordinate() {
      return groupId != null && !groupId.isEmpty() ? groupId + ":" + artifactId : artifactId;
    }

    public JSONObject toJson() {
      JSONObject obj = new JSONObject();
      try {
        if (groupId != null) obj.put("groupId", groupId);
        obj.put("artifactId", artifactId);
        if (version != null) obj.put("version", version);
        obj.put("coordinate", coordinate());
        obj.put("source", source);
        if (inferredPrefix != null) obj.put("packagePrefix", inferredPrefix);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      return obj;
    }
  }

  private record PrefixRule(
      String prefix, String id, String name, String mavenCoordinate, String role) {}

  private static final List<PrefixRule> BUILTIN_RULES = buildBuiltinRules();

  private static final List<String> IGNORED_FRAME_PREFIXES =
      List.of(
          "java.",
          "javax.",
          "jdk.",
          "sun.",
          "dalvik.",
          "libcore.",
          "android.",
          "com.android.internal.",
          "androidx.test.",
          "kotlin.",
          "kotlinx.coroutines.",
          "org.robolectric.",
          "ee.schimke.composeai.simulator.",
          "okhttp3.",
          "okio.",
          "retrofit2.",
          "org.chromium.",
          "com.google.common.util.concurrent.");

  /** Known analytics, advertising, attribution and crash-reporting tracker host suffixes. */
  private static final Map<String, String> TRACKER_HOSTS = buildTrackerHosts();

  private final List<PrefixRule> rules;
  private final Map<String, String> versionsByCoordinate;
  private final List<ApkLibrary> apkLibraries;

  public SdkAttribution(List<ApkLibrary> apkLibraries) {
    this.apkLibraries =
        apkLibraries == null ? Collections.emptyList() : Collections.unmodifiableList(apkLibraries);
    Map<String, String> versions = new LinkedHashMap<>();
    List<PrefixRule> combined = new ArrayList<>(BUILTIN_RULES);
    Set<String> existingPrefixes = new LinkedHashSet<>();
    for (PrefixRule rule : BUILTIN_RULES) existingPrefixes.add(rule.prefix());

    for (ApkLibrary lib : this.apkLibraries) {
      if (lib.version() != null && !lib.version().isEmpty()) {
        versions.put(lib.coordinate(), lib.version());
        if (lib.artifactId() != null) versions.putIfAbsent(lib.artifactId(), lib.version());
      }
      if (lib.inferredPrefix() != null
          && !lib.inferredPrefix().isEmpty()
          && existingPrefixes.add(lib.inferredPrefix())) {
        combined.add(
            new PrefixRule(
                lib.inferredPrefix(),
                lib.inferredPrefix(),
                lib.artifactId(),
                lib.coordinate(),
                "library"));
      }
    }
    combined.sort(Comparator.comparingInt((PrefixRule r) -> r.prefix().length()).reversed());
    this.rules = Collections.unmodifiableList(combined);
    this.versionsByCoordinate = Collections.unmodifiableMap(versions);
  }

  public static SdkAttribution defaults() {
    return new SdkAttribution(Collections.emptyList());
  }

  public List<ApkLibrary> apkLibraries() {
    return apkLibraries;
  }

  /**
   * Scans an APK (or JAR) for Maven coordinate metadata: {@code META-INF/*.version}, {@code
   * META-INF/*.kotlin_module}, {@code META-INF/maven/.../pom.properties}, and {@code
   * firebase-*.properties}.
   */
  public static SdkAttribution fromApk(File apk) {
    if (apk == null || !apk.isFile()) return defaults();
    return new SdkAttribution(indexApk(apk));
  }

  public static List<ApkLibrary> indexApk(File apk) {
    if (apk == null || !apk.isFile()) return Collections.emptyList();
    Map<String, ApkLibrary> found = new LinkedHashMap<>();
    try (ZipFile zip = new ZipFile(apk)) {
      Enumeration<? extends ZipEntry> entries = zip.entries();
      while (entries.hasMoreElements()) {
        ZipEntry entry = entries.nextElement();
        if (entry.isDirectory()) continue;
        String name = entry.getName();
        if (name.startsWith("META-INF/") && name.endsWith(".version") && name.indexOf('/', 9) < 0) {
          String base = name.substring(9, name.length() - ".version".length());
          int sep = base.indexOf('_');
          String group = sep > 0 ? base.substring(0, sep) : null;
          String artifact = sep > 0 ? base.substring(sep + 1) : base;
          String version = readFirstLine(zip, entry);
          String key = group != null ? group + ":" + artifact : artifact;
          found.put(
              key,
              new ApkLibrary(group, artifact, version, name, inferPrefix(group, artifact)));
        } else if (name.startsWith("META-INF/maven/") && name.endsWith("/pom.properties")) {
          Properties props = readProperties(zip, entry);
          String group = props.getProperty("groupId");
          String artifact = props.getProperty("artifactId");
          String version = props.getProperty("version");
          if (artifact != null && !artifact.isEmpty()) {
            String key = group != null ? group + ":" + artifact : artifact;
            found.put(
                key,
                new ApkLibrary(group, artifact, version, name, inferPrefix(group, artifact)));
          }
        } else if (name.startsWith("META-INF/")
            && name.endsWith(".kotlin_module")
            && name.indexOf('/', 9) < 0) {
          String base = name.substring(9, name.length() - ".kotlin_module".length());
          String artifact = base.replaceFirst("_(release|debug)$", "");
          found.putIfAbsent(
              artifact, new ApkLibrary(null, artifact, null, name, inferPrefix(null, artifact)));
        } else if (name.indexOf('/') < 0
            && name.startsWith("firebase-")
            && name.endsWith(".properties")) {
          Properties props = readProperties(zip, entry);
          String artifact = name.substring(0, name.length() - ".properties".length());
          String version = props.getProperty("version");
          String group = "com.google.firebase";
          String key = group + ":" + artifact;
          found.put(
              key,
              new ApkLibrary(group, artifact, version, name, inferPrefix(group, artifact)));
        }
      }
    } catch (IOException ignored) {
      return Collections.emptyList();
    }
    return new ArrayList<>(found.values());
  }

  /** Attributes a live stack trace to the responsible SDK or first-party app. */
  public SdkInfo attribute(StackTraceElement[] stack, String appPackage) {
    List<String> frames = cleanFrames(stack, 16);
    return attributeFrames(frames, appPackage);
  }

  /** Attributes a list of {@code class.method(file:line)} frame strings. */
  public SdkInfo attributeFrames(List<String> frames, String appPackage) {
    SdkInfo appMatch = null;
    String firstUnknownPackage = null;
    for (String frame : frames) {
      String className = classNameOf(frame);
      if (className == null || isIgnoredFrame(className)) continue;
      PrefixRule rule = matchRule(className);
      if (rule != null) {
        return toSdkInfo(rule);
      }
      if (appPackage != null && !appPackage.isEmpty() && className.startsWith(appPackage + ".")) {
        if (appMatch == null) {
          appMatch = new SdkInfo(appPackage, "App (" + appPackage + ")", appPackage, null, null, "app", true);
        }
      } else if (firstUnknownPackage == null) {
        firstUnknownPackage = packagePrefix3(className);
      }
    }
    if (appMatch != null) return appMatch;
    if (firstUnknownPackage != null) {
      return new SdkInfo(
          firstUnknownPackage, firstUnknownPackage, firstUnknownPackage, null, null, "third_party", false);
    }
    String fallback = appPackage != null && !appPackage.isEmpty() ? appPackage : "unknown";
    return new SdkInfo(fallback, "App (" + fallback + ")", fallback, null, null, "app", true);
  }

  /** Attributes an explicit SDK package prefix (e.g. from a shadowed SDK entry point). */
  public SdkInfo attributeByPrefix(String packagePrefix, String fallbackName, String fallbackRole) {
    if (packagePrefix != null && !packagePrefix.isEmpty()) {
      PrefixRule rule = matchRule(packagePrefix + ".X");
      if (rule != null) return toSdkInfo(rule);
    }
    String id = packagePrefix != null && !packagePrefix.isEmpty() ? packagePrefix : "unknown";
    return new SdkInfo(
        id,
        fallbackName != null ? fallbackName : id,
        id,
        null,
        null,
        fallbackRole != null ? fallbackRole : "sdk",
        false);
  }

  /** Filters a stack trace to relevant non-framework frames (up to {@code maxFrames}). */
  public static List<String> cleanFrames(StackTraceElement[] stack, int maxFrames) {
    if (stack == null || stack.length == 0) return Collections.emptyList();
    List<String> out = new ArrayList<>();
    for (StackTraceElement el : stack) {
      String cls = el.getClassName();
      if (isIgnoredFrame(cls)) continue;
      String loc =
          el.getFileName() != null && el.getLineNumber() >= 0
              ? "(" + el.getFileName() + ":" + el.getLineNumber() + ")"
              : "";
      out.add(cls + "." + el.getMethodName() + loc);
      if (out.size() >= maxFrames) break;
    }
    return out;
  }

  /**
   * Returns true if {@code stack} contains at least one app or third-party SDK frame (as opposed to
   * a call originating purely from the simulator or Robolectric internals).
   */
  public static boolean hasAppOrSdkCaller(StackTraceElement[] stack) {
    if (stack == null) return false;
    for (StackTraceElement el : stack) {
      if (!isIgnoredFrame(el.getClassName())) return true;
    }
    return false;
  }

  /** Returns true if {@code host} matches a known analytics, advertising, or tracker domain. */
  public static boolean isTrackerHost(String host) {
    return trackerSdkForHost(host) != null;
  }

  /** Returns the tracker SDK id for {@code host}, or null if {@code host} is not a known tracker. */
  public static String trackerSdkForHost(String host) {
    if (host == null || host.isEmpty()) return null;
    String lower = host.toLowerCase(Locale.ROOT);
    for (Map.Entry<String, String> entry : TRACKER_HOSTS.entrySet()) {
      String suffix = entry.getKey();
      if (lower.equals(suffix) || lower.endsWith("." + suffix)) {
        return entry.getValue();
      }
    }
    return null;
  }

  public static Set<String> knownTrackerHosts() {
    return Collections.unmodifiableSet(TRACKER_HOSTS.keySet());
  }

  private SdkInfo toSdkInfo(PrefixRule rule) {
    String version =
        rule.mavenCoordinate() != null ? versionsByCoordinate.get(rule.mavenCoordinate()) : null;
    return new SdkInfo(
        rule.id(),
        rule.name(),
        rule.prefix(),
        rule.mavenCoordinate(),
        version,
        rule.role(),
        false);
  }

  private PrefixRule matchRule(String className) {
    for (PrefixRule rule : rules) {
      if (className.startsWith(rule.prefix() + ".") || className.equals(rule.prefix())) {
        return rule;
      }
    }
    return null;
  }

  private static boolean isIgnoredFrame(String className) {
    for (String prefix : IGNORED_FRAME_PREFIXES) {
      if (className.startsWith(prefix)) return true;
    }
    return false;
  }

  private static String classNameOf(String frame) {
    if (frame == null || frame.isEmpty()) return null;
    int paren = frame.indexOf('(');
    String beforeParen = paren >= 0 ? frame.substring(0, paren) : frame;
    int lastDot = beforeParen.lastIndexOf('.');
    return lastDot > 0 ? beforeParen.substring(0, lastDot) : beforeParen;
  }

  private static String packagePrefix3(String className) {
    int lastDot = className.lastIndexOf('.');
    if (lastDot < 0) return className;
    String pkg = className.substring(0, lastDot);
    String[] parts = pkg.split("\\.");
    if (parts.length <= 3) return pkg;
    return parts[0] + "." + parts[1] + "." + parts[2];
  }

  private static String inferPrefix(String group, String artifact) {
    if (group == null || group.isEmpty()) return null;
    if (group.startsWith("androidx.") || group.startsWith("org.jetbrains.")) return null;
    if ("com.google.firebase".equals(group) && artifact != null && artifact.startsWith("firebase-")) {
      String sub = artifact.substring("firebase-".length()).replace('-', '.');
      return "com.google.firebase." + sub;
    }
    return group;
  }

  private static String readFirstLine(ZipFile zip, ZipEntry entry) {
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
      String line = reader.readLine();
      return line == null ? null : line.trim();
    } catch (IOException e) {
      return null;
    }
  }

  private static Properties readProperties(ZipFile zip, ZipEntry entry) {
    Properties props = new Properties();
    try (var in = zip.getInputStream(entry)) {
      props.load(in);
    } catch (IOException ignored) {
    }
    return props;
  }

  private static List<PrefixRule> buildBuiltinRules() {
    List<PrefixRule> r = new ArrayList<>();
    r.add(
        new PrefixRule(
            "com.google.firebase.analytics",
            "com.google.firebase.analytics",
            "Firebase Analytics",
            "com.google.firebase:firebase-analytics",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.google.firebase.crashlytics",
            "com.google.firebase.crashlytics",
            "Firebase Crashlytics",
            "com.google.firebase:firebase-crashlytics",
            "crash_reporting"));
    r.add(
        new PrefixRule(
            "com.google.firebase.messaging",
            "com.google.firebase.messaging",
            "Firebase Cloud Messaging",
            "com.google.firebase:firebase-messaging",
            "messaging"));
    r.add(
        new PrefixRule(
            "com.google.firebase.perf",
            "com.google.firebase.perf",
            "Firebase Performance",
            "com.google.firebase:firebase-perf",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.google.android.gms.ads",
            "com.google.android.gms.ads",
            "Google Mobile Ads",
            "com.google.android.gms:play-services-ads",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.google.android.gms.measurement",
            "com.google.android.gms.measurement",
            "Google App Measurement",
            "com.google.android.gms:play-services-measurement",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.google.android.gms.location",
            "com.google.android.gms.location",
            "Google Play Services Location",
            "com.google.android.gms:play-services-location",
            "location"));
    r.add(
        new PrefixRule(
            "com.google.android.gms.auth",
            "com.google.android.gms.auth",
            "Google Play Services Auth",
            "com.google.android.gms:play-services-auth",
            "auth"));
    r.add(
        new PrefixRule(
            "com.facebook.appevents",
            "com.facebook.appevents",
            "Meta App Events",
            "com.facebook.android:facebook-core",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.facebook.ads",
            "com.facebook.ads",
            "Meta Audience Network",
            "com.facebook.android:audience-network-sdk",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.facebook",
            "com.facebook",
            "Meta SDK",
            "com.facebook.android:facebook-core",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.appsflyer",
            "com.appsflyer",
            "AppsFlyer",
            "com.appsflyer:af-android-sdk",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.adjust.sdk",
            "com.adjust.sdk",
            "Adjust",
            "com.adjust.sdk:adjust-android",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.amplitude",
            "com.amplitude",
            "Amplitude",
            "com.amplitude:analytics-android",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.mixpanel",
            "com.mixpanel",
            "Mixpanel",
            "com.mixpanel.android:mixpanel-android",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.segment.analytics",
            "com.segment.analytics",
            "Segment",
            "com.segment.analytics.kotlin:android",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.braze",
            "com.braze",
            "Braze",
            "com.braze:android-sdk-ui",
            "marketing"));
    r.add(
        new PrefixRule(
            "com.appboy",
            "com.braze",
            "Braze",
            "com.braze:android-sdk-ui",
            "marketing"));
    r.add(
        new PrefixRule(
            "com.onesignal",
            "com.onesignal",
            "OneSignal",
            "com.onesignal:OneSignal",
            "messaging"));
    r.add(
        new PrefixRule(
            "io.sentry",
            "io.sentry",
            "Sentry",
            "io.sentry:sentry-android",
            "crash_reporting"));
    r.add(
        new PrefixRule(
            "com.bugsnag",
            "com.bugsnag",
            "Bugsnag",
            "com.bugsnag:bugsnag-android",
            "crash_reporting"));
    r.add(
        new PrefixRule(
            "com.datadog",
            "com.datadog",
            "Datadog",
            "com.datadoghq:dd-sdk-android",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.applovin",
            "com.applovin",
            "AppLovin",
            "com.applovin:applovin-sdk",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.unity3d.ads",
            "com.unity3d.ads",
            "Unity Ads",
            "com.unity3d.ads:unity-ads",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.ironsource",
            "com.ironsource",
            "ironSource",
            "com.ironsource.sdk:mediationsdk",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.vungle",
            "com.vungle",
            "Vungle / Liftoff",
            "com.vungle:vungle-ads",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.chartboost",
            "com.chartboost",
            "Chartboost",
            "com.chartboost:chartboost-sdk",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.inmobi",
            "com.inmobi",
            "InMobi",
            "com.inmobi.monetization:inmobi-ads",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.bytedance.sdk.openadsdk",
            "com.pangle",
            "Pangle",
            "com.pangle.global:ads-sdk",
            "advertising"));
    r.add(
        new PrefixRule(
            "com.flurry",
            "com.flurry",
            "Flurry",
            "com.flurry.android:analytics",
            "analytics"));
    r.add(
        new PrefixRule(
            "io.branch",
            "io.branch",
            "Branch",
            "io.branch.sdk.android:library",
            "analytics"));
    r.add(
        new PrefixRule(
            "com.clevertap",
            "com.clevertap",
            "CleverTap",
            "com.clevertap.android:clevertap-android-sdk",
            "marketing"));
    r.add(
        new PrefixRule(
            "com.revenuecat",
            "com.revenuecat",
            "RevenueCat",
            "com.revenuecat.purchases:purchases",
            "billing"));
    r.add(
        new PrefixRule(
            "com.posthog",
            "com.posthog",
            "PostHog",
            "com.posthog:posthog-android",
            "analytics"));
    return Collections.unmodifiableList(r);
  }

  private static Map<String, String> buildTrackerHosts() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("app-measurement.com", "com.google.firebase.analytics");
    m.put("firebase-settings.crashlytics.com", "com.google.firebase.crashlytics");
    m.put("firebaselogging-pa.googleapis.com", "com.google.firebase.analytics");
    m.put("googleads.g.doubleclick.net", "com.google.android.gms.ads");
    m.put("pagead2.googlesyndication.com", "com.google.android.gms.ads");
    m.put("adservice.google.com", "com.google.android.gms.ads");
    m.put("tpc.googlesyndication.com", "com.google.android.gms.ads");
    m.put("graph.facebook.com", "com.facebook.appevents");
    m.put("an.facebook.com", "com.facebook.ads");
    m.put("t.appsflyer.com", "com.appsflyer");
    m.put("inapps.appsflyer.com", "com.appsflyer");
    m.put("launches.appsflyer.com", "com.appsflyer");
    m.put("conversions.appsflyer.com", "com.appsflyer");
    m.put("app.adjust.com", "com.adjust.sdk");
    m.put("app.eu.adjust.com", "com.adjust.sdk");
    m.put("api.amplitude.com", "com.amplitude");
    m.put("api2.amplitude.com", "com.amplitude");
    m.put("api.mixpanel.com", "com.mixpanel");
    m.put("api-eu.mixpanel.com", "com.mixpanel");
    m.put("api.segment.io", "com.segment.analytics");
    m.put("cdn-settings.segment.com", "com.segment.analytics");
    m.put("api2.branch.io", "io.branch");
    m.put("d.applovin.com", "com.applovin");
    m.put("ms.applovin.com", "com.applovin");
    m.put("rt.applovin.com", "com.applovin");
    m.put("sentry.io", "io.sentry");
    m.put("ingest.sentry.io", "io.sentry");
    m.put("notify.bugsnag.com", "com.bugsnag");
    m.put("browser-intake-datadoghq.com", "com.datadog");
    m.put("us.i.posthog.com", "com.posthog");
    m.put("eu.i.posthog.com", "com.posthog");
    m.put("app.posthog.com", "com.posthog");
    m.put("api.onesignal.com", "com.onesignal");
    m.put("data.flurry.com", "com.flurry");
    return Collections.unmodifiableMap(m);
  }
}

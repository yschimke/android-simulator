package ee.schimke.composeai.simulator.net;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The app's network security configuration, resolved: its {@code <base-config>} and each {@code
 * <domain-config>} with what they inherit already applied, as Android's {@code
 * android.security.net.config.ApplicationConfig} holds them. Built by the sandbox's {@code
 * NetworkSecurity} from the manifest's {@code android:networkSecurityConfig} (or Android's defaults,
 * and {@code android:usesCleartextTraffic}, when there is none).
 *
 * <p>Pure Java and kept outside Robolectric's sandbox, like {@link NetworkGate}, so the socket seam
 * ({@link CleartextGate}) and the sandbox's {@code NetworkSecurityPolicy} answer from one copy.
 */
public final class NetworkSecurityConfig {

  /** A domain a {@code <domain-config>} names. */
  public static final class Domain {
    public final String name;
    public final boolean includeSubdomains;

    public Domain(String name, boolean includeSubdomains) {
      this.name = normalize(name);
      this.includeSubdomains = includeSubdomains;
    }
  }

  /** A {@code <pin>}: its digest algorithm and base64 value. */
  public static final class Pin {
    public final String digest;
    public final String value;

    public Pin(String digest, String value) {
      this.digest = digest;
      this.value = value;
    }
  }

  /**
   * A {@code <certificates>} trust anchor: {@code system} (the host JVM's roots), {@code user} (the
   * simulated device's user-installed CAs), or the certificates of an APK resource.
   */
  public static final class Anchor {
    public final String source;
    public final boolean overridePins;

    /** A resource's certificates; empty for {@code system} and {@code user}, read when used. */
    public final List<X509Certificate> certificates;

    public Anchor(String source, boolean overridePins, List<X509Certificate> certificates) {
      this.source = source;
      this.overridePins = overridePins;
      this.certificates = Collections.unmodifiableList(new ArrayList<>(certificates));
    }

    public static Anchor named(String source) {
      return new Anchor(source, false, Collections.emptyList());
    }

    public boolean isSystem() {
      return "system".equals(source);
    }

    public boolean isUser() {
      return "user".equals(source);
    }

    /** How it is reported: its source, and {@code (overridePins)} when it overrides them. */
    public String name() {
      return overridePins ? source + " (overridePins)" : source;
    }
  }

  static List<String> names(List<Anchor> anchors) {
    List<String> names = new ArrayList<>();
    for (Anchor anchor : anchors) names.add(anchor.name());
    return names;
  }

  /** One configuration, base or per domain, with everything it inherits filled in. */
  public static final class Config {
    /** Empty for the base configuration. */
    public final List<Domain> domains;

    public final boolean cleartextTrafficPermitted;

    /** Each {@code <certificates src>}, by name: {@code system}, {@code user} or a resource. */
    public final List<String> trustAnchors;

    /** The same trust anchors, with a resource's certificates. */
    public final List<Anchor> anchors;

    public final List<Pin> pins;

    /** The pin set's {@code expiration} ({@code yyyy-MM-dd}), or null. */
    public final String pinExpiration;

    public Config(
        List<Domain> domains,
        boolean cleartextTrafficPermitted,
        List<Anchor> anchors,
        List<Pin> pins,
        String pinExpiration) {
      this.domains = Collections.unmodifiableList(new ArrayList<>(domains));
      this.cleartextTrafficPermitted = cleartextTrafficPermitted;
      this.anchors = Collections.unmodifiableList(new ArrayList<>(anchors));
      this.trustAnchors = Collections.unmodifiableList(names(anchors));
      this.pins = Collections.unmodifiableList(new ArrayList<>(pins));
      this.pinExpiration = pinExpiration;
    }

    Map<String, Object> describe() {
      Map<String, Object> out = new LinkedHashMap<>();
      if (!domains.isEmpty()) {
        List<Object> names = new ArrayList<>();
        for (Domain d : domains) {
          Map<String, Object> domain = new LinkedHashMap<>();
          domain.put("name", d.name);
          domain.put("includeSubdomains", d.includeSubdomains);
          names.add(domain);
        }
        out.put("domains", names);
      }
      out.put("cleartextTrafficPermitted", cleartextTrafficPermitted);
      out.put("trustAnchors", new ArrayList<>(trustAnchors));
      for (Anchor anchor : anchors) {
        if (!anchor.certificates.isEmpty()) {
          out.computeIfAbsent("certificates", k -> new LinkedHashMap<String, Object>());
          @SuppressWarnings("unchecked")
          Map<String, Object> certs = (Map<String, Object>) out.get("certificates");
          List<Object> subjects = new ArrayList<>();
          for (X509Certificate cert : anchor.certificates) {
            subjects.add(cert.getSubjectX500Principal().getName());
          }
          certs.put(anchor.source, subjects);
        }
      }
      if (!pins.isEmpty()) {
        List<Object> list = new ArrayList<>();
        for (Pin pin : pins) list.add(pin.digest + "/" + pin.value);
        out.put("pins", list);
        if (pinExpiration != null) out.put("pinExpiration", pinExpiration);
      }
      return out;
    }
  }

  /** Where the configuration came from: a resource name, or why Android's defaults apply. */
  public final String source;

  public final int targetSdk;
  public final Config base;
  public final List<Config> domainConfigs;

  /** {@code <debug-overrides>}'s trust anchors, when the app is debuggable; else empty. */
  public final List<Anchor> debugOverrides;

  public NetworkSecurityConfig(
      String source,
      int targetSdk,
      Config base,
      List<Config> domainConfigs,
      List<Anchor> debugOverrides) {
    this.source = source;
    this.targetSdk = targetSdk;
    this.base = base;
    this.domainConfigs = Collections.unmodifiableList(new ArrayList<>(domainConfigs));
    this.debugOverrides = Collections.unmodifiableList(new ArrayList<>(debugOverrides));
  }

  /**
   * Android's own configuration when the manifest names none: cleartext as {@code
   * android:usesCleartextTraffic} says ([usesCleartextTraffic], null when the attribute is absent:
   * permitted below targetSdk 28), the system's CAs, and the user's too up to targetSdk 23.
   */
  public static NetworkSecurityConfig defaults(int targetSdk, Boolean usesCleartextTraffic) {
    boolean cleartext =
        usesCleartextTraffic != null ? usesCleartextTraffic : defaultCleartext(targetSdk);
    String source =
        usesCleartextTraffic != null
            ? "android:usesCleartextTraffic=\"" + usesCleartextTraffic + "\""
            : "default (targetSdk " + targetSdk + ")";
    return new NetworkSecurityConfig(
        source,
        targetSdk,
        new Config(
            Collections.emptyList(),
            cleartext,
            defaultTrustAnchors(targetSdk),
            Collections.emptyList(),
            null),
        Collections.emptyList(),
        Collections.emptyList());
  }

  /** Whether Android permits cleartext by default: below targetSdk 28 (Android 9). */
  public static boolean defaultCleartext(int targetSdk) {
    return targetSdk < 28;
  }

  /** The trust anchors Android starts from: the system's, and the user's up to targetSdk 23. */
  public static List<Anchor> defaultTrustAnchors(int targetSdk) {
    List<Anchor> anchors = new ArrayList<>();
    anchors.add(Anchor.named("system"));
    if (targetSdk <= 23) anchors.add(Anchor.named("user"));
    return anchors;
  }

  /**
   * The configuration that applies to [host], as {@code ApplicationConfig.getConfigForHostname}
   * picks it: a domain named exactly wins; otherwise the longest {@code includeSubdomains} domain
   * the host is under; otherwise the base configuration.
   */
  public Config configFor(String host) {
    if (host == null || host.isEmpty()) return base;
    String name = normalize(host);
    Config best = null;
    int bestLength = -1;
    for (Config config : domainConfigs) {
      for (Domain domain : config.domains) {
        if (domain.name.equals(name)) return config;
        if (domain.includeSubdomains
            && name.length() > domain.name.length()
            && name.endsWith(domain.name)
            && name.charAt(name.length() - domain.name.length() - 1) == '.'
            && domain.name.length() > bestLength) {
          best = config;
          bestLength = domain.name.length();
        }
      }
    }
    return best != null ? best : base;
  }

  /** {@code NetworkSecurityPolicy.isCleartextTrafficPermitted(host)}. */
  public boolean isCleartextTrafficPermitted(String host) {
    return configFor(host).cleartextTrafficPermitted;
  }

  /**
   * {@code NetworkSecurityPolicy.isCleartextTrafficPermitted()}: true only when every
   * configuration, the base and each domain's, permits it.
   */
  public boolean isCleartextTrafficPermitted() {
    for (Config config : domainConfigs) {
      if (!config.cleartextTrafficPermitted) return false;
    }
    return base.cleartextTrafficPermitted;
  }

  /** Which configuration [host] gets, as JSON-ready values: {@code base-config} or its domain. */
  public Map<String, Object> decide(String host) {
    Config config = configFor(host);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("host", host);
    out.put("cleartextTrafficPermitted", config.cleartextTrafficPermitted);
    out.put("config", config == base ? "base-config" : "domain-config " + matched(config, host));
    out.put("trustAnchors", new ArrayList<>(config.trustAnchors));
    if (!config.pins.isEmpty()) out.put("pins", config.pins.size());
    return out;
  }

  private static String matched(Config config, String host) {
    String name = normalize(host);
    for (Domain domain : config.domains) {
      if (domain.name.equals(name)) return domain.name;
    }
    for (Domain domain : config.domains) {
      if (domain.includeSubdomains && name.endsWith("." + domain.name)) {
        return "*." + domain.name;
      }
    }
    return config.domains.isEmpty() ? "?" : config.domains.get(0).name;
  }

  public Map<String, Object> describe() {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("source", source);
    out.put("targetSdk", targetSdk);
    out.put("cleartextTrafficPermitted", isCleartextTrafficPermitted());
    out.put("base", base.describe());
    List<Object> domains = new ArrayList<>();
    for (Config config : domainConfigs) domains.add(config.describe());
    out.put("domainConfigs", domains);
    if (!debugOverrides.isEmpty()) out.put("debugOverrides", names(debugOverrides));
    return out;
  }

  static String normalize(String host) {
    String name = host.trim().toLowerCase(Locale.ROOT);
    if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
    if (name.startsWith("[") && name.endsWith("]")) name = name.substring(1, name.length() - 1);
    return name;
  }
}

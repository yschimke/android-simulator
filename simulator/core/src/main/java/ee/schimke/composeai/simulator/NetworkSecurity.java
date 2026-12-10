package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.util.AttributeSet;
import ee.schimke.composeai.simulator.net.CleartextGate;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Anchor;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Config;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Domain;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Pin;
import ee.schimke.composeai.simulator.net.TrustGate;
import java.io.IOException;
import java.io.InputStream;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

/**
 * The app's network security configuration, as Android's {@code ManifestConfigSource} reads it at
 * start: the manifest's {@code android:networkSecurityConfig} XML when there is one ({@code
 * <base-config>}, nested {@code <domain-config>}s, {@code <trust-anchors>}, {@code <pin-set>},
 * {@code <debug-overrides>} for a debuggable app), else Android's defaults with {@code
 * android:usesCleartextTraffic}. Cleartext is permitted by default below targetSdk 28, and the
 * XML's defaults are the platform's, not {@code usesCleartextTraffic} (which Android ignores once
 * there is a configuration).
 *
 * <p>{@code NetworkSecurityPolicy} answers from it ({@code SimulatorShadowNetworkSecurityPolicy}),
 * and {@link CleartextGate} refuses the app's plain-HTTP requests it does not permit. Trust anchors
 * and pins are read and reported, not enforced: TLS is the host JVM's.
 */
public final class NetworkSecurity {

  private static final String ANDROID = "http://schemas.android.com/apk/res/android";

  private NetworkSecurity() {}

  /** Reads the app's configuration and installs it; a configuration that fails to read is logged. */
  /** {@code --user-ca}: the device's user-installed CAs, path-separated PEM or DER files. */
  static final String USER_CA_PROPERTY = "composeai.simulator.userCa";

  static void install(Application app) {
    installUserCertificates(System.getProperty(USER_CA_PROPERTY, ""));
    try {
      CleartextGate.install(read(app));
      // Its trust anchors and pins: the platform's default trust manager answers from them.
      TrustGate.install();
    } catch (RuntimeException e) {
      System.err.println("compose-preview: could not read the network security config: " + e);
    }
  }

  /**
   * The user CAs in [paths] (path-separated), installed before the app runs, as a CA added in the
   * device's settings is there from boot. A file that cannot be read is reported and skipped.
   */
  static void installUserCertificates(String paths) {
    if (paths == null || paths.isBlank()) return;
    List<X509Certificate> certs = new ArrayList<>();
    for (String path : paths.split(java.io.File.pathSeparator)) {
      if (path.isBlank()) continue;
      try (InputStream in = new java.io.FileInputStream(path.trim())) {
        List<X509Certificate> read = readCertificates(in);
        if (read.isEmpty()) throw new CertificateException("no certificate");
        certs.addAll(read);
      } catch (IOException | CertificateException e) {
        System.err.println("android-simulator: --user-ca " + path + ": " + e.getMessage());
      }
    }
    TrustGate.userCertificates(certs);
    if (!certs.isEmpty()) {
      System.err.println("android-simulator: network: " + certs.size() + " user CA(s) installed");
    }
  }

  static NetworkSecurityConfig read(Application app) {
    ApplicationInfo info = app.getApplicationInfo();
    int targetSdk = info.targetSdkVersion;
    boolean debuggable = (info.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    int xml = 0;
    Boolean usesCleartext = null;
    try (XmlResourceParser parser = app.getAssets().openXmlResourceParser("AndroidManifest.xml")) {
      for (int event = parser.getEventType();
          event != XmlPullParser.END_DOCUMENT;
          event = parser.next()) {
        if (event != XmlPullParser.START_TAG || !"application".equals(parser.getName())) continue;
        xml = parser.getAttributeResourceValue(ANDROID, "networkSecurityConfig", 0);
        if (parser.getAttributeValue(ANDROID, "usesCleartextTraffic") != null) {
          usesCleartext = parser.getAttributeBooleanValue(ANDROID, "usesCleartextTraffic", true);
        }
        break;
      }
    } catch (Exception e) {
      System.err.println("compose-preview: could not read the manifest's network attributes: " + e);
    }
    if (xml == 0) return NetworkSecurityConfig.defaults(targetSdk, usesCleartext);
    Resources resources = app.getResources();
    try (XmlResourceParser parser = resources.getXml(xml)) {
      return parse(
          parser,
          "@xml/" + resources.getResourceEntryName(xml),
          targetSdk,
          debuggable,
          id -> resourceName(resources, id),
          name -> resourceCertificates(app, name));
    } catch (XmlPullParserException | IOException e) {
      throw new IllegalStateException(
          "could not read " + resources.getResourceName(xml) + ": " + e, e);
    }
  }

  /**
   * The certificates of the resource [name] ({@code @raw/my_ca}), PEM or DER, one or several, as
   * Android's {@code ResourceCertificateSource} reads them. A resource that is missing or holds no
   * certificate fails the app's start on a device; here it is logged and trusts nothing.
   */
  static List<X509Certificate> resourceCertificates(Application app, String name) {
    Resources resources = app.getResources();
    String ref = name.startsWith("@") ? name.substring(1) : name;
    int slash = ref.indexOf('/');
    int id =
        slash < 0
            ? 0
            : resources.getIdentifier(
                ref.substring(slash + 1), ref.substring(0, slash), app.getPackageName());
    if (id == 0) {
      System.err.println("compose-preview: network security config: no resource " + name);
      return Collections.emptyList();
    }
    try (InputStream in = resources.openRawResource(id)) {
      return readCertificates(in);
    } catch (IOException | CertificateException | RuntimeException e) {
      System.err.println("compose-preview: network security config: could not read " + name + ": " + e);
      return Collections.emptyList();
    }
  }

  /** Every X.509 certificate in [in], PEM or DER. */
  static List<X509Certificate> readCertificates(InputStream in) throws CertificateException {
    List<X509Certificate> out = new ArrayList<>();
    for (java.security.cert.Certificate cert :
        CertificateFactory.getInstance("X.509").generateCertificates(in)) {
      if (cert instanceof X509Certificate) out.add((X509Certificate) cert);
    }
    return out;
  }

  private static String resourceName(Resources resources, int id) {
    try {
      return "@" + resources.getResourceTypeName(id) + "/" + resources.getResourceEntryName(id);
    } catch (Resources.NotFoundException e) {
      return "@0x" + Integer.toHexString(id);
    }
  }

  /** What a configuration element says, before inheritance: null for what it leaves unset. */
  private static final class Builder {
    final Builder parent;
    final List<Domain> domains = new ArrayList<>();
    Boolean cleartext;
    List<Anchor> trustAnchors;
    List<Pin> pins;
    String pinExpiration;

    Builder(Builder parent) {
      this.parent = parent;
    }

    boolean cleartext() {
      return cleartext != null ? cleartext : parent.cleartext();
    }

    List<Anchor> trustAnchors() {
      return trustAnchors != null ? trustAnchors : parent.trustAnchors();
    }

    List<Pin> pins() {
      return pins != null ? pins : parent == null ? Collections.emptyList() : parent.pins();
    }

    String pinExpiration() {
      return pins != null ? pinExpiration : parent == null ? null : parent.pinExpiration();
    }

    Config build() {
      return new Config(domains, cleartext(), trustAnchors(), pins(), pinExpiration());
    }
  }

  /**
   * The configuration in [parser], a {@code <network-security-config>} document named [source];
   * [resourceName] names a {@code <certificates src>} resource, and [certificates] reads the
   * certificates of one by its name ({@code @raw/my_ca}).
   */
  static NetworkSecurityConfig parse(
      XmlPullParser parser,
      String source,
      int targetSdk,
      boolean debuggable,
      IntFunction<String> resourceName,
      Function<String, List<X509Certificate>> certificates)
      throws XmlPullParserException, IOException {
    // The platform's defaults, which <base-config> overrides and everything else inherits.
    Builder platform = new Builder(null);
    platform.cleartext = NetworkSecurityConfig.defaultCleartext(targetSdk);
    platform.trustAnchors = NetworkSecurityConfig.defaultTrustAnchors(targetSdk);
    Builder base = new Builder(platform);
    List<Builder> domains = new ArrayList<>();
    List<Anchor> overrides = new ArrayList<>();

    // The element being read, innermost last; null entries stand for elements not tracked.
    List<Builder> open = new ArrayList<>();
    List<Anchor> anchors = null;
    List<Pin> pins = null;
    Builder pinsOwner = null;
    Builder anchorsOwner = null;
    boolean inOverrides = false;
    for (int event = parser.getEventType();
        event != XmlPullParser.END_DOCUMENT;
        event = parser.next()) {
      if (event == XmlPullParser.START_TAG) {
        String tag = parser.getName();
        Builder current = open.isEmpty() ? null : open.get(open.size() - 1);
        switch (tag) {
          case "base-config":
            base.cleartext = bool(parser, "cleartextTrafficPermitted", null);
            open.add(base);
            break;
          case "domain-config":
            {
              Builder domain = new Builder(current != null ? current : base);
              domain.cleartext = bool(parser, "cleartextTrafficPermitted", null);
              domains.add(domain);
              open.add(domain);
              break;
            }
          case "debug-overrides":
            inOverrides = true;
            break;
          case "domain":
            if (current != null && current != base) {
              Boolean sub = bool(parser, "includeSubdomains", false);
              String name = parser.nextText();
              current.domains.add(new Domain(name, sub));
            }
            break;
          case "trust-anchors":
            anchors = new ArrayList<>();
            anchorsOwner = inOverrides ? null : current;
            break;
          case "certificates":
            if (anchors != null) {
              String src = certificatesSource(parser, resourceName);
              // Android's default is true inside <debug-overrides>, false elsewhere.
              String override = parser.getAttributeValue(null, "overridePins");
              boolean overridePins = override == null ? inOverrides : "true".equals(override);
              List<X509Certificate> certs =
                  "system".equals(src) || "user".equals(src) || src == null
                      ? Collections.emptyList()
                      : certificates.apply(src);
              anchors.add(new Anchor(String.valueOf(src), overridePins, certs));
            }
            break;
          case "pin-set":
            pins = new ArrayList<>();
            pinsOwner = current;
            if (current != null) current.pinExpiration = parser.getAttributeValue(null, "expiration");
            break;
          case "pin":
            if (pins != null) {
              String digest = parser.getAttributeValue(null, "digest");
              pins.add(new Pin(digest == null ? "SHA-256" : digest, parser.nextText().trim()));
            }
            break;
          default:
            break;
        }
      } else if (event == XmlPullParser.END_TAG) {
        switch (parser.getName()) {
          case "base-config":
          case "domain-config":
            if (!open.isEmpty()) open.remove(open.size() - 1);
            break;
          case "debug-overrides":
            inOverrides = false;
            break;
          case "trust-anchors":
            if (anchors != null) {
              if (inOverrides) overrides.addAll(anchors);
              else if (anchorsOwner != null) anchorsOwner.trustAnchors = anchors;
            }
            anchors = null;
            break;
          case "pin-set":
            if (pinsOwner != null && pins != null) pinsOwner.pins = pins;
            pins = null;
            break;
          default:
            break;
        }
      }
    }
    List<Config> configs = new ArrayList<>();
    for (Builder domain : domains) {
      if (!domain.domains.isEmpty()) configs.add(domain.build());
    }
    return new NetworkSecurityConfig(
        source,
        targetSdk,
        base.build(),
        configs,
        debuggable ? overrides : Collections.emptyList());
  }

  /** A {@code <certificates src>}: {@code system}, {@code user}, or the resource's name. */
  private static String certificatesSource(
      XmlPullParser parser, IntFunction<String> resourceName) {
    if (parser instanceof AttributeSet) {
      int id = ((AttributeSet) parser).getAttributeResourceValue(null, "src", 0);
      if (id != 0) return resourceName.apply(id);
    }
    String src = parser.getAttributeValue(null, "src");
    if (src != null && src.length() > 1 && src.charAt(0) == '@') {
      try {
        return resourceName.apply(Integer.parseInt(src.substring(1)));
      } catch (NumberFormatException e) {
        return src; // Already a name: @raw/my_ca.
      }
    }
    return src;
  }

  private static Boolean bool(XmlPullParser parser, String name, Boolean fallback) {
    String value = parser.getAttributeValue(null, name);
    return value == null ? fallback : Boolean.valueOf(value.trim());
  }

  // -----------------------------------------------------------------------------------------------
  // The `networkSecurity` command

  /**
   * The app's configuration: where it came from, its base and domain configurations, and what was
   * refused. {@code host} (a name, or a list of them) adds which configuration each gets and
   * whether it may use cleartext; {@code enforce} turns the config's refusals (cleartext, trust
   * anchors, pins) off or on; {@code userCertificates} (PEM or DER files) are the device's
   * user-installed CAs, which a {@code user} trust anchor trusts.
   */
  static JSONObject command(JSONObject c) throws JSONException {
    if (c.has("enforce")) CleartextGate.enforce(c.getBoolean("enforce"));
    if (c.has("userCertificates")) {
      List<X509Certificate> certs = new ArrayList<>();
      JSONArray paths =
          c.isNull("userCertificates") ? new JSONArray() : c.getJSONArray("userCertificates");
      for (int i = 0; i < paths.length(); i++) {
        String path = paths.getString(i);
        try (InputStream in = new java.io.FileInputStream(path)) {
          List<X509Certificate> read = readCertificates(in);
          if (read.isEmpty()) throw new IllegalArgumentException("no certificate in " + path);
          certs.addAll(read);
        } catch (IOException | CertificateException e) {
          throw new IllegalArgumentException("could not read " + path + ": " + e.getMessage(), e);
        }
      }
      TrustGate.userCertificates(certs);
    }
    NetworkSecurityConfig config = CleartextGate.config();
    Protocol.Json out = new Protocol.Json();
    if (config == null) {
      out.put("source", null);
    } else {
      for (Map.Entry<String, Object> e : config.describe().entrySet()) {
        out.put(e.getKey(), JSONObject.wrap(e.getValue()));
      }
    }
    out.put("enforcement", JSONObject.wrap(CleartextGate.state()));
    out.put("trust", JSONObject.wrap(TrustGate.state()));
    if (c.has("host") && config != null) {
      Object host = c.get("host");
      JSONArray decisions = new JSONArray();
      if (host instanceof JSONArray) {
        JSONArray hosts = (JSONArray) host;
        for (int i = 0; i < hosts.length(); i++) {
          decisions.put(JSONObject.wrap(config.decide(hosts.getString(i))));
        }
      } else {
        decisions.put(JSONObject.wrap(config.decide(String.valueOf(host))));
      }
      out.put("hosts", decisions);
    }
    return out.object();
  }
}

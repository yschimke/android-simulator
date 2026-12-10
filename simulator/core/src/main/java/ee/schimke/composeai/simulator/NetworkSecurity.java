package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.util.AttributeSet;
import ee.schimke.composeai.simulator.net.CleartextGate;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Config;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Domain;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Pin;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
  static void install(Application app) {
    try {
      CleartextGate.install(read(app));
    } catch (RuntimeException e) {
      System.err.println("compose-preview: could not read the network security config: " + e);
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
          id -> resourceName(resources, id));
    } catch (XmlPullParserException | IOException e) {
      throw new IllegalStateException(
          "could not read " + resources.getResourceName(xml) + ": " + e, e);
    }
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
    List<String> trustAnchors;
    List<Pin> pins;
    String pinExpiration;

    Builder(Builder parent) {
      this.parent = parent;
    }

    boolean cleartext() {
      return cleartext != null ? cleartext : parent.cleartext();
    }

    List<String> trustAnchors() {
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
   * [resourceName] names a {@code <certificates src>} resource.
   */
  static NetworkSecurityConfig parse(
      XmlPullParser parser,
      String source,
      int targetSdk,
      boolean debuggable,
      IntFunction<String> resourceName)
      throws XmlPullParserException, IOException {
    // The platform's defaults, which <base-config> overrides and everything else inherits.
    Builder platform = new Builder(null);
    platform.cleartext = NetworkSecurityConfig.defaultCleartext(targetSdk);
    platform.trustAnchors = NetworkSecurityConfig.defaultTrustAnchors(targetSdk);
    Builder base = new Builder(platform);
    List<Builder> domains = new ArrayList<>();
    List<String> overrides = new ArrayList<>();

    // The element being read, innermost last; null entries stand for elements not tracked.
    List<Builder> open = new ArrayList<>();
    List<String> anchors = null;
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
              String src = certificates(parser, resourceName);
              if ("true".equals(parser.getAttributeValue(null, "overridePins"))) {
                src += " (overridePins)";
              }
              anchors.add(src);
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
  private static String certificates(XmlPullParser parser, IntFunction<String> resourceName) {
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
   * whether it may use cleartext; {@code enforce} turns the refusal of cleartext requests off or on.
   */
  static JSONObject command(JSONObject c) throws JSONException {
    if (c.has("enforce")) CleartextGate.enforce(c.getBoolean("enforce"));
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

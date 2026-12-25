package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.security.NetworkSecurityPolicy;
import android.util.Xml;
import ee.schimke.composeai.simulator.net.CleartextGate;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig;
import ee.schimke.composeai.simulator.net.TrustGate;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowNetworkSecurityPolicy;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.xmlpull.v1.XmlPullParser;

/** The app's network security config, read as Android reads it, and answered by the policy. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowNetworkSecurityPolicy.class)
public class NetworkSecurityTest {

  private static final String XML =
      "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
          + "<network-security-config>\n"
          + "  <base-config>\n"
          + "    <trust-anchors><certificates src=\"system\"/></trust-anchors>\n"
          + "  </base-config>\n"
          + "  <domain-config cleartextTrafficPermitted=\"true\">\n"
          + "    <domain includeSubdomains=\"true\">dev.example</domain>\n"
          + "    <domain>10.0.2.2</domain>\n"
          + "    <domain-config>\n"
          + "      <domain>secure.dev.example</domain>\n"
          + "      <pin-set expiration=\"2030-01-01\">\n"
          + "        <pin digest=\"SHA-256\">7HIpactkIAq2Y49orFOOQKurWxmmSFZhBCoQYcRhJ3Y=</pin>\n"
          + "      </pin-set>\n"
          + "    </domain-config>\n"
          + "  </domain-config>\n"
          + "  <domain-config cleartextTrafficPermitted=\"false\">\n"
          + "    <domain>legacy.example</domain>\n"
          + "    <trust-anchors><certificates src=\"@raw/legacy_ca\"/></trust-anchors>\n"
          + "  </domain-config>\n"
          + "  <debug-overrides>\n"
          + "    <trust-anchors><certificates src=\"user\"/></trust-anchors>\n"
          + "  </debug-overrides>\n"
          + "</network-security-config>\n";

  /** network-security/ca.pem: what the loader answers for @raw/legacy_ca. */
  private static final String CA =
      "-----BEGIN CERTIFICATE-----\n" +
      "MIIDKzCCAhOgAwIBAgIUYLV4FoW+ZJIIZyXqslb69aUoT0wwDQYJKoZIhvcNAQEL\n" +
      "BQAwHDEaMBgGA1UEAwwRU2ltdWxhdG9yIFRlc3QgQ0EwIBcNMjYxMjEwMTQ1NjU4\n" +
      "WhgPMjEyNjExMTYxNDU2NThaMBwxGjAYBgNVBAMMEVNpbXVsYXRvciBUZXN0IENB\n" +
      "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwFD59XrKiYkKnhoXKYN0\n" +
      "4RQHIl60NLnvE9QVjNQuB7LcCtJ/9TWxmq9G4Wb1OKFiyqE3w+lSQiKVbv9jEyW7\n" +
      "i3hzfCl7yqfoXsiyBbZii2bK6VZ2M35/yITe1ldo9/FT7U0kLSmtbdkGkVKHkCJC\n" +
      "g2dJM0IgJYv4GqKFv8MSPsBxbn/1Ejirclcnn4/Ld7oqUV/30PE3DsE3Hxmz8nRQ\n" +
      "dAimQpF6gh+ZTv2cPsb+2QYflClOoz11k2DxYeewsX+D5i/8Oj+PMBghY7oMh3G+\n" +
      "xwb5wfOb+JiqRpcWzOiwVy20JjXspRx3OLow4JBE6BUe2M2jBldg6tQZhSjvZLvv\n" +
      "lQIDAQABo2MwYTAdBgNVHQ4EFgQUjpBahBV5HU2p9leHlVzv1g6xlIAwHwYDVR0j\n" +
      "BBgwFoAUjpBahBV5HU2p9leHlVzv1g6xlIAwDwYDVR0TAQH/BAUwAwEB/zAOBgNV\n" +
      "HQ8BAf8EBAMCAQYwDQYJKoZIhvcNAQELBQADggEBAEZWA8Z1wylOu2hRgrNnKSgI\n" +
      "Y3bzbd0mT5iWKabDWoXfcS1fnIGET28M5vzlCiCpMmJWqsm/vNnm4O7U5qbu/Qnj\n" +
      "kduGMLfmG+cyYzaGCiFoU2a8aqBAYohHZl2dBuFA8YrH3VgciMqB0dj0xENduifs\n" +
      "39VUWhxfHjrPtoR5m0pCpaxbKRQoplopXnhNS9T9LZ/hjn6HeuUMbKvJllzyZr4S\n" +
      "WfC//UoJOqFzGt1YNTnmjzSPNP9ZDkA8j/wMfHZoRvJk4gKXmkqRrbkCXYIi1foC\n" +
      "7woXr3FxEICXzFrAhcgNganbQKrky7mykK85Aqu5nShidCkL3XsnxDz0QauL0sA=\n" +
      "-----END CERTIFICATE-----\n";

  @AfterEach
  public void reset() {
    CleartextGate.install(null);
  }

  private static NetworkSecurityConfig parse(String xml, int targetSdk, boolean debuggable)
      throws Exception {
    XmlPullParser parser = Xml.newPullParser();
    parser.setInput(new StringReader(xml));
    return NetworkSecurity.parse(
        parser,
        "@xml/network_security_config",
        targetSdk,
        debuggable,
        id -> "@" + id,
        name -> {
          if (!name.equals("@raw/legacy_ca")) throw new AssertionError("loaded " + name);
          try {
            return NetworkSecurity.readCertificates(
                new ByteArrayInputStream(CA.getBytes(StandardCharsets.US_ASCII)));
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });
  }

  @Test
  public void domainConfigsNestAndInherit() throws Exception {
    NetworkSecurityConfig config = parse(XML, 34, true);
    // The base config leaves cleartext to the platform: off from targetSdk 28.
    assertFalse(config.isCleartextTrafficPermitted("example.com"));
    assertTrue(config.isCleartextTrafficPermitted("10.0.2.2"));
    assertTrue(config.isCleartextTrafficPermitted("api.dev.example"));
    // The nested config inherits cleartext from its parent, and adds pins.
    NetworkSecurityConfig.Config secure = config.configFor("secure.dev.example");
    assertTrue(secure.cleartextTrafficPermitted);
    assertEquals(1, secure.pins.size());
    assertEquals("2030-01-01", secure.pinExpiration);
    assertEquals(List.of("system"), secure.trustAnchors);
    NetworkSecurityConfig.Config legacy = config.configFor("legacy.example");
    assertFalse(legacy.cleartextTrafficPermitted);
    assertEquals(List.of("@raw/legacy_ca"), legacy.trustAnchors);
    assertEquals(
        "CN=Simulator Test CA",
        legacy.anchors.get(0).certificates.get(0).getSubjectX500Principal().getName());
    assertEquals(1, config.debugOverrides.size());
    assertTrue(config.debugOverrides.get(0).isUser());
    // Inside <debug-overrides> overridePins defaults to true, elsewhere to false.
    assertTrue(config.debugOverrides.get(0).overridePins);
    assertFalse(legacy.anchors.get(0).overridePins);
    assertFalse(
        parse(
                XML.replace(
                    "<certificates src=\"user\"/>",
                    "<certificates src=\"user\" overridePins=\"false\"/>"),
                34,
                true)
            .debugOverrides
            .get(0)
            .overridePins);
    assertEquals(List.of(), parse(XML, 34, false).debugOverrides);
    // Below targetSdk 28 the platform's default is cleartext.
    assertTrue(parse(XML, 27, false).isCleartextTrafficPermitted("example.com"));
  }

  @Test
  public void aBaseConfigCanPermitCleartextEverywhereButOneDomain() throws Exception {
    NetworkSecurityConfig config =
        parse(
            "<network-security-config>"
                + "<base-config cleartextTrafficPermitted=\"true\"/>"
                + "<domain-config cleartextTrafficPermitted=\"false\">"
                + "<domain includeSubdomains=\"true\">bank.example</domain>"
                + "</domain-config>"
                + "</network-security-config>",
            35,
            false);
    assertTrue(config.isCleartextTrafficPermitted("example.com"));
    assertFalse(config.isCleartextTrafficPermitted("www.bank.example"));
    assertFalse(config.isCleartextTrafficPermitted());
  }

  @Test
  public void networkSecurityPolicyAnswersFromTheConfig() throws Exception {
    NetworkSecurityPolicy policy = NetworkSecurityPolicy.getInstance();
    assertTrue(policy.isCleartextTrafficPermitted("example.com"));
    CleartextGate.install(parse(XML, 34, false));
    assertFalse(policy.isCleartextTrafficPermitted("example.com"));
    assertTrue(policy.isCleartextTrafficPermitted("10.0.2.2"));
    assertFalse(policy.isCleartextTrafficPermitted());
  }

  @Test
  public void theAppWithoutAConfigGetsAndroidsDefaults() throws Exception {
    NetworkSecurityConfig config = NetworkSecurity.read(RuntimeEnvironment.getApplication());
    int targetSdk = RuntimeEnvironment.getApplication().getApplicationInfo().targetSdkVersion;
    assertEquals(targetSdk < 28, config.isCleartextTrafficPermitted("example.com"));
  }

  @Test
  public void theCommandExplainsEachHost() throws Exception {
    CleartextGate.install(parse(XML, 34, false));
    JSONObject reply =
        NetworkSecurity.command(
            new JSONObject().put("host", new JSONArray().put("a.dev.example").put("x.com")));
    assertEquals("@xml/network_security_config", reply.getString("source"));
    JSONArray hosts = reply.getJSONArray("hosts");
    assertEquals("domain-config *.dev.example", hosts.getJSONObject(0).getString("config"));
    assertTrue(hosts.getJSONObject(0).getBoolean("cleartextTrafficPermitted"));
    assertEquals("base-config", hosts.getJSONObject(1).getString("config"));
    assertFalse(hosts.getJSONObject(1).getBoolean("cleartextTrafficPermitted"));
    assertEquals(3, reply.getJSONArray("domainConfigs").length());
    assertTrue(reply.getJSONObject("enforcement").getBoolean("enforce"));
  }

  @Test
  public void theCommandInstallsTheUsersCertificates() throws Exception {
    java.io.File pem = java.io.File.createTempFile("user-ca", ".pem");
    pem.deleteOnExit();
    java.nio.file.Files.writeString(pem.toPath(), CA);
    try {
      JSONObject reply =
          NetworkSecurity.command(
              new JSONObject().put("userCertificates", new JSONArray().put(pem.getPath())));
      JSONArray names = reply.getJSONObject("trust").getJSONArray("userCertificates");
      assertEquals(1, names.length());
      assertEquals("CN=Simulator Test CA", names.getString(0));
      reply = NetworkSecurity.command(new JSONObject().put("userCertificates", new JSONArray()));
      assertEquals(0, reply.getJSONObject("trust").getJSONArray("userCertificates").length());
    } finally {
      TrustGate.userCertificates(List.of());
    }
  }

  @Test
  public void userCasFromTheLaunchAreInstalledAndUnreadableOnesSkipped() throws Exception {
    java.io.File pem = java.io.File.createTempFile("user-ca", ".pem");
    pem.deleteOnExit();
    java.nio.file.Files.writeString(pem.toPath(), CA);
    try {
      NetworkSecurity.installUserCertificates(
          pem.getPath() + java.io.File.pathSeparator + "/no/such/ca.pem");
      List<java.security.cert.X509Certificate> user = TrustGate.userCertificates();
      assertEquals(1, user.size());
      assertEquals("CN=Simulator Test CA", user.get(0).getSubjectX500Principal().getName());
      // No property: nothing installed, nothing changed.
      NetworkSecurity.installUserCertificates("");
      assertEquals(1, TrustGate.userCertificates().size());
    } finally {
      TrustGate.userCertificates(List.of());
    }
  }
}

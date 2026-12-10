package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.security.NetworkSecurityPolicy;
import android.util.Xml;
import ee.schimke.composeai.simulator.net.CleartextGate;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowNetworkSecurityPolicy;
import java.io.StringReader;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.xmlpull.v1.XmlPullParser;

/** The app's network security config, read as Android reads it, and answered by the policy. */
@RunWith(RobolectricTestRunner.class)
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

  @After
  public void reset() {
    CleartextGate.install(null);
  }

  private static NetworkSecurityConfig parse(String xml, int targetSdk, boolean debuggable)
      throws Exception {
    XmlPullParser parser = Xml.newPullParser();
    parser.setInput(new StringReader(xml));
    return NetworkSecurity.parse(
        parser, "@xml/network_security_config", targetSdk, debuggable, id -> "@" + id);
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
    assertEquals(List.of("user"), config.debugOverrides);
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
}

package ee.schimke.composeai.simulator.net.access;

import static org.junit.Assert.assertEquals;

import ee.schimke.composeai.simulator.net.CleartextGate;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Anchor;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Config;
import ee.schimke.composeai.simulator.net.TrustGate;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.junit.After;
import org.junit.Test;

/**
 * Calls the platform trust manager's hidden {@code checkServerTrusted(chain, authType, host)} by
 * reflection from another package, as {@code android.net.http.X509TrustManagerExtensions} does
 * (without {@code setAccessible}): the class declaring it must be public for that to work.
 */
public class ReflectiveTrustManagerTest {

  @After
  public void reset() {
    CleartextGate.install(null);
  }

  private static InputStream resource(String name) {
    return ReflectiveTrustManagerTest.class.getResourceAsStream("/network-security/" + name);
  }

  @Test
  public void theHostAwareCheckIsCallableFromAnotherPackage() throws Exception {
    TrustGate.install();
    X509Certificate ca;
    try (InputStream in = resource("ca.pem")) {
      ca = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
    KeyStore keys = KeyStore.getInstance("PKCS12");
    try (InputStream in = resource("server.p12")) {
      keys.load(in, "changeit".toCharArray());
    }
    X509Certificate leaf = (X509Certificate) keys.getCertificate(keys.aliases().nextElement());
    CleartextGate.install(
        new NetworkSecurityConfig(
            "test",
            34,
            new Config(
                List.of(), false, List.of(new Anchor("@raw/test_ca", false, List.of(ca))),
                List.of(), null),
            List.of(),
            List.of()));
    TrustManagerFactory factory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init((KeyStore) null);
    X509TrustManager manager = (X509TrustManager) factory.getTrustManagers()[0];
    Method method =
        manager
            .getClass()
            .getMethod("checkServerTrusted", X509Certificate[].class, String.class, String.class);
    assertEquals(
        List.of(leaf, ca),
        method.invoke(manager, new X509Certificate[] {leaf}, "RSA", "localhost"));
  }
}

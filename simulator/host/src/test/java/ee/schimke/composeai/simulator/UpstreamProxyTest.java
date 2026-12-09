package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class UpstreamProxyTest {

  /** A throwaway self-signed CA: its key was never kept. */
  private static final String TEST_CA =
      "-----BEGIN CERTIFICATE-----\n"
          + "MIIBqzCCAVGgAwIBAgIUHLM7UY4DilyeejDP11cJ0OgVTK8wCgYIKoZIzj0EAwIw\n"
          + "KjEoMCYGA1UEAwwfYW5kcm9pZC1zaW11bGF0b3IgdGVzdCBwcm94eSBDQTAgFw0y\n"
          + "NjEyMDkyMjE0MThaGA8yMTI2MTExNTIyMTQxOFowKjEoMCYGA1UEAwwfYW5kcm9p\n"
          + "ZC1zaW11bGF0b3IgdGVzdCBwcm94eSBDQTBZMBMGByqGSM49AgEGCCqGSM49AwEH\n"
          + "A0IABFZRpn5E2O4qIhKXuHEjUFQJWy3jVLlHv8z1O6EP5hhPKwcQhlURZejnW74V\n"
          + "u/bArepSX8IwR1NHkBkTuc4ESqyjUzBRMB0GA1UdDgQWBBS37/t9YI4pdTcof0PF\n"
          + "/z5iW/SqoDAfBgNVHSMEGDAWgBS37/t9YI4pdTcof0PF/z5iW/SqoDAPBgNVHRMB\n"
          + "Af8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUCIFZ5+xPqvcVn0vICa8o44qLimeNh\n"
          + "GUldc/MW8xunmWBUAiEA9r8WLmiDO0JjPI7SRcoLEbsUlGsPBYeEOTIbajaLFos=\n"
          + "-----END CERTIFICATE-----\n";

  @Test
  public void theStoreHoldsTheJvmsRootsAndTheProxysCa() throws Exception {
    File pem = File.createTempFile("proxy-ca", ".pem");
    pem.deleteOnExit();
    Files.writeString(pem.toPath(), TEST_CA);
    Path file = UpstreamProxy.trustStore(List.of(pem));
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(file)) {
      store.load(in, "android-simulator".toCharArray());
    }
    int ours = 0;
    int all = 0;
    for (String alias : Collections.list(store.aliases())) {
      all++;
      X509Certificate cert = (X509Certificate) store.getCertificate(alias);
      assertNotNull(cert);
      if (cert.getSubjectX500Principal().getName().contains("android-simulator test proxy CA")) {
        ours++;
      }
    }
    assertEquals(1, ours);
    assertTrue("the JVM's own roots too, not only the proxy's", all > 1);
  }

  @Test
  public void aFileWithNoCertificateFails() throws Exception {
    File empty = File.createTempFile("proxy-ca", ".pem");
    empty.deleteOnExit();
    assertThrows(Exception.class, () -> UpstreamProxy.trustStore(List.of(empty)));
  }

  @Test
  public void theProxyIsHostAndPort() {
    assertEquals(
        new UpstreamProxy.HostPort("127.0.0.1", 1080), UpstreamProxy.HostPort.parse("127.0.0.1:1080"));
    assertEquals(
        new UpstreamProxy.HostPort("mockserver", 1080), UpstreamProxy.HostPort.parse(" mockserver:1080 "));
    assertEquals(new UpstreamProxy.HostPort("::1", 8080), UpstreamProxy.HostPort.parse("[::1]:8080"));
    assertThrows(IllegalArgumentException.class, () -> UpstreamProxy.HostPort.parse("mockserver"));
    assertThrows(IllegalArgumentException.class, () -> UpstreamProxy.HostPort.parse(":1080"));
    assertThrows(IllegalArgumentException.class, () -> UpstreamProxy.HostPort.parse("host:0"));
    assertThrows(IllegalArgumentException.class, () -> UpstreamProxy.HostPort.parse("host:http"));
  }
}

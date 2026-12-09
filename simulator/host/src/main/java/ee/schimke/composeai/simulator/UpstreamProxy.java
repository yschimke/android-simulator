package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * {@code --http-proxy host:port} and {@code --proxy-ca <pem>}: every HTTP and HTTPS request the app
 * makes goes to a proxy of the person's choosing, typically a MockServer they program over its own
 * API, and the certificate authority that proxy signs its HTTPS answers with is one the app trusts.
 *
 * <p>Both are set as the JVM's own settings, before the app's code runs: {@code http.proxyHost}
 * and {@code https.proxyHost}, which OkHttp, {@code HttpURLConnection} and Ktor's engines read
 * through {@link java.net.ProxySelector}, and {@code javax.net.ssl.trustStore}, a store of the
 * JVM's own roots plus the given ones, which the default {@link TrustManagerFactory} (OkHttp's, and
 * {@code HttpsURLConnection}'s) reads. A client that pins its own certificates or brings its own
 * trust manager still refuses the proxy's, as it would on a device.
 *
 * <p>Requests to the app's own loopback stay off the proxy. The simulated network still applies: in
 * airplane mode the proxy is as unreachable as the internet.
 */
final class UpstreamProxy {

  /** {@code host:port} of the HTTP proxy every request goes through. */
  static final String PROPERTY = "composeai.simulator.httpProxy";

  /** PEM files of certificate authorities the app trusts as well, path-separated. */
  static final String CA_PROPERTY = "composeai.simulator.proxyCa";

  private UpstreamProxy() {}

  /**
   * Applies {@value #PROPERTY} and {@value #CA_PROPERTY}, whichever are set. Returns what it did,
   * for the log, or null when neither is.
   */
  static String install() {
    String proxy = System.getProperty(PROPERTY, "").trim();
    String cas = System.getProperty(CA_PROPERTY, "").trim();
    if (proxy.isEmpty() && cas.isEmpty()) return null;
    List<String> done = new ArrayList<>();
    if (!proxy.isEmpty()) {
      HostPort target = HostPort.parse(proxy);
      for (String scheme : new String[] {"http", "https"}) {
        System.setProperty(scheme + ".proxyHost", target.host);
        System.setProperty(scheme + ".proxyPort", String.valueOf(target.port));
      }
      System.setProperty("http.nonProxyHosts", "localhost|127.*|[::1]");
      System.clearProperty("socksProxyHost");
      done.add("proxy " + target.host + ":" + target.port);
    }
    if (!cas.isEmpty()) {
      List<File> files = new ArrayList<>();
      for (String path : cas.split(File.pathSeparator)) {
        if (!path.isBlank()) files.add(new File(path.trim()));
      }
      try {
        Path store = trustStore(files);
        System.setProperty("javax.net.ssl.trustStore", store.toString());
        System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
        System.setProperty("javax.net.ssl.trustStorePassword", STORE_PASSWORD);
        done.add("trusting " + files.size() + " more CA file(s)");
      } catch (IOException | GeneralSecurityException e) {
        throw new IllegalStateException("--proxy-ca: " + e.getMessage(), e);
      }
    }
    return String.join(", ", done);
  }

  /** Not a secret: the store holds public certificates only, and a PKCS12 file wants one. */
  private static final String STORE_PASSWORD = "android-simulator";

  /**
   * A PKCS12 store holding the JVM's default roots and every certificate in [pems], written to a
   * temporary file that goes when the JVM does.
   */
  static Path trustStore(List<File> pems) throws IOException, GeneralSecurityException {
    KeyStore store = KeyStore.getInstance("PKCS12");
    store.load(null, null);
    int n = 0;
    for (X509Certificate root : defaultRoots()) {
      store.setCertificateEntry("system-" + n++, root);
    }
    CertificateFactory factory = CertificateFactory.getInstance("X.509");
    for (File pem : pems) {
      Collection<? extends Certificate> certs;
      try (InputStream in = Files.newInputStream(pem.toPath())) {
        certs = factory.generateCertificates(in);
      }
      if (certs.isEmpty()) throw new IOException("no certificate in " + pem);
      for (Certificate cert : certs) {
        store.setCertificateEntry("proxy-ca-" + n++, cert);
      }
    }
    byte[] salt = new byte[4];
    new SecureRandom().nextBytes(salt);
    Path file =
        Files.createTempFile("simulator-truststore-" + HexFormat.of().formatHex(salt), ".p12");
    file.toFile().deleteOnExit();
    try (OutputStream out = Files.newOutputStream(file)) {
      store.store(out, STORE_PASSWORD.toCharArray());
    }
    return file;
  }

  /** What the JVM trusts with no settings of its own: its {@code cacerts}. */
  private static List<X509Certificate> defaultRoots() throws GeneralSecurityException {
    // Read before javax.net.ssl.trustStore points elsewhere: the factory reads it on each init.
    TrustManagerFactory factory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init((KeyStore) null);
    List<X509Certificate> roots = new ArrayList<>();
    for (var manager : factory.getTrustManagers()) {
      if (manager instanceof X509TrustManager x509) roots.addAll(List.of(x509.getAcceptedIssuers()));
    }
    return roots;
  }

  record HostPort(String host, int port) {
    static HostPort parse(String raw) {
      String value = raw.trim();
      int colon = value.lastIndexOf(':');
      if (colon <= 0 || colon == value.length() - 1) {
        throw new IllegalArgumentException("--http-proxy is host:port, not " + raw);
      }
      String host = value.substring(0, colon);
      if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
      int port;
      try {
        port = Integer.parseInt(value.substring(colon + 1));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("--http-proxy is host:port, not " + raw);
      }
      if (port < 1 || port > 65535) {
        throw new IllegalArgumentException("--http-proxy port is 1-65535, not " + port);
      }
      return new HostPort(host, port);
    }
  }
}

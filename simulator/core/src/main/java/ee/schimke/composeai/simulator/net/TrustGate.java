package ee.schimke.composeai.simulator.net;

import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Anchor;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Config;
import ee.schimke.composeai.simulator.net.NetworkSecurityConfig.Pin;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.Security;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertStore;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.TrustManagerFactorySpi;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * The app's network security config applied to its TLS, as Android's {@code
 * NetworkSecurityConfigProvider} applies it: the platform's default trust manager ({@code
 * TrustManagerFactory.getInstance(...).init((KeyStore) null)}, which OkHttp, {@code
 * HttpsURLConnection} and {@code SSLContext.getDefault()} use) checks a server against the trust
 * anchors of the configuration for its host, then its pins.
 *
 * <ul>
 *   <li>{@code system}: the host JVM's roots (its {@code javax.net.ssl.trustStore}, which {@code
 *       --proxy-ca} adds to).
 *   <li>{@code user}: the simulated device's user-installed CAs ({@link #userCertificates}); none
 *       until some are installed.
 *   <li>A resource ({@code @raw/my_ca}): its certificates, read from the APK.
 *   <li>{@code <debug-overrides>}: added to every configuration of a debuggable app.
 * </ul>
 *
 * A chain no anchor issued fails as on a device: {@code javax.net.ssl.SSLHandshakeException:
 * java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.}
 * With a {@code <pin-set>} (not expired), one certificate of the chain or its anchor must have one
 * of the pinned SHA-256 SPKI hashes, unless the anchor that issued it says {@code overridePins}:
 * else {@code java.security.cert.CertificateException: Pin verification failed}.
 *
 * <p>Only the app's handshakes ({@link CleartextGate#appCode}'s classes on the stack) meet the
 * config; the simulator's own, and a trust manager the app builds from its own {@code KeyStore},
 * use the JVM's roots as before. Kept outside Robolectric's sandbox, like {@link NetworkGate}: JCA
 * providers are JVM-wide.
 */
public final class TrustGate {

  /** The provider's name, first in the JVM's list once installed. */
  public static final String PROVIDER = "AndroidNSSP";

  private static volatile List<X509Certificate> user = Collections.emptyList();
  private static boolean installed;
  private static final AtomicLong refused = new AtomicLong();
  private static final Deque<Map<String, Object>> recent = new ArrayDeque<>();
  private static final int RECENT = 20;

  /** Trust managers per anchor certificate set, built once. */
  private static final Map<List<X509Certificate>, X509ExtendedTrustManager> managers =
      Collections.synchronizedMap(new IdentityHashMap<>());

  private static volatile X509ExtendedTrustManager system;

  private TrustGate() {}

  /**
   * Puts the provider first, so the platform's default trust manager is this one, and makes the
   * default {@code SSLContext} and {@code HttpsURLConnection}'s factory use it. Once; later calls
   * do nothing.
   */
  public static synchronized void install() {
    if (installed) return;
    installed = true;
    Security.insertProviderAt(new NetworkSecurityProvider(), 1);
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {new ConfigTrustManager()}, null);
      SSLContext.setDefault(context);
      HttpsURLConnection.setDefaultSSLSocketFactory(context.getSocketFactory());
    } catch (GeneralSecurityException e) {
      // The provider alone still answers TrustManagerFactory.
    }
  }

  /** The simulated device's user-installed CAs: what a {@code user} trust anchor trusts. */
  public static void userCertificates(List<X509Certificate> certificates) {
    // A new list each time: its manager is cached under that list, so a manager built from the old
    // CAs while they change is cached under the old list and never answers for the new one.
    List<X509Certificate> old = user;
    user = Collections.unmodifiableList(new ArrayList<>(certificates));
    managers.remove(old);
  }

  public static List<X509Certificate> userCertificates() {
    return user;
  }

  /** How many handshakes it failed, and the last few: host, why. */
  public static Map<String, Object> state() {
    Map<String, Object> out = new LinkedHashMap<>();
    List<Object> names = new ArrayList<>();
    for (X509Certificate cert : user) names.add(cert.getSubjectX500Principal().getName());
    out.put("userCertificates", names);
    out.put("refused", refused.get());
    List<Object> last;
    synchronized (recent) {
      last = new ArrayList<>(recent);
    }
    out.put("recent", last);
    return out;
  }

  // ---------------------------------------------------------------------------------------------

  /**
   * Checks [chain] for [host] against [config] ({@code configFor(host)} and its debug overrides).
   * Throws as Android's {@code NetworkSecurityTrustManager} does.
   */
  static List<X509Certificate> check(
      NetworkSecurityConfig config,
      String host,
      X509Certificate[] chain,
      String authType,
      Socket socket,
      SSLEngine engine)
      throws CertificateException {
    if (host == null && !config.domainConfigs.isEmpty()) {
      // As Android's RootTrustManager: without the host, the domain's config cannot be chosen.
      throw new CertificateException(
          "Domain specific configurations require that hostname aware"
              + " checkServerTrusted(X509Certificate[], String, String) is used");
    }
    Config c = config.configFor(host);
    List<Anchor> anchors = new ArrayList<>(c.anchors);
    anchors.addAll(config.debugOverrides);
    // Where sources overlap, Android lets the entry that overrides pins win: try those first, so
    // a CA in both <trust-anchors> and an overriding <debug-overrides> skips the pins.
    anchors.sort(Comparator.comparing((Anchor a) -> !a.overridePins));
    Anchor issuer = null;
    CertificateException last = null;
    for (Anchor anchor : anchors) {
      X509ExtendedTrustManager manager = manager(anchor);
      if (manager == null) continue;
      try {
        if (socket != null) manager.checkServerTrusted(chain, authType, socket);
        else if (engine != null) manager.checkServerTrusted(chain, authType, engine);
        else manager.checkServerTrusted(chain, authType);
        issuer = anchor;
        break;
      } catch (CertificateException e) {
        last = e;
      }
    }
    if (issuer == null) {
      // A failure of the host's name, not of the anchors, keeps its own message.
      if (last != null && last.getMessage() != null && last.getMessage().contains("No subject")) {
        throw last;
      }
      throw refuse(
          host,
          "untrusted",
          new CertificateException(
              new CertPathValidatorException("Trust anchor for certification path not found.")));
    }
    if (!c.pins.isEmpty() && !issuer.overridePins && !expired(c.pinExpiration)) {
      if (!pinned(c.pins, chain, issuer)) {
        throw refuse(host, "pins", new CertificateException("Pin verification failed"));
      }
    }
    return trustedPath(chain, anchorCertificates(issuer));
  }

  private static CertificateException refuse(String host, String why, CertificateException e) {
    refused.incrementAndGet();
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("host", host);
    entry.put("why", why);
    synchronized (recent) {
      recent.addLast(entry);
      while (recent.size() > RECENT) recent.removeFirst();
    }
    return e;
  }

  /** Whether the pin set's {@code expiration} ({@code yyyy-MM-dd}) has passed: pins no longer apply. */
  static boolean expired(String expiration) {
    if (expiration == null) return false;
    try {
      // Android parses the date to its first instant (local midnight) and stops enforcing the
      // pins from then: expired on the date itself, not the day after.
      return !LocalDate.parse(expiration.trim()).isAfter(LocalDate.now());
    } catch (DateTimeParseException e) {
      return false;
    }
  }

  /**
   * Whether a certificate of the trusted path, from [chain]'s leaf to the certificate of [anchor]
   * that issued it, has a pinned SPKI hash, as Android checks the chain it validated. Certificates
   * the server sent but the path does not use, and the anchor's other CAs, do not count.
   */
  static boolean pinned(List<Pin> pins, X509Certificate[] chain, Anchor anchor) {
    for (X509Certificate cert : trustedPath(chain, anchorCertificates(anchor))) {
      byte[] hash = spkiSha256Bytes(cert);
      for (Pin pin : pins) {
        if (!pin.digest.equalsIgnoreCase("SHA-256")) continue;
        // Compared decoded, as Android does: padding ('=') is optional in the config.
        byte[] pinned;
        try {
          pinned = Base64.getDecoder().decode(pin.value.trim());
        } catch (IllegalArgumentException e) {
          continue;
        }
        if (MessageDigest.isEqual(pinned, hash)) return true;
      }
    }
    return false;
  }

  private static List<X509Certificate> anchorCertificates(Anchor anchor) {
    if (anchor.isSystem()) return List.of(system().getAcceptedIssuers());
    if (anchor.isUser()) return user;
    return anchor.certificates;
  }

  /**
   * The path from [chain]'s leaf up to a certificate of [anchors], as PKIX validates it: built by
   * {@link CertPathBuilder} from [chain]'s certificates, so validity, basic constraints and key
   * usage choose among cross-signed intermediates as the validator did. Should no valid path be
   * found (the check that called this has already accepted the chain), the path by issuer name
   * and signature, backtracking until it reaches an anchor; with none, the leaf and the issuers
   * found first.
   */
  static List<X509Certificate> trustedPath(X509Certificate[] chain, List<X509Certificate> anchors) {
    List<X509Certificate> path = new ArrayList<>();
    if (chain.length == 0) return path;
    List<X509Certificate> validated = validatedPath(chain, anchors);
    if (validated != null) return validated;
    path.add(chain[0]);
    if (extend(path, List.of(chain), anchors)) return path;
    // No path reaches an anchor: the greedy one.
    path.subList(1, path.size()).clear();
    X509Certificate next;
    while ((next = first(issuers(path.get(path.size() - 1), List.of(chain)), path)) != null) {
      path.add(next);
    }
    return path;
  }

  /** The PKIX path from [chain]'s leaf to one of [anchors], the anchor included; null if none. */
  private static List<X509Certificate> validatedPath(
      X509Certificate[] chain, List<X509Certificate> anchors) {
    if (anchors.contains(chain[0])) return new ArrayList<>(List.of(chain[0]));
    try {
      java.util.Set<TrustAnchor> trust = new java.util.HashSet<>();
      for (X509Certificate anchor : anchors) trust.add(new TrustAnchor(anchor, null));
      if (trust.isEmpty()) return null;
      X509CertSelector target = new X509CertSelector();
      target.setCertificate(chain[0]);
      PKIXBuilderParameters params = new PKIXBuilderParameters(trust, target);
      params.setRevocationEnabled(false);
      params.addCertStore(
          CertStore.getInstance(
              "Collection", new CollectionCertStoreParameters(List.of(chain))));
      PKIXCertPathBuilderResult result =
          (PKIXCertPathBuilderResult) CertPathBuilder.getInstance("PKIX").build(params);
      List<X509Certificate> path = new ArrayList<>();
      for (java.security.cert.Certificate cert : result.getCertPath().getCertificates()) {
        path.add((X509Certificate) cert);
      }
      path.add(result.getTrustAnchor().getTrustedCert());
      return path;
    } catch (java.security.GeneralSecurityException e) {
      return null;
    }
  }

  /** Extends [path] (ending in a certificate not yet anchored) until an anchor; false if none. */
  private static boolean extend(
      List<X509Certificate> path, List<X509Certificate> chain, List<X509Certificate> anchors) {
    X509Certificate last = path.get(path.size() - 1);
    if (anchors.contains(last)) return true;
    List<X509Certificate> anchoring = issuers(last, anchors);
    if (!anchoring.isEmpty()) {
      path.add(anchoring.get(0));
      return true;
    }
    if (path.size() > chain.size()) return false;
    for (X509Certificate next : issuers(last, chain)) {
      if (path.contains(next)) continue;
      path.add(next);
      if (extend(path, chain, anchors)) return true;
      path.remove(path.size() - 1);
    }
    return false;
  }

  private static X509Certificate first(List<X509Certificate> candidates, List<X509Certificate> not) {
    for (X509Certificate c : candidates) if (!not.contains(c)) return c;
    return null;
  }

  /** The certificates of [candidates] that issued [cert]: by name, and by signature. */
  private static List<X509Certificate> issuers(
      X509Certificate cert, List<X509Certificate> candidates) {
    List<X509Certificate> out = new ArrayList<>();
    for (X509Certificate candidate : candidates) {
      if (candidate.equals(cert)
          || !candidate.getSubjectX500Principal().equals(cert.getIssuerX500Principal())) {
        continue;
      }
      try {
        cert.verify(candidate.getPublicKey());
        out.add(candidate);
      } catch (java.security.GeneralSecurityException e) {
        // Same name, another key.
      }
    }
    return out;
  }

  /** The base64 SHA-256 of [cert]'s SubjectPublicKeyInfo: what a {@code <pin>} holds. */
  public static String spkiSha256(X509Certificate cert) {
    return Base64.getEncoder().encodeToString(spkiSha256Bytes(cert));
  }

  private static byte[] spkiSha256Bytes(X509Certificate cert) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static X509ExtendedTrustManager manager(Anchor anchor) {
    if (anchor.isSystem()) return system();
    if (anchor.isUser()) {
      List<X509Certificate> current = user;
      if (current.isEmpty()) return null;
      X509ExtendedTrustManager m = managers.computeIfAbsent(current, TrustGate::fromCertificates);
      // Replaced while it was built: the old list's manager must not stay cached.
      if (current != user) managers.remove(current);
      return m;
    }
    if (anchor.certificates.isEmpty()) return null;
    return managers.computeIfAbsent(anchor.certificates, TrustGate::fromCertificates);
  }

  /** The JVM's own default trust manager, from SunJSSE: this provider is first and not asked. */
  static X509ExtendedTrustManager system() {
    X509ExtendedTrustManager m = system;
    if (m == null) system = m = jsse(null);
    return m;
  }

  private static X509ExtendedTrustManager fromCertificates(List<X509Certificate> certificates) {
    try {
      KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
      store.load(null, null);
      int i = 0;
      for (X509Certificate cert : certificates) store.setCertificateEntry("anchor-" + i++, cert);
      return jsse(store);
    } catch (GeneralSecurityException | java.io.IOException e) {
      throw new IllegalStateException("could not hold the trust anchors: " + e, e);
    }
  }

  private static X509ExtendedTrustManager jsse(KeyStore store) {
    try {
      TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX", "SunJSSE");
      factory.init(store);
      for (TrustManager manager : factory.getTrustManagers()) {
        if (manager instanceof X509ExtendedTrustManager) return (X509ExtendedTrustManager) manager;
      }
      throw new IllegalStateException("SunJSSE has no X509ExtendedTrustManager");
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String host(Socket socket) {
    if (socket instanceof SSLSocket) {
      SSLSession session = ((SSLSocket) socket).getHandshakeSession();
      if (session != null && session.getPeerHost() != null) return session.getPeerHost();
    }
    return socket == null || socket.getInetAddress() == null
        ? null
        : socket.getInetAddress().getHostName();
  }

  private static String host(SSLEngine engine) {
    SSLSession session = engine.getHandshakeSession();
    if (session != null && session.getPeerHost() != null) return session.getPeerHost();
    return engine.getPeerHost();
  }

  /**
   * The platform's default trust manager: the app's config for the app's handshakes, the JVM's
   * roots for everything else. Public, so that {@code X509TrustManagerExtensions} (another package,
   * no {@code setAccessible}) can call the host-aware {@code checkServerTrusted} by reflection.
   */
  public static final class ConfigTrustManager extends X509ExtendedTrustManager {

    /** The config that applies now, or null for the JVM's roots. */
    private static NetworkSecurityConfig applies() {
      NetworkSecurityConfig config = CleartextGate.config();
      if (config == null || !CleartextGate.enforcing() || !CleartextGate.fromApp()) return null;
      return config;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      NetworkSecurityConfig config = applies();
      if (config == null) system().checkServerTrusted(chain, authType, socket);
      else check(config, host(socket), chain, authType, socket, null);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      NetworkSecurityConfig config = applies();
      if (config == null) system().checkServerTrusted(chain, authType, engine);
      else check(config, host(engine), chain, authType, null, engine);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      NetworkSecurityConfig config = applies();
      if (config == null) system().checkServerTrusted(chain, authType);
      else check(config, null, chain, authType, null, null);
    }

    /**
     * Android's {@code RootTrustManager.checkServerTrusted(chain, authType, host)}, which {@code
     * android.net.http.X509TrustManagerExtensions} (and OkHttp's Android chain cleaner) find by
     * reflection: checks [chain] for [host], and answers the path it validated, from the leaf to
     * its trust anchor, whether or not the server sent the anchor.
     */
    public List<X509Certificate> checkServerTrusted(
        X509Certificate[] chain, String authType, String host) throws CertificateException {
      NetworkSecurityConfig config = applies();
      if (config == null) {
        X509ExtendedTrustManager system = system();
        system.checkServerTrusted(chain, authType);
        return trustedPath(chain, List.of(system.getAcceptedIssuers()));
      }
      return check(config, host, chain, authType, null, null);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      system().checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      system().checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      system().checkClientTrusted(chain, authType);
    }

    /**
     * The JVM's roots plus every CA the config's anchors hold (resources, and the user's CAs where
     * a {@code user} anchor names them): what a chain cleaner, like OkHttp's for {@code
     * CertificatePinner}, needs to find the root of a chain this manager trusts.
     */
    @Override
    public X509Certificate[] getAcceptedIssuers() {
      NetworkSecurityConfig config = CleartextGate.config();
      X509Certificate[] system = system().getAcceptedIssuers();
      if (config == null || !CleartextGate.enforcing()) return system;
      java.util.LinkedHashSet<X509Certificate> issuers = new java.util.LinkedHashSet<>();
      issuers.addAll(List.of(system));
      List<Anchor> anchors = new ArrayList<>(config.base.anchors);
      for (NetworkSecurityConfig.Config c : config.domainConfigs) anchors.addAll(c.anchors);
      anchors.addAll(config.debugOverrides);
      for (Anchor anchor : anchors) {
        if (!anchor.isSystem()) issuers.addAll(anchorCertificates(anchor));
      }
      return issuers.toArray(new X509Certificate[0]);
    }
  }

  /**
   * {@code TrustManagerFactory} {@code PKIX} and {@code SunX509}: with no {@code KeyStore} (the
   * platform's default), {@link ConfigTrustManager}; with the app's own, SunJSSE's over it, as on
   * Android, where a store the app chose bypasses the config.
   */
  static final class Factory extends TrustManagerFactorySpi {
    private TrustManager[] managers;

    @Override
    protected void engineInit(KeyStore store) {
      managers =
          new TrustManager[] {store == null ? new ConfigTrustManager() : jsse(store)};
    }

    @Override
    protected void engineInit(ManagerFactoryParameters spec) {
      throw new UnsupportedOperationException(
          "ManagerFactoryParameters: use TrustManagerFactory.getInstance(\"PKIX\", \"SunJSSE\")");
    }

    @Override
    protected TrustManager[] engineGetTrustManagers() {
      if (managers == null) throw new IllegalStateException("TrustManagerFactory is not initialized");
      return managers.clone();
    }
  }

  private static final class NetworkSecurityProvider extends Provider {
    NetworkSecurityProvider() {
      super(PROVIDER, "1.0", "The app's network security config's trust anchors and pins");
      for (String algorithm : new String[] {"PKIX", "SunX509"}) {
        putService(
            new Service(
                this,
                "TrustManagerFactory",
                algorithm,
                Factory.class.getName(),
                algorithm.equals("PKIX") ? List.of("X509", "X.509") : null,
                null) {
              @Override
              public Object newInstance(Object parameter) {
                return new Factory();
              }
            });
      }
    }
  }

  /** {@link X509TrustManager} the default factory gives now, for tests. */
  static X509TrustManager platformDefault() throws GeneralSecurityException {
    TrustManagerFactory factory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init((KeyStore) null);
    return (X509TrustManager) factory.getTrustManagers()[0];
  }
}

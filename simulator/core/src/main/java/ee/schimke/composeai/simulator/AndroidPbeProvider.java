package ee.schimke.composeai.simulator;

import java.security.Provider;
import java.security.Security;
import java.util.Locale;
import java.util.Map;

/**
 * Password-based encryption as a device does it: Bouncy Castle's, ahead of the JDK's.
 *
 * <p>On a device no provider before {@code BC} offers a {@code PBE*} algorithm, so {@code
 * Cipher.getInstance("PBEWithMD5AndDES")} is Bouncy Castle's. On the simulator's JDK it was
 * SunJCE's, which also refuses any salt that is not 8 bytes long ({@code
 * InvalidAlgorithmParameterException: Salt must be 8 bytes long}). Bouncy Castle takes a salt of
 * any length, and apps rely on that: Pocket Casts salts its settings with the {@code ANDROID_ID}'s
 * 16 characters and stopped in {@code Application.onCreate()}.
 *
 * <p>This provider carries Bouncy Castle's PKCS #5 v1.5 ({@code PBES1}) ciphers and key
 * factories, {@code PBEWith{MD2,MD5,SHA1}And{DES,RC2}}, their aliases (OIDs among them) included,
 * and goes first, so a key and the cipher it is used with are both Bouncy Castle's. Only these:
 * the JDK's own PKCS #12 key store decrypts with SunJCE's {@code PBEWithHmacSHA256AndAES_256} and
 * {@code PBEWithSHA1AndRC2_40}, from SunJCE keys, and taking those as well broke the JDK's trust
 * store ({@code failed to decrypt safe contents entry}). Every other algorithm stays where it was.
 * Bouncy Castle is on the class path through Robolectric and is reached reflectively; without it
 * nothing is installed.
 */
public final class AndroidPbeProvider extends Provider {

  static final String NAME = "AndroidPbe";

  private static final String BC = "org.bouncycastle.jce.provider.BouncyCastleProvider";

  private static final String[] TYPES = {"Cipher", "SecretKeyFactory"};

  /** PKCS #5 v1.5's schemes, as Bouncy Castle names them; SunJCE salts these with 8 bytes only. */
  private static final java.util.Set<String> PBES1 =
      java.util.Set.of(
          "PBEWITHMD2ANDDES",
          "PBEWITHMD5ANDDES",
          "PBEWITHSHA1ANDDES",
          "PBEWITHMD2ANDRC2",
          "PBEWITHMD5ANDRC2",
          "PBEWITHSHA1ANDRC2");

  /** Adds the provider once, first, before the application's {@code onCreate()}. */
  static synchronized void install() {
    if (Security.getProvider(NAME) != null) return;
    Provider bc = bouncyCastle();
    if (bc == null) return;
    Security.insertProviderAt(new AndroidPbeProvider(bc), 1);
  }

  private static Provider bouncyCastle() {
    Provider installed = Security.getProvider("BC");
    if (installed != null && installed.getClass().getName().equals(BC)) return installed;
    try {
      return (Provider)
          Class.forName(BC, true, AndroidPbeProvider.class.getClassLoader())
              .getDeclaredConstructor()
              .newInstance();
    } catch (ReflectiveOperationException | LinkageError e) {
      return null;
    }
  }

  AndroidPbeProvider(Provider bc) {
    super(NAME, "1.0", "Bouncy Castle's password-based encryption, first, as on a device");
    for (Map.Entry<Object, Object> entry : bc.entrySet()) {
      if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String value)) {
        continue;
      }
      if (pbe(key, value)) put(key, value);
    }
  }

  /**
   * Whether {@code key} of Bouncy Castle's table is a PBES1 service of a {@code Cipher} or {@code
   * SecretKeyFactory}: its class ({@code Cipher.PBEWITHMD5ANDDES}), an attribute of it ({@code
   * Cipher.PBEWITHMD5ANDDES SupportedKeyFormats}) or an alias of one ({@code
   * Alg.Alias.Cipher.1.2.840.113549.1.5.3}).
   */
  static boolean pbe(String key, String value) {
    boolean alias = key.startsWith("Alg.Alias.");
    String rest = alias ? key.substring("Alg.Alias.".length()) : key;
    for (String type : TYPES) {
      if (!rest.startsWith(type + ".")) continue;
      String name = alias ? value : rest.substring(type.length() + 1);
      int space = name.indexOf(' ');
      if (space >= 0) name = name.substring(0, space);
      return PBES1.contains(name.toUpperCase(Locale.ROOT));
    }
    return false;
  }
}

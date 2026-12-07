package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.PBEParameterSpec;
import org.junit.Before;
import org.junit.Test;

public class AndroidPbeProviderTest {

  @Before
  public void install() {
    AndroidPbeProvider.install();
  }

  /** Pocket Casts' settings: PBEWithMD5AndDES salted with a 16-character ANDROID_ID. */
  @Test
  public void pbeWithMd5AndDesTakesASixteenByteSaltAsOnADevice() throws Exception {
    byte[] salt = "c4a9f0e1b2d37a8e".getBytes(StandardCharsets.UTF_8);
    SecretKey key =
        SecretKeyFactory.getInstance("PBEWithMD5AndDES")
            .generateSecret(new PBEKeySpec("secret".toCharArray()));
    Cipher encrypt = Cipher.getInstance("PBEWithMD5AndDES");
    encrypt.init(Cipher.ENCRYPT_MODE, key, new PBEParameterSpec(salt, 20));
    byte[] sealed = encrypt.doFinal("hello".getBytes(StandardCharsets.UTF_8));
    Cipher decrypt = Cipher.getInstance("PBEWithMD5AndDES");
    decrypt.init(Cipher.DECRYPT_MODE, key, new PBEParameterSpec(salt, 20));

    assertEquals("hello", new String(decrypt.doFinal(sealed), StandardCharsets.UTF_8));
    assertEquals(AndroidPbeProvider.NAME, encrypt.getProvider().getName());
  }

  /** What the JDK's PKCS #12 key store decrypts its entries with stays SunJCE's. */
  @Test
  public void theJdksPkcs12CiphersStaySunJces() throws Exception {
    assertEquals(
        "SunJCE", Cipher.getInstance("PBEWithHmacSHA256AndAES_256").getProvider().getName());
    assertEquals("SunJCE", Cipher.getInstance("PBEWithSHA1AndRC2_40").getProvider().getName());
    assertEquals(
        "SunJCE",
        SecretKeyFactory.getInstance("PBEWithHmacSHA256AndAES_256").getProvider().getName());
  }

  /** A PKCS #12 store with encrypted entries, the shape of the JVM's own trust store, still opens. */
  @Test
  public void aPkcs12StoreStillOpens() throws Exception {
    java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
    store.load(null, null);
    SecretKey secret = new javax.crypto.spec.SecretKeySpec(new byte[16], "AES");
    char[] password = "changeit".toCharArray();
    store.setEntry(
        "k",
        new java.security.KeyStore.SecretKeyEntry(secret),
        new java.security.KeyStore.PasswordProtection(password));
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    store.store(out, password);
    java.security.KeyStore loaded = java.security.KeyStore.getInstance("PKCS12");
    loaded.load(new java.io.ByteArrayInputStream(out.toByteArray()), password);

    assertEquals(secret, loaded.getKey("k", password));
  }

  @Test
  public void onlyPbeServicesAreTaken() throws Exception {
    assertEquals("SunJCE", Cipher.getInstance("AES/GCM/NoPadding").getProvider().getName());
    assertTrue(AndroidPbeProvider.pbe("Cipher.PBEWITHMD5ANDDES", "x"));
    assertTrue(AndroidPbeProvider.pbe("Cipher.PBEWITHMD5ANDDES SupportedKeyFormats", "RAW"));
    assertTrue(AndroidPbeProvider.pbe("Alg.Alias.Cipher.1.2.840.113549.1.5.3", "PBEWITHMD5ANDDES"));
    assertFalse(AndroidPbeProvider.pbe("Cipher.AES", "x"));
    assertFalse(AndroidPbeProvider.pbe("Alg.Alias.Cipher.2.16.840.1.101.3.4.1.2", "AES"));
    assertFalse(AndroidPbeProvider.pbe("SecretKeyFactory.PBKDF2WITHHMACSHA1", "x"));
    assertFalse(AndroidPbeProvider.pbe("Cipher.PBEWITHSHA256AND256BITAES-CBC-BC", "x"));
    assertFalse(AndroidPbeProvider.pbe("Alg.Alias.AlgorithmParameters.PBEWITHSHA1ANDRC2", "PKCS12PBE"));
    assertFalse(AndroidPbeProvider.pbe("Mac.PBEWITHHMACSHA256", "x"));
    assertFalse(AndroidPbeProvider.pbe("KeyStore.PKCS12-DEF", "x"));
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.ProviderException;
import java.util.Arrays;
import java.util.List;
import javax.crypto.KeyGenerator;
import org.junit.After;
import org.junit.Test;

/** Unit tests for Android 13 (API 33) through Android 17 (API 37) fidelity rules. */
public class Api33To37BehaviorUnitTest {

  @After
  public void resetKeystore() {
    AndroidKeyStoreProvider.testKeyLimit = -1;
    AndroidKeyStoreProvider.forgetAll();
  }

  @Test
  public void bodySensorsBackgroundTwoStepRequiresTargetSdk33() {
    List<String> manifest =
        Arrays.asList(PermissionModel.BODY_SENSORS, PermissionModel.BODY_SENSORS_BACKGROUND);
    PermissionModel target33 =
        new PermissionModel(manifest, PermissionModel::isPlatformRuntime, 33, 33);
    List<PermissionModel.Decision> d33 =
        target33.triage(new String[] {PermissionModel.BODY_SENSORS, PermissionModel.BODY_SENSORS_BACKGROUND});
    assertEquals(PermissionModel.How.IGNORED, d33.get(0).how);
    assertEquals(PermissionModel.How.IGNORED, d33.get(1).how);

    PermissionModel target32 =
        new PermissionModel(manifest, PermissionModel::isPlatformRuntime, 33, 32);
    List<PermissionModel.Decision> d32 =
        target32.triage(new String[] {PermissionModel.BODY_SENSORS, PermissionModel.BODY_SENSORS_BACKGROUND});
    assertEquals(PermissionModel.How.DIALOG, d32.get(0).how);
    assertEquals(PermissionModel.How.DIALOG, d32.get(1).how);
  }

  @Test
  public void localNetworkTargetClassificationMatchesApi37Rules() throws Exception {
    assertTrue(AppSockets.isLocalNetworkTarget(InetAddress.getByName("192.168.1.10"), 8080));
    assertTrue(AppSockets.isLocalNetworkTarget(InetAddress.getByName("10.0.0.5"), 443));
    assertTrue(AppSockets.isLocalNetworkTarget(InetAddress.getByName("172.16.0.2"), 80));
    assertTrue(AppSockets.isLocalNetworkTarget(InetAddress.getByName("169.254.1.2"), 5353));
    assertTrue(AppSockets.isLocalNetworkTarget(InetAddress.getByName("100.64.0.1"), 9000));
    assertTrue(AppSockets.isLocalNetworkTarget(InetAddress.getByName("224.0.0.251"), 5353));
    assertTrue(AppSockets.isLocalNetworkTarget(InetAddress.getByName("255.255.255.255"), 9999));
    assertTrue(AppSockets.isLocalNetworkTarget(InetAddress.getByName("fd00::1"), 8080));

    // Loopback, DNS (port 53), and public internet addresses do not require ACCESS_LOCAL_NETWORK.
    assertFalse(AppSockets.isLocalNetworkTarget(InetAddress.getByName("127.0.0.1"), 8080));
    assertFalse(AppSockets.isLocalNetworkTarget(InetAddress.getByName("::1"), 8080));
    assertFalse(AppSockets.isLocalNetworkTarget(InetAddress.getByName("192.168.1.1"), 53));
    assertFalse(AppSockets.isLocalNetworkTarget(InetAddress.getByName("8.8.8.8"), 443));
  }

  @Test
  public void androidKeyStoreEnforcesApi37KeyLimitsAndAllowsAliasOverwrite() throws Exception {
    assertEquals(Integer.MAX_VALUE, AndroidKeyStoreProvider.keyLimit(36, 36, false));
    assertEquals(50_000, AndroidKeyStoreProvider.keyLimit(37, 37, false));
    assertEquals(200_000, AndroidKeyStoreProvider.keyLimit(37, 36, false));
    assertEquals(200_000, AndroidKeyStoreProvider.keyLimit(37, 37, true));

    AndroidKeyStoreProvider.install();
    AndroidKeyStoreProvider.forgetAll();
    AndroidKeyStoreProvider.testKeyLimit = 2;

    KeyGenerator gen = KeyGenerator.getInstance("AES", "AndroidKeyStore");
    gen.init(new AndroidKeyStoreProviderTest.Spec("k1", 256));
    gen.generateKey();
    gen.init(new AndroidKeyStoreProviderTest.Spec("k2", 256));
    gen.generateKey();

    // Overwriting an existing alias stays within the limit.
    gen.init(new AndroidKeyStoreProviderTest.Spec("k1", 256));
    gen.generateKey();

    // Generating a new alias beyond the limit fails.
    gen.init(new AndroidKeyStoreProviderTest.Spec("k3", 256));
    ProviderException pe = assertThrows(ProviderException.class, gen::generateKey);
    assertTrue(pe.getCause() instanceof KeyStoreException);

    // Deleting one frees a slot.
    KeyStore store = KeyStore.getInstance("AndroidKeyStore");
    store.load(null);
    store.deleteEntry("k2");
    gen.init(new AndroidKeyStoreProviderTest.Spec("k3", 256));
    gen.generateKey();
  }
}

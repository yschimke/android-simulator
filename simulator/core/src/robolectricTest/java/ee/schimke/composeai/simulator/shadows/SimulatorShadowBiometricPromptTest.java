package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertSame;

import android.app.Application;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.os.Looper;
import java.security.Signature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBiometricPrompt;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowBiometricPrompt.class)
public class SimulatorShadowBiometricPromptTest {

  @Test
  public void aSuccessCarriesTheCryptoObjectThePromptWasGiven() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    BiometricPrompt prompt =
        new BiometricPrompt.Builder(app)
            .setTitle("Unlock")
            .setNegativeButton("Cancel", app.getMainExecutor(), (d, w) -> {})
            .build();
    BiometricPrompt.CryptoObject crypto =
        new BiometricPrompt.CryptoObject(Signature.getInstance("SHA256withRSA"));
    BiometricPrompt.CryptoObject[] got = new BiometricPrompt.CryptoObject[1];
    prompt.authenticate(
        crypto,
        new CancellationSignal(),
        app.getMainExecutor(),
        new BiometricPrompt.AuthenticationCallback() {
          @Override
          public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
            got[0] = result.getCryptoObject();
          }
        });

    ShadowBiometricPrompt.authenticateCurrentSessionSuccessfully();
    Shadows.shadowOf(Looper.getMainLooper()).idle();

    assertSame(crypto, got[0]);
  }
}

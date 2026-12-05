package ee.schimke.composeai.simulator.shadows;

import android.hardware.biometrics.BiometricPrompt;
import android.hardware.biometrics.BiometricPrompt.AuthenticationCallback;
import android.hardware.biometrics.BiometricPrompt.AuthenticationResult;
import android.hardware.biometrics.BiometricPrompt.CryptoObject;
import android.os.CancellationSignal;
import java.lang.reflect.Constructor;
import java.util.concurrent.Executor;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowBiometricPrompt;

/**
 * A biometric prompt that authenticates a {@link CryptoObject} hands it back with the result, as
 * on a device: the cipher, signature or MAC the app passed in, now usable.
 *
 * <p>Robolectric's shadow keeps the callback but not the crypto object, so {@code
 * getCryptoObject()} was null on success: Aegis's biometric unlock wraps its vault key with the
 * cipher it gets back, and crashed setting it up. androidx.biometric goes through this prompt on
 * API 28+, and unwraps the same object.
 */
@Implements(value = BiometricPrompt.class, minSdk = 28)
public class SimulatorShadowBiometricPrompt extends ShadowBiometricPrompt {

  @Implementation
  @Override
  protected void authenticate(
      CryptoObject crypto,
      CancellationSignal cancel,
      Executor executor,
      AuthenticationCallback callback) {
    super.authenticate(crypto, cancel, executor, withCrypto(crypto, callback));
  }

  /** [callback], told of a success with [crypto] in the result when the result has none. */
  static AuthenticationCallback withCrypto(CryptoObject crypto, AuthenticationCallback callback) {
    return new AuthenticationCallback() {
      @Override
      public void onAuthenticationError(int errorCode, CharSequence errString) {
        callback.onAuthenticationError(errorCode, errString);
      }

      @Override
      public void onAuthenticationHelp(int helpCode, CharSequence helpString) {
        callback.onAuthenticationHelp(helpCode, helpString);
      }

      @Override
      public void onAuthenticationSucceeded(AuthenticationResult result) {
        callback.onAuthenticationSucceeded(
            result.getCryptoObject() == null ? resultWith(crypto, result) : result);
      }

      @Override
      public void onAuthenticationFailed() {
        callback.onAuthenticationFailed();
      }
    };
  }

  /**
   * [result] with [crypto]: through its hidden constructor, {@code (CryptoObject, int
   * authenticationType)} since API 30, and with the user and identifier before then.
   */
  static AuthenticationResult resultWith(CryptoObject crypto, AuthenticationResult result) {
    int type = authenticationType(result);
    for (Constructor<?> constructor : AuthenticationResult.class.getDeclaredConstructors()) {
      Class<?>[] parameters = constructor.getParameterTypes();
      if (parameters.length == 0 || parameters[0] != CryptoObject.class) continue;
      Object[] args = new Object[parameters.length];
      args[0] = crypto;
      for (int i = 1; i < parameters.length; i++) {
        if (parameters[i] == int.class) args[i] = i == parameters.length - 1 ? type : 0;
      }
      try {
        constructor.setAccessible(true);
        return (AuthenticationResult) constructor.newInstance(args);
      } catch (ReflectiveOperationException | IllegalArgumentException e) {
        // The next constructor.
      }
    }
    return result;
  }

  private static int authenticationType(AuthenticationResult result) {
    try {
      return (int) AuthenticationResult.class.getMethod("getAuthenticationType").invoke(result);
    } catch (ReflectiveOperationException e) {
      return 2; // AUTHENTICATION_RESULT_TYPE_BIOMETRIC
    }
  }
}

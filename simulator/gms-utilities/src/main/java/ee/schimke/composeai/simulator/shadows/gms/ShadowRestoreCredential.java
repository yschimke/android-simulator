package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.utilities.RestoreCredentialSim;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.auth.blockstore.restorecredential.RestoreCredential}
 * returning a simulated {@code RestoreCredentialClient} backed by {@link RestoreCredentialSim}.
 * Kotlin's {@code @JvmStatic} {@code getRestoreCredentialClient} is a static method of the class.
 */
@Implements(className = ShadowRestoreCredential.RESTORE_CREDENTIAL, isInAndroidSdk = false)
public class ShadowRestoreCredential {

  public static final String RESTORE_CREDENTIAL =
      "com.google.android.gms.auth.blockstore.restorecredential.RestoreCredential";
  private static final String CLIENT =
      "com.google.android.gms.auth.blockstore.restorecredential.RestoreCredentialClient";

  @Implementation
  protected static @ClassName(CLIENT) Object getRestoreCredentialClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowRestoreCredential.class.getClassLoader();
    String pkg = null;
    if (context != null) {
      try {
        pkg = context.getPackageName();
      } catch (RuntimeException ignored) {
      }
    }
    return RestoreCredentialSim.getOrCreate().createClient(loader, pkg);
  }
}

package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.utilities.ProviderInstallerSim;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.security.ProviderInstaller} routing {@code
 * installIfNeeded} and {@code installIfNeededAsync} to {@link ProviderInstallerSim}.
 */
@Implements(className = ShadowProviderInstaller.PROVIDER_INSTALLER, isInAndroidSdk = false)
public class ShadowProviderInstaller {

  public static final String PROVIDER_INSTALLER =
      "com.google.android.gms.security.ProviderInstaller";
  private static final String LISTENER =
      "com.google.android.gms.security.ProviderInstaller$ProviderInstallListener";

  @Implementation
  protected static void installIfNeeded(Context context) {
    ClassLoader loader =
        context != null
            ? context.getClassLoader()
            : ShadowProviderInstaller.class.getClassLoader();
    ProviderInstallerSim.getOrCreate().installIfNeeded(loader);
  }

  @Implementation
  protected static void installIfNeededAsync(
      Context context, @ClassName(LISTENER) Object listener) {
    ClassLoader loader =
        context != null
            ? context.getClassLoader()
            : ShadowProviderInstaller.class.getClassLoader();
    ProviderInstallerSim.getOrCreate().installIfNeededAsync(loader, listener);
  }
}

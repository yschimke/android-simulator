package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.SoLoaderHost;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Facebook's SoLoader ({@code com.facebook.soloader.SoLoader}) loading through the JVM, by name:
 * {@link SoLoaderHost} does the work. A converted APK's SoLoader already calls it, whatever R8
 * named its methods; this covers conversions from before that rewrite.
 */
@Implements(className = SoLoaderHost.SO_LOADER, isInAndroidSdk = false)
public final class ShadowSoLoader {

  public static final String SO_LOADER = SoLoaderHost.SO_LOADER;

  private ShadowSoLoader() {}

  @Implementation
  protected static boolean loadLibrary(String shortName) {
    return SoLoaderHost.loadLibrary(shortName, 0);
  }

  @Implementation
  protected static boolean loadLibrary(String shortName, int flags) {
    return SoLoaderHost.loadLibrary(shortName, flags);
  }
}

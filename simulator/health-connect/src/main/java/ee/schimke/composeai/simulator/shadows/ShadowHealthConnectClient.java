package ee.schimke.composeai.simulator.shadows;

import android.content.Context;
import ee.schimke.composeai.simulator.healthconnect.HealthConnectSim;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for Jetpack {@code androidx.health.connect.client.HealthConnectClient} and its Kotlin
 * {@code Companion}, returning simulated SDK status and a simulated {@code HealthConnectClient}
 * backed by {@link HealthConnectSim}.
 */
@Implements(className = ShadowHealthConnectClient.HEALTH_CONNECT_CLIENT, isInAndroidSdk = false)
public class ShadowHealthConnectClient {

  public static final String HEALTH_CONNECT_CLIENT =
      "androidx.health.connect.client.HealthConnectClient";
  public static final String COMPANION =
      "androidx.health.connect.client.HealthConnectClient$Companion";

  @Implementation
  protected static int getSdkStatus(Context context) {
    return HealthConnectSim.getOrCreate().getSdkStatus();
  }

  @Implementation
  protected static int getSdkStatus(Context context, String providerPackageName) {
    return HealthConnectSim.getOrCreate().getSdkStatus();
  }

  @Implementation
  protected static @ClassName(HEALTH_CONNECT_CLIENT) Object getOrCreate(Context context) {
    return createClient(context);
  }

  @Implementation
  protected static @ClassName(HEALTH_CONNECT_CLIENT) Object getOrCreate(
      Context context, String providerPackageName) {
    return createClient(context);
  }

  private static Object createClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowHealthConnectClient.class.getClassLoader();
    return HealthConnectSim.getOrCreate().createJetpackClient(loader);
  }

  @Implements(className = ShadowHealthConnectClient.COMPANION, isInAndroidSdk = false)
  public static class Companion {

    @Implementation
    protected int getSdkStatus(Context context) {
      return HealthConnectSim.getOrCreate().getSdkStatus();
    }

    @Implementation
    protected int getSdkStatus(Context context, String providerPackageName) {
      return HealthConnectSim.getOrCreate().getSdkStatus();
    }

    @Implementation
    protected @ClassName(HEALTH_CONNECT_CLIENT) Object getOrCreate(Context context) {
      return createClient(context);
    }

    @Implementation
    protected @ClassName(HEALTH_CONNECT_CLIENT) Object getOrCreate(
        Context context, String providerPackageName) {
      return createClient(context);
    }
  }
}

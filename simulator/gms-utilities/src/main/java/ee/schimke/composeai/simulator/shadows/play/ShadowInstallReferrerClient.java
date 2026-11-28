package ee.schimke.composeai.simulator.shadows.play;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.utilities.InstallReferrerSim;
import java.lang.reflect.Constructor;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.android.installreferrer.api.InstallReferrerClient} and its {@code Builder},
 * returning a simulated client backed by {@link InstallReferrerSim}.
 */
@Implements(
    className = ShadowInstallReferrerClient.INSTALL_REFERRER_CLIENT,
    isInAndroidSdk = false)
public class ShadowInstallReferrerClient {

  public static final String INSTALL_REFERRER_CLIENT =
      "com.android.installreferrer.api.InstallReferrerClient";
  public static final String BUILDER =
      "com.android.installreferrer.api.InstallReferrerClient$Builder";

  @Implementation
  protected static @ClassName(BUILDER) Object newBuilder(Context context) {
    ClassLoader loader =
        context != null
            ? context.getClassLoader()
            : ShadowInstallReferrerClient.class.getClassLoader();
    Object builder = instantiateBuilder(loader, context);
    InstallReferrerSim.getOrCreate().recordBuilderContext(builder, context);
    return builder;
  }

  private static Object instantiateBuilder(ClassLoader loader, Context context) {
    try {
      Class<?> builderClass = Class.forName(BUILDER, false, loader);
      try {
        Constructor<?> ctor = builderClass.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        return ctor.newInstance(context);
      } catch (NoSuchMethodException ignored) {
        Constructor<?> ctor = builderClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
      }
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Failed to instantiate InstallReferrerClient.Builder", e);
    }
  }

  /** Shadow for {@code com.android.installreferrer.api.InstallReferrerClient$Builder}. */
  @Implements(className = ShadowInstallReferrerClient.BUILDER, isInAndroidSdk = false)
  public static class ShadowBuilder {

    @RealObject private Object realBuilder;

    @Implementation
    protected @ClassName(INSTALL_REFERRER_CLIENT) Object build() {
      InstallReferrerSim sim = InstallReferrerSim.getOrCreate();
      Context ctx = sim.contextForBuilder(realBuilder);
      return sim.createClient(ctx);
    }
  }
}

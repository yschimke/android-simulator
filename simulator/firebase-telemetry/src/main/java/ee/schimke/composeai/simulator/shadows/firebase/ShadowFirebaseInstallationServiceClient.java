package ee.schimke.composeai.simulator.shadows.firebase;

import ee.schimke.composeai.simulator.firebase.FirebaseBackend;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Lightweight Robolectric shadow for the client {@code FirebaseInstallations} registers the app
 * with: it registers here, so {@code getId()} and {@code getToken()} answer without a real
 * installation, unless {@link FirebaseBackend#live()}. Inert when an app does not bundle {@code
 * firebase-installations}.
 */
@Implements(className = ShadowFirebaseInstallationServiceClient.TARGET, isInAndroidSdk = false)
public class ShadowFirebaseInstallationServiceClient {

  public static final String TARGET =
      "com.google.firebase.installations.remote.FirebaseInstallationServiceClient";

  @RealObject private Object realObject;

  @Implementation
  protected Object createFirebaseInstallation(
      String apiKey, String fid, String projectId, String appId, String iidToken) {
    if (!FirebaseBackend.live()) return FirebaseBackend.createInstallation(fid, loader());
    return real("createFirebaseInstallation", apiKey, fid, projectId, appId, iidToken);
  }

  @Implementation
  protected void deleteFirebaseInstallation(
      String apiKey, String fid, String projectId, String refreshToken) {
    if (FirebaseBackend.live()) {
      real("deleteFirebaseInstallation", apiKey, fid, projectId, refreshToken);
    }
  }

  @Implementation
  protected Object generateAuthToken(
      String apiKey, String fid, String projectId, String refreshToken) {
    if (!FirebaseBackend.live()) return FirebaseBackend.installationToken(loader());
    return real("generateAuthToken", apiKey, fid, projectId, refreshToken);
  }

  private ClassLoader loader() {
    return realObject.getClass().getClassLoader();
  }

  private Object real(String method, String... args) {
    ClassParameter<?>[] params = new ClassParameter<?>[args.length];
    for (int i = 0; i < args.length; i++) params[i] = ClassParameter.from(String.class, args[i]);
    return Shadow.directlyOn(realObject, TARGET, method, params);
  }
}

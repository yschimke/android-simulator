package ee.schimke.composeai.simulator.shadows.firebase;

import ee.schimke.composeai.simulator.firebase.FirebaseBackend;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Lightweight Robolectric shadow for {@code CctTransportBackend}, the uploader Firebase's telemetry
 * (Crashlytics, Sessions, Performance, Cloud Messaging) shares: takes each batch without sending it,
 * unless {@link FirebaseBackend#live()}. Inert when an app does not bundle it.
 */
@Implements(className = ShadowCctTransportBackend.TARGET, isInAndroidSdk = false)
public class ShadowCctTransportBackend {

  public static final String TARGET = "com.google.android.datatransport.cct.CctTransportBackend";
  private static final String REQUEST =
      "com.google.android.datatransport.runtime.backends.BackendRequest";

  @RealObject private Object realObject;

  @Implementation
  protected Object send(@ClassName(REQUEST) Object request) {
    ClassLoader loader = realObject.getClass().getClassLoader();
    if (!FirebaseBackend.live()) return FirebaseBackend.acceptUpload(request, loader);
    try {
      return Shadow.directlyOn(
          realObject,
          TARGET,
          "send",
          new ClassParameter(Class.forName(REQUEST, false, loader), request));
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }
}

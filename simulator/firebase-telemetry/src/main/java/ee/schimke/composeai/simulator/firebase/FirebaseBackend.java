package ee.schimke.composeai.simulator.firebase;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Whether the app may reach the real Firebase, and what its SDKs hear instead when it may not (the
 * default): an app under test should not write to its production project.
 *
 * <p>{@link #HOSTS} are refused, as if the device could not resolve them. Two SDK clients that would
 * only log the failure and try again are answered in their place: telemetry uploads
 * ({@code ShadowCctTransportBackend}) and installation ids ({@code
 * ShadowFirebaseInstallationServiceClient}). An app whose build renamed those classes has only the
 * refusal.
 */
public final class FirebaseBackend {

  /** {@code --firebase-live}: the app may reach the real Firebase. */
  public static final String PROPERTY_LIVE = "composeai.simulator.firebase.live";

  /**
   * The hosts only Firebase's SDKs talk to, and Auth's path on one it shares. Not here, since apps also fetch from them by plain URL:
   * Cloud Storage's download links ({@code firebasestorage.googleapis.com}), Cloud Functions
   * ({@code cloudfunctions.net}) and Hosting ({@code web.app}, {@code firebaseapp.com}).
   */
  public static final List<String> HOSTS =
      List.of(
          // Telemetry: Analytics, Crashlytics, Performance, Sessions, and Google's shared uploader.
          "*.app-measurement.com",
          "*.crashlytics.com",
          "crashlyticsreports-pa.googleapis.com",
          "firebaselogging.googleapis.com",
          "firebaselogging-pa.googleapis.com",
          // What the SDKs register with and configure themselves from.
          "fcmregistrations.googleapis.com",
          "firebaseappcheck.googleapis.com",
          "firebaseinappmessaging.googleapis.com",
          "firebaseinstallations.googleapis.com",
          "firebaseremoteconfig.googleapis.com",
          "firebaseremoteconfigrealtime.googleapis.com",
          // Accounts and data.
          "identitytoolkit.googleapis.com",
          "www.googleapis.com/identitytoolkit/",
          "securetoken.googleapis.com",
          "firestore.googleapis.com",
          "*.firebaseio.com",
          "*.firebasedatabase.app",
          "firebasedataconnect.googleapis.com",
          "firebaseml.googleapis.com",
          "firebasevertexai.googleapis.com");

  private static final String INSTALLATIONS = "com.google.firebase.installations.remote.";

  /** A week, as Firebase's own installation tokens last. */
  private static final long TOKEN_SECONDS = 7 * 24 * 60 * 60;

  private static final AtomicLong uploads = new AtomicLong();

  private FirebaseBackend() {}

  public static boolean live() {
    return Boolean.getBoolean(PROPERTY_LIVE);
  }

  /** Telemetry events accepted here instead of being uploaded. */
  public static long uploadsKept() {
    return uploads.get();
  }

  static void reset() {
    uploads.set(0);
  }

  /**
   * Answers the uploader's {@code BackendRequest} as Google's server does when it takes every event,
   * so the SDK deletes them rather than storing them to retry.
   */
  public static Object acceptUpload(Object request, ClassLoader loader) {
    try {
      Class<?> requestType =
          loader.loadClass("com.google.android.datatransport.runtime.backends.BackendRequest");
      Class<?> eventType = loader.loadClass("com.google.android.datatransport.runtime.EventInternal");
      Method transportName = eventType.getMethod("getTransportName");
      Method payload = eventType.getMethod("getPayload");
      for (Object event : (Iterable<?>) requestType.getMethod("getEvents").invoke(request)) {
        uploads.incrementAndGet();
        SdkTelemetryAudit.record(
            "com.google.android.datatransport",
            "firebaselogging-pa.googleapis.com",
            "upload(" + transportName.invoke(event) + ")",
            new String((byte[]) payload.invoke(event), StandardCharsets.UTF_8));
      }
      return loader
          .loadClass("com.google.android.datatransport.runtime.backends.BackendResponse")
          .getMethod("ok", long.class)
          .invoke(null, 0L);
    } catch (ReflectiveOperationException e) {
      throw failed(e);
    }
  }

  /** The {@code InstallationResponse} of a new installation, with the id the SDK proposed. */
  public static Object createInstallation(String fid, ClassLoader loader) {
    try {
      Class<?> type = loader.loadClass(INSTALLATIONS + "InstallationResponse");
      Class<?> tokenType = loader.loadClass(INSTALLATIONS + "TokenResult");
      Object builder = type.getMethod("builder").invoke(null);
      Class<?> builderType = loader.loadClass(INSTALLATIONS + "InstallationResponse$Builder");
      set(builderType, builder, "setFid", String.class, fid);
      set(builderType, builder, "setRefreshToken", String.class, "simulator-" + UUID.randomUUID());
      set(builderType, builder, "setAuthToken", tokenType, installationToken(loader));
      setOk(builderType, builder, loader, "InstallationResponse$ResponseCode");
      return builderType.getMethod("build").invoke(builder);
    } catch (ReflectiveOperationException e) {
      throw failed(e);
    }
  }

  /** A {@code TokenResult} no server signed: only the simulator's stand-ins take it. */
  public static Object installationToken(ClassLoader loader) {
    try {
      Class<?> type = loader.loadClass(INSTALLATIONS + "TokenResult");
      Object builder = type.getMethod("builder").invoke(null);
      Class<?> builderType = loader.loadClass(INSTALLATIONS + "TokenResult$Builder");
      set(builderType, builder, "setToken", String.class, "simulator-" + UUID.randomUUID());
      set(builderType, builder, "setTokenExpirationTimestamp", long.class, TOKEN_SECONDS);
      setOk(builderType, builder, loader, "TokenResult$ResponseCode");
      return builderType.getMethod("build").invoke(builder);
    } catch (ReflectiveOperationException e) {
      throw failed(e);
    }
  }

  private static void set(Class<?> type, Object on, String name, Class<?> of, Object value)
      throws ReflectiveOperationException {
    type.getMethod(name, of).invoke(on, value);
  }

  private static void setOk(Class<?> type, Object on, ClassLoader loader, String code)
      throws ReflectiveOperationException {
    Class<?> codes = loader.loadClass(INSTALLATIONS + code);
    set(type, on, "setResponseCode", codes, codes.getField("OK").get(null));
  }

  private static IllegalStateException failed(ReflectiveOperationException e) {
    Throwable cause = e instanceof InvocationTargetException ? e.getCause() : e;
    return new IllegalStateException("this version of the Firebase SDK is not simulated", cause);
  }
}

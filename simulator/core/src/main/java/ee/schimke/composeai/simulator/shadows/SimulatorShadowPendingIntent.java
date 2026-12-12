package ee.schimke.composeai.simulator.shadows;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Parcel;
import android.os.Parcelable;
import ee.schimke.composeai.simulator.PendingIntentRecords;
import ee.schimke.composeai.simulator.PendingIntentTokens;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPendingIntent;
import org.robolectric.util.ReflectionHelpers;

/**
 * Robolectric's {@code PendingIntent} shadow, parcelling one as a token on a device of several apps
 * or processes, and sending another app's stand-in back to it ({@link PendingIntentTokens}).
 * Robolectric's own parcels an index into its JVM's list, which another app's simulator cannot
 * read. Added to the shadow map by name, by {@code SimulatorSandbox}.
 */
@Implements(PendingIntent.class)
public class SimulatorShadowPendingIntent extends ShadowPendingIntent {

  /** Reads a token, or Robolectric's index. */
  static final Parcelable.Creator<PendingIntent> CREATOR =
      new Parcelable.Creator<PendingIntent>() {
        @Override
        public PendingIntent createFromParcel(Parcel in) {
          int start = in.dataPosition();
          if (in.readInt() == PendingIntentTokens.MAGIC) {
            return PendingIntentTokens.read(in.readString());
          }
          in.setDataPosition(start);
          return ShadowPendingIntent.readPendingIntentOrNullFromParcel(in);
        }

        @Override
        public PendingIntent[] newArray(int size) {
          return new PendingIntent[size];
        }
      };

  @Implementation
  protected static void __staticInitializer__() {
    Shadow.directInitialize(PendingIntent.class);
    ReflectionHelpers.setStaticField(PendingIntent.class, "CREATOR", CREATOR);
  }

  private PendingIntent real() {
    return ReflectionHelpers.getField(this, "realPendingIntent");
  }

  @Implementation
  @Override
  protected void writeToParcel(Parcel out, int flags) {
    if (PendingIntentTokens.tokenize()) {
      PendingIntentTokens.write(real(), out);
    } else {
      super.writeToParcel(out, flags);
    }
  }

  @Implementation
  public static void writePendingIntentOrNullToParcel(PendingIntent pending, Parcel out) {
    if (pending != null && PendingIntentTokens.tokenize()) {
      PendingIntentTokens.write(pending, out);
    } else {
      ShadowPendingIntent.writePendingIntentOrNullToParcel(pending, out);
    }
  }

  @Implementation
  public static PendingIntent readPendingIntentOrNullFromParcel(Parcel in) {
    return CREATOR.createFromParcel(in);
  }

  private static final java.util.Set<PendingIntent> created =
      java.util.Collections.synchronizedSet(
          java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

  /** Cancels every active PendingIntent created in this process (Android 15+ force-stop). */
  public static void cancelAll() {
    java.util.List<PendingIntent> snapshot;
    synchronized (created) {
      snapshot = new java.util.ArrayList<>(created);
      created.clear();
    }
    for (PendingIntent pi : snapshot) {
      try {
        pi.cancel();
      } catch (RuntimeException ignored) {
      }
    }
  }

  private static PendingIntent track(PendingIntent pi) {
    if (pi != null) created.add(pi);
    return pi;
  }

  private static void validateMutableImplicit(Context context, Intent[] intents, int flags) {
    if (android.os.Build.VERSION.SDK_INT < 34) return;
    if ((flags & PendingIntent.FLAG_MUTABLE) == 0) return;
    if ((flags & PendingIntent.FLAG_NO_CREATE) != 0) return;
    if ((flags & PendingIntent.FLAG_ALLOW_UNSAFE_IMPLICIT_INTENT) != 0) return;
    android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
    int targetSdk =
        app != null
            ? ee.schimke.composeai.simulator.Permissions.targetSdk(app)
            : (context != null && context.getApplicationInfo() != null
                ? context.getApplicationInfo().targetSdkVersion
                : 0);
    if (targetSdk < 34) return;
    if (intents == null) return;
    for (Intent intent : intents) {
      if (intent != null && intent.getComponent() == null && intent.getPackage() == null) {
        String pkg = context != null ? context.getPackageName() : "";
        throw new IllegalArgumentException(
            pkg
                + ": Targeting U+ (version 34 and above) disallows creating or retrieving a"
                + " PendingIntent with FLAG_MUTABLE, an implicit Intent within and without"
                + " FLAG_NO_CREATE and FLAG_ALLOW_UNSAFE_IMPLICIT_INTENT for security reasons.");
      }
    }
  }

  @Implementation
  protected static PendingIntent getActivity(
      Context context, int requestCode, Intent intent, int flags) {
    validateMutableImplicit(context, new Intent[] {intent}, flags);
    return track(ShadowPendingIntent.getActivity(context, requestCode, intent, flags));
  }

  @Implementation
  protected static PendingIntent getActivity(
      Context context, int requestCode, Intent intent, int flags, Bundle options) {
    validateMutableImplicit(context, new Intent[] {intent}, flags);
    return track(ShadowPendingIntent.getActivity(context, requestCode, intent, flags, options));
  }

  @Implementation
  protected static PendingIntent getActivities(
      Context context, int requestCode, Intent[] intents, int flags) {
    validateMutableImplicit(context, intents, flags);
    return track(ShadowPendingIntent.getActivities(context, requestCode, intents, flags));
  }

  @Implementation
  protected static PendingIntent getActivities(
      Context context, int requestCode, Intent[] intents, int flags, Bundle options) {
    validateMutableImplicit(context, intents, flags);
    return track(ShadowPendingIntent.getActivities(context, requestCode, intents, flags, options));
  }

  @Implementation
  protected static PendingIntent getBroadcast(
      Context context, int requestCode, Intent intent, int flags) {
    validateMutableImplicit(context, new Intent[] {intent}, flags);
    return track(ShadowPendingIntent.getBroadcast(context, requestCode, intent, flags));
  }

  @Implementation
  protected static PendingIntent getService(
      Context context, int requestCode, Intent intent, int flags) {
    validateMutableImplicit(context, new Intent[] {intent}, flags);
    return track(ShadowPendingIntent.getService(context, requestCode, intent, flags));
  }

  @Implementation(minSdk = android.os.Build.VERSION_CODES.O)
  protected static PendingIntent getForegroundService(
      Context context, int requestCode, Intent intent, int flags) {
    validateMutableImplicit(context, new Intent[] {intent}, flags);
    return track(ShadowPendingIntent.getForegroundService(context, requestCode, intent, flags));
  }

  /**
   * Another app's or process's PendingIntent, as this one holds it, cancelled: the app's own (from
   * another of its processes) is cancelled where it was made, as the system cancels it for every
   * holder; another app's is not this app's to cancel.
   */
  @Implementation
  @Override
  protected void cancel() {
    created.remove(real());
    PendingIntentRecords.cancelled(real());
    if (!PendingIntentTokens.cancel(real())) super.cancel();
  }

  @Implementation
  @Override
  protected void send() throws PendingIntent.CanceledException {
    if (!PendingIntentTokens.send(real(), 0, null)) super.send();
  }

  @Implementation
  @Override
  protected void send(int code) throws PendingIntent.CanceledException {
    if (!PendingIntentTokens.send(real(), code, null)) super.send(code);
  }

  @Implementation
  @Override
  protected void send(int code, PendingIntent.OnFinished onFinished, Handler handler)
      throws PendingIntent.CanceledException {
    if (!PendingIntentTokens.send(real(), code, null, onFinished, handler)) {
      super.send(code, onFinished, handler);
    }
  }

  @Implementation
  @Override
  protected void send(Context context, int code, Intent intent)
      throws PendingIntent.CanceledException {
    if (!PendingIntentTokens.send(real(), code, intent)) super.send(context, code, intent);
  }

  @Implementation
  @Override
  protected void send(
      Context context,
      int code,
      Intent intent,
      PendingIntent.OnFinished onFinished,
      Handler handler)
      throws PendingIntent.CanceledException {
    if (!PendingIntentTokens.send(real(), code, intent, onFinished, handler)) {
      super.send(context, code, intent, onFinished, handler);
    }
  }

  @Implementation
  @Override
  protected void send(
      Context context,
      int code,
      Intent intent,
      PendingIntent.OnFinished onFinished,
      Handler handler,
      String requiredPermission)
      throws PendingIntent.CanceledException {
    if (!PendingIntentTokens.send(real(), code, intent, onFinished, handler, requiredPermission)) {
      super.send(context, code, intent, onFinished, handler, requiredPermission);
    }
  }

  @Implementation
  @Override
  protected void send(
      Context context,
      int code,
      Intent intent,
      PendingIntent.OnFinished onFinished,
      Handler handler,
      String requiredPermission,
      Bundle options)
      throws PendingIntent.CanceledException {
    if (!PendingIntentTokens.send(real(), code, intent, onFinished, handler, requiredPermission)) {
      super.send(context, code, intent, onFinished, handler, requiredPermission, options);
    }
  }
}

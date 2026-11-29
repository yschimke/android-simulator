package ee.schimke.composeai.simulator.shadows;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Parcel;
import android.os.Parcelable;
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

  /**
   * Another app's or process's PendingIntent, as this one holds it, cancelled: the app's own (from
   * another of its processes) is cancelled where it was made, as the system cancels it for every
   * holder; another app's is not this app's to cancel.
   */
  @Implementation
  @Override
  protected void cancel() {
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

package ee.schimke.composeai.simulator.apksim.play.ads;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

/** A native ad (IUnifiedNativeAd): its texts and pictures, which the app lays out in a view of its own ({@link NativeAdFrame}). */
final class NativeTestAd extends ModuleBinder {
  private static final String FORMATS = "com.google.android.gms.ads.internal.formats.client.";
  private static final int CLOSED = 1;
  private static final int OPENED = 5;
  private static final int CLICKED = 6;
  private static final int IMPRESSION = 7;

  private final Context context;
  private final String unit;
  private final IBinder listener;
  private final AdResponse response = new AdResponse();
  private final Picture icon;
  private final Picture picture;
  private final Media media = new Media();
  private boolean seen;
  private boolean gone;
  private long placement;

  /** {@code listener} is the loader's, or null. */
  NativeTestAd(Context context, String unit, IBinder listener) {
    super(FORMATS + "IUnifiedNativeAd");
    this.context = context;
    this.unit = unit;
    this.listener = listener;
    icon = new Picture("icon", 96, 96);
    picture = new Picture("image", 1200, 627);
    media.image = picture.drawable;
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 2 -> answer(reply, "Test ad");
      case 3 -> {
        reply.writeNoException();
        reply.writeList(List.of(picture));
      }
      case 4 -> answer(reply, "A native test ad of " + unit);
      case 5 -> answer(reply, icon);
      case 6 -> answer(reply, "Install");
      case 7 -> answer(reply, "Advertiser");
      case 8 -> {
        reply.writeNoException();
        reply.writeDouble(4.5);
      }
      case 9 -> answer(reply, "Google Play");
      case 10 -> answer(reply, "Free");
      case 11, 14 -> answer(reply, (IBinder) null);  // the video's controller, and AdChoices
      case 13 -> gone = true;
      case 15 -> clicked();
      case 16 -> answer(reply, impression());
      case 17, 21, 22, 25, 26, 27, 28, 32, 33 -> {}  // touches, unconfirmed clicks, muting, gestures, what is paid, events
      case 18, 19 -> answer(reply, wrap(this));  // for NativeAdFrame
      case 20 -> AdResponse.answerBundle(reply);
      case 23 -> {
        reply.writeNoException();
        reply.writeList(List.of());  // the reasons to mute it
      }
      case 24, 30 -> answer(reply, false);
      case 29 -> answer(reply, media);
      case 31 -> answer(reply, response);
      case 34 -> {
        reply.writeNoException();
        reply.writeLong(placement);
      }
      case 35 -> placement = data.readLong();
      default -> {
        return false;
      }
    }
    return true;
  }

  Drawable image() {
    return media.image;
  }

  /** False once the app has destroyed it. */
  boolean clicked() {
    if (gone) return false;
    tell(CLICKED);
    tell(OPENED);
    tell(CLOSED);
    return true;
  }

  /** It is counted once. */
  boolean impression() {
    if (gone || seen) return false;
    seen = true;
    tell(IMPRESSION);
    return true;
  }

  private void tell(int call) {
    if (listener == null) return;
    new Handler(Looper.getMainLooper()).post(() -> send(listener, AdsCreator.CLIENT + "IAdListener", call, p -> {}));
  }

  /** What a MediaView shows (IMediaContent): here always a picture. */
  private static final class Media extends ModuleBinder {
    Drawable image;

    Media() {
      super(FORMATS + "IMediaContent");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      return switch (code) {
        case 2 -> answer(reply, image == null || image.getIntrinsicHeight() <= 0 ? 0f
            : (float) image.getIntrinsicWidth() / image.getIntrinsicHeight());
        case 3 -> {
          image = (Drawable) unwrap(data.readStrongBinder());
          yield true;
        }
        case 4 -> answer(reply, wrap(image));
        case 5, 6 -> answer(reply, 0f);  // a video's length and place
        case 7 -> answer(reply, (IBinder) null);
        case 8, 10 -> answer(reply, false);
        case 9 -> true;
        default -> false;
      };
    }
  }

  /** A picture (INativeAdImage), as a Drawable and as a file for an app that loads it by its address. */
  private final class Picture extends ModuleBinder {
    private final Drawable drawable;
    private final Bitmap bitmap;
    private final String name;

    Picture(String name, int width, int height) {
      super(FORMATS + "INativeAdImage");
      this.name = name;
      bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
      Canvas canvas = new Canvas(bitmap);
      canvas.drawColor(0xFFE0E0E0);
      Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
      text.setColor(Color.DKGRAY);
      text.setTextAlign(Paint.Align.CENTER);
      text.setTextSize(Math.min(width / 4f, height / 3f));
      canvas.drawText(width == height ? "Ad" : "Test ad", width / 2f, height / 2f + text.getTextSize() / 3, text);
      drawable = new BitmapDrawable(context.getResources(), bitmap);
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 1 -> answer(reply, wrap(drawable));
        case 2 -> {
          Uri uri = uri();
          reply.writeNoException();
          reply.writeInt(1);
          uri.writeToParcel(reply, 0);
        }
        case 3 -> {
          reply.writeNoException();
          reply.writeDouble(1);
        }
        case 4 -> answer(reply, bitmap.getWidth());
        case 5 -> answer(reply, bitmap.getHeight());
        case 6 -> {
          reply.writeNoException();
          reply.writeMap(null);
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private Uri uri() {
      File file = new File(context.getCacheDir(), "apksim-test-ad-" + name + ".png");
      if (!file.exists()) {
        try (OutputStream out = new FileOutputStream(file)) {
          bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
          System.err.println("[apksim] ads: " + file + " could not be written: " + e);
        }
      }
      return Uri.fromFile(file);
    }
  }
}

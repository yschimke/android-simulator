package ee.schimke.composeai.simulator.apksim.play.ads;

import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.IBinder;
import android.os.Parcel;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import java.util.HashMap;
import java.util.Map;

/**
 * Behind the client's NativeAdView (INativeAdViewDelegate): which of the app's views is which part of the ad. It fills
 * the MediaView, marks the ad as one, hears clicks on the parts, and tells when it is first seen.
 */
final class NativeAdFrame extends ModuleBinder implements Ads.Clickable {
  private static final String MEDIA = "3010";
  private static final String AD_CHOICES = "3011";

  private final FrameLayout view;
  private final FrameLayout overlay;
  private final Map<String, View> parts = new HashMap<>();
  private ImageView.ScaleType scale = ImageView.ScaleType.FIT_CENTER;
  private NativeTestAd ad;
  private ImageView image;
  private View mark;
  private final ViewTreeObserver.OnPreDrawListener drawn = this::drawn;

  NativeAdFrame(FrameLayout view, FrameLayout overlay) {
    super("com.google.android.gms.ads.internal.formats.client.INativeAdViewDelegate");
    this.view = view;
    this.overlay = overlay;
    view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
      @Override
      public void onViewAttachedToWindow(View v) {
        watch();
      }

      @Override
      public void onViewDetachedFromWindow(View v) {
        v.getViewTreeObserver().removeOnPreDrawListener(drawn);
      }
    });
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1 -> part(data.readString(), (View) unwrap(data.readStrongBinder()));
      case 2 -> {
        View part = parts.get(data.readString());
        answer(reply, part == null ? null : wrap(part));
      }
      case 3 -> show(unwrap(data.readStrongBinder()) instanceof NativeTestAd a ? a : null);
      case 4 -> show(null);
      case 5, 6, 7 -> {}  // visibility, the view that confirms a click, touches
      case 8 -> {  // the app gave its MediaView the media: this ad's, or none
        IBinder media = data.readStrongBinder();
        if (ad != null) fill(media == null ? null : ad.image());
      }
      case 9 -> {
        if (unwrap(data.readStrongBinder()) instanceof ImageView.ScaleType type) scale = type;
        if (image != null) image.setScaleType(scale);
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  private void part(String name, View part) {
    View old = part == null ? parts.remove(name) : parts.put(name, part);
    if (ad == null || old == part) return;
    if (old != null) old.setOnClickListener(null);
    listen(name, part);
    if (name.equals(MEDIA)) fill(ad.image());
  }

  private void show(NativeTestAd next) {
    ad = next;
    parts.forEach(this::listen);
    fill(ad == null ? null : ad.image());
    if (mark != null && mark.getParent() instanceof ViewGroup in) in.removeView(mark);
    mark = null;
    if (ad == null) return;
    TextView text = new TextView(view.getContext());
    text.setText("Ad");
    text.setTextSize(10);
    text.setTextColor(Color.DKGRAY);
    text.setBackgroundColor(0xCCFFFFFF);
    mark = text;
    ViewGroup corner = parts.get(AD_CHOICES) instanceof ViewGroup choices ? choices : overlay;
    corner.addView(mark, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.TOP | Gravity.END));
    watch();
  }

  private void listen(String name, View part) {
    if (part == null || name.equals(AD_CHOICES)) return;
    if (ad != null) {
      part.setOnClickListener(v -> click());
    } else {
      part.setOnClickListener(null);
      part.setClickable(false);
    }
  }

  private void fill(Drawable drawable) {
    if (image != null && image.getParent() instanceof ViewGroup in) in.removeView(image);
    image = null;
    if (drawable == null || !(parts.get(MEDIA) instanceof ViewGroup media)) return;
    image = new ImageView(view.getContext());
    image.setScaleType(scale);
    image.setAdjustViewBounds(true);
    image.setImageDrawable(drawable);
    media.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
  }

  /** Looks at each frame until the ad is on the screen: it may be hidden, or further down in a list. */
  private void watch() {
    if (ad == null || !view.isAttachedToWindow()) return;
    view.getViewTreeObserver().removeOnPreDrawListener(drawn);
    view.getViewTreeObserver().addOnPreDrawListener(drawn);
    view.invalidate();
  }

  private boolean drawn() {
    if (ad != null && !onScreen()) return true;
    view.getViewTreeObserver().removeOnPreDrawListener(drawn);
    if (ad == null) return true;
    Ads.shown(this);
    ad.impression();
    return true;
  }

  private boolean onScreen() {
    return view.isShown() && view.getGlobalVisibleRect(new Rect());
  }

  @Override
  public boolean click() {
    return ad != null && onScreen() && ad.clicked();
  }
}

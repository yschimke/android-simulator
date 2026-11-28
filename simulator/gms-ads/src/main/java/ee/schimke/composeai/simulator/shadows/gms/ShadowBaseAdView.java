package ee.schimke.composeai.simulator.shadows.gms;

import android.view.ViewGroup;
import ee.schimke.composeai.simulator.gms.ads.GmsAds;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Play services {@code BaseAdView} shadow (covering {@code AdView} and {@code AdManagerAdView})
 * that renders a sized placeholder box on {@code loadAd} and invokes {@code AdListener} callbacks
 * without hitting ad networks.
 */
@Implements(className = ShadowBaseAdView.BASE_AD_VIEW, isInAndroidSdk = false)
public class ShadowBaseAdView {

  public static final String BASE_AD_VIEW = "com.google.android.gms.ads.BaseAdView";
  private static final String AD_REQUEST = "com.google.android.gms.ads.AdRequest";
  private static final String AD_LISTENER = "com.google.android.gms.ads.AdListener";
  private static final String AD_SIZE = "com.google.android.gms.ads.AdSize";

  @RealObject private ViewGroup realAdView;

  private Object adSize;
  private Object adListener;
  private String adUnitId;

  @Implementation
  protected void setAdSize(@ClassName(AD_SIZE) Object adSize) {
    this.adSize = adSize;
  }

  @Implementation
  protected @ClassName(AD_SIZE) Object getAdSize() {
    return this.adSize;
  }

  @Implementation
  protected void setAdListener(@ClassName(AD_LISTENER) Object adListener) {
    this.adListener = adListener;
  }

  @Implementation
  protected @ClassName(AD_LISTENER) Object getAdListener() {
    return this.adListener;
  }

  @Implementation
  protected void setAdUnitId(String adUnitId) {
    this.adUnitId = adUnitId;
  }

  @Implementation
  protected String getAdUnitId() {
    return this.adUnitId;
  }

  @Implementation
  protected void loadAd(@ClassName(AD_REQUEST) Object adRequest) {
    GmsAds.getOrCreate().handleLoadAd(realAdView, adSize, adUnitId, adListener, adRequest);
  }

  @Implementation
  protected void pause() {}

  @Implementation
  protected void resume() {}

  @Implementation
  protected void destroy() {
    GmsAds.detachPlaceholder(realAdView);
  }

  @Implementation
  protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
    GmsAds.measureAdView(realAdView, adSize, widthMeasureSpec, heightMeasureSpec);
  }

  @Implementation
  protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
    GmsAds.layoutAdView(realAdView, left, top, right, bottom);
  }
}

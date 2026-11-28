package com.google.android.gms.ads;

public abstract class AdListener {
  public void onAdLoaded() {}

  public void onAdFailedToLoad(LoadAdError adError) {}

  public void onAdOpened() {}

  public void onAdClicked() {}

  public void onAdClosed() {}

  public void onAdImpression() {}
}

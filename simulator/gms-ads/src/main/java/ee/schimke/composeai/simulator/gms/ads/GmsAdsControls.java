package ee.schimke.composeai.simulator.gms.ads;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The Ads control panel, over the {@code ads} command: whether banners load, the advertising ID,
 * and what the app has loaded.
 */
final class GmsAdsControls extends CommandControlPanel {
  private final GmsAds engine;

  GmsAdsControls(GmsAds engine) {
    super(GmsAdsControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return engine.describe();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    String banners =
        (described.optBoolean("initialized") ? "initialized, " : "not initialized, ")
            + described.optInt("loadedBannerCount")
            + " loaded, "
            + described.optInt("failedBannerCount")
            + " failed";
    String lastAd = "none";
    if (described.has("lastAdUnitId")) {
      lastAd = described.optString("lastAdUnitId");
      if (described.has("lastAdSize")) lastAd += " (" + described.optString("lastAdSize") + ")";
      if (lastAd.length() > 80) lastAd = lastAd.substring(0, 77) + "...";
    }
    // describe() reports the all-zeros ID while ad tracking is limited; the field keeps its own.
    return new JSONObject()
        .put("adId", engine.configuredAdId())
        .put("banners", banners)
        .put("lastAd", lastAd);
  }

  @Override
  public boolean isActive() {
    return engine.isInitialized()
        || engine.loadedBannerCount() > 0
        || engine.failedBannerCount() > 0;
  }
}

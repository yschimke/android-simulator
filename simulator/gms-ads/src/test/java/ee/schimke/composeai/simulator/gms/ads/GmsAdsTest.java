package ee.schimke.composeai.simulator.gms.ads;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.identifier.AdvertisingIdClient;
import com.google.android.gms.ads.initialization.AdapterStatus;
import com.google.android.gms.ads.initialization.InitializationStatus;
import com.google.android.gms.ads.initialization.OnInitializationCompleteListener;
import com.google.android.gms.common.GooglePlayServicesNotAvailableException;
import ee.schimke.composeai.simulator.PlayServices;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GmsAdsTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private GmsAds ads;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    ads = GmsAds.installForTest(queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    GmsAds.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void advertisingIdReturnsDeterministicIdAndAllZerosOnOptOut() throws Exception {
    AdvertisingIdClient.Info info = (AdvertisingIdClient.Info) ads.getAdvertisingIdInfo(loader);
    assertEquals(GmsAds.DEFAULT_AD_ID, info.getId());
    assertFalse(info.isLimitAdTrackingEnabled());

    String customId = "12345678-1234-4123-8123-123456789abc";
    ads.command(new JSONObject().put("adId", customId));
    AdvertisingIdClient.Info custom = (AdvertisingIdClient.Info) ads.getAdvertisingIdInfo(loader);
    assertEquals(customId, custom.getId());
    assertFalse(custom.isLimitAdTrackingEnabled());

    // Android 12+ opt-out contract: limitAdTracking=true forces all-zeros Ad ID.
    JSONObject optedOutState = ads.command(new JSONObject().put("limitAdTracking", true));
    assertEquals(GmsAds.OPT_OUT_AD_ID, optedOutState.getString("adId"));
    assertTrue(optedOutState.getBoolean("limitAdTracking"));

    AdvertisingIdClient.Info optedOut = (AdvertisingIdClient.Info) ads.getAdvertisingIdInfo(loader);
    assertEquals(GmsAds.OPT_OUT_AD_ID, optedOut.getId());
    assertTrue(optedOut.isLimitAdTrackingEnabled());

    // Re-enabling ad tracking restores the configured Ad ID.
    ads.command(new JSONObject().put("limitAdTracking", false));
    AdvertisingIdClient.Info restored = (AdvertisingIdClient.Info) ads.getAdvertisingIdInfo(loader);
    assertEquals(customId, restored.getId());
    assertFalse(restored.isLimitAdTrackingEnabled());
  }

  @Test
  public void advertisingIdRespectsPlayServicesStatus() throws Exception {
    PlayServices.set(PlayServices.State.NONE);
    try {
      ads.getAdvertisingIdInfo(loader);
      fail("Expected GooglePlayServicesNotAvailableException when Play services are missing");
    } catch (GooglePlayServicesNotAvailableException e) {
      assertEquals(PlayServices.SERVICE_MISSING, e.errorCode);
    }
  }

  @Test
  public void mobileAdsInitializeInvokesListenerOnMainExecutor() {
    assertFalse(ads.isInitialized());
    assertNull(ads.getInitializationStatus(loader));

    AtomicReference<InitializationStatus> received = new AtomicReference<>();
    OnInitializationCompleteListener listener = received::set;
    ads.initialize(null, listener);
    assertTrue(ads.isInitialized());
    // Deferred onto the main executor.
    assertNull(received.get());

    drain();
    InitializationStatus status = received.get();
    assertNotNull(status);
    Map<String, AdapterStatus> map = status.getAdapterStatusMap();
    AdapterStatus mobileAdsAdapter = map.get("com.google.android.gms.ads.MobileAds");
    assertNotNull(mobileAdsAdapter);
    assertEquals(AdapterStatus.State.READY, mobileAdsAdapter.getInitializationState());
    assertEquals(0, mobileAdsAdapter.getLatency());

    assertNotNull(ads.getInitializationStatus());
  }

  @Test
  public void baseAdViewLoadInvokesOnAdLoadedAndOnAdFailedToLoad() throws Exception {
    AtomicBoolean loaded = new AtomicBoolean(false);
    AtomicReference<LoadAdError> failed = new AtomicReference<>();
    AdListener listener =
        new AdListener() {
          @Override
          public void onAdLoaded() {
            loaded.set(true);
          }

          @Override
          public void onAdFailedToLoad(LoadAdError adError) {
            failed.set(adError);
          }
        };

    ads.handleLoadAd(null, AdSize.BANNER, "ca-app-pub-test/banner", listener, new AdRequest());
    assertFalse(loaded.get());
    drain();
    assertTrue(loaded.get());
    assertNull(failed.get());
    assertEquals(1, ads.loadedBannerCount());
    assertEquals(0, ads.failedBannerCount());

    JSONObject stateAfterLoad = ads.command(new JSONObject().put("action", "state"));
    assertEquals("320x50", stateAfterLoad.getString("lastAdSize"));
    assertEquals("ca-app-pub-test/banner", stateAfterLoad.getString("lastAdUnitId"));

    // Switch to error outcome with custom errorCode.
    ads.command(
        new JSONObject()
            .put("adOutcome", "error")
            .put("errorCode", GmsAds.ERROR_CODE_NETWORK_ERROR));
    loaded.set(false);
    ads.handleLoadAd(
        null, AdSize.MEDIUM_RECTANGLE, "ca-app-pub-test/mrec", listener, new AdRequest());
    drain();
    assertFalse(loaded.get());
    assertNotNull(failed.get());
    assertEquals(GmsAds.ERROR_CODE_NETWORK_ERROR, failed.get().getCode());
    assertEquals("com.google.android.gms.ads", failed.get().getDomain());
    assertEquals(1, ads.failedBannerCount());
  }

  @Test
  public void resolveAdSizeHandlesStandardBannerSizes() {
    GmsAds.AdSizeSpec banner = GmsAds.resolveAdSize(null, AdSize.BANNER);
    assertEquals("320x50", banner.label());
    assertEquals(320, banner.widthPx);
    assertEquals(50, banner.heightPx);

    GmsAds.AdSizeSpec large = GmsAds.resolveAdSize(null, AdSize.LARGE_BANNER);
    assertEquals("320x100", large.label());

    GmsAds.AdSizeSpec mrec = GmsAds.resolveAdSize(null, AdSize.MEDIUM_RECTANGLE);
    assertEquals("300x250", mrec.label());

    GmsAds.AdSizeSpec fallback = GmsAds.resolveAdSize(null, null);
    assertEquals("320x50", fallback.label());
  }

  @Test
  public void adsControlCommandUpdatesAndClearsState() throws Exception {
    JSONObject updated =
        ads.command(
            new JSONObject()
                .put("adId", "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
                .put("limitAdTracking", false)
                .put("adOutcome", "error")
                .put("errorCode", 1)
                .put("placeholder", false));
    assertEquals("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", updated.getString("adId"));
    assertFalse(updated.getBoolean("limitAdTracking"));
    assertEquals("error", updated.getString("adOutcome"));
    assertEquals(1, updated.getInt("errorCode"));
    assertFalse(updated.getBoolean("placeholder"));

    try {
      ads.command(new JSONObject().put("adOutcome", "bogus"));
      fail("Expected IllegalArgumentException for invalid adOutcome");
    } catch (IllegalArgumentException expected) {
      // expected
    }

    JSONObject cleared = ads.command(new JSONObject().put("action", "clear"));
    assertEquals(GmsAds.DEFAULT_AD_ID, cleared.getString("adId"));
    assertFalse(cleared.getBoolean("limitAdTracking"));
    assertEquals("ok", cleared.getString("adOutcome"));
    assertEquals(GmsAds.DEFAULT_ERROR_CODE, cleared.getInt("errorCode"));
    assertTrue(cleared.getBoolean("placeholder"));
    assertEquals(0, cleared.getInt("loadedBannerCount"));
    assertEquals(0, cleared.getInt("failedBannerCount"));
  }

  /** A watch's Play services has no advertising ID service (Wear OS 6). */
  @Test
  public void aWatchHasNoAdvertisingId() throws Exception {
    String before = System.getProperty("composeai.simulator.formFactor");
    System.setProperty("composeai.simulator.formFactor", "wear");
    try {
      ads.getAdvertisingIdInfo(loader);
      fail("a watch has no advertising ID");
    } catch (java.io.IOException e) {
      assertEquals("AdvertisingIdClient cannot reconnect.", e.getMessage());
      assertEquals("Connection failure", e.getCause().getMessage());
    } finally {
      if (before == null) System.clearProperty("composeai.simulator.formFactor");
      else System.setProperty("composeai.simulator.formFactor", before);
    }
  }
}

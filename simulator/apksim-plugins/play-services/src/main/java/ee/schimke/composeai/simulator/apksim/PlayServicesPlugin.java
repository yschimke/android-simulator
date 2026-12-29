package ee.schimke.composeai.simulator.apksim;

import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.ads.Ads;
import ee.schimke.composeai.simulator.apksim.play.cast.Cast;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.home.Home;
import ee.schimke.composeai.simulator.apksim.play.location.FusedLocation;
import ee.schimke.composeai.simulator.apksim.play.maps.Maps;
import ee.schimke.composeai.simulator.apksim.play.messaging.Messaging;
import ee.schimke.composeai.simulator.apksim.play.nearby.Nearby;
import ee.schimke.composeai.simulator.apksim.play.signin.SignIn;
import ee.schimke.composeai.simulator.apksim.play.store.PlayStore;
import ee.schimke.composeai.simulator.apksim.play.utilities.Utilities;
import ee.schimke.composeai.simulator.apksim.play.wallet.Wallet;
import ee.schimke.composeai.simulator.apksim.play.wear.WearCompanion;
import ee.schimke.composeai.simulator.genai.AiCore;

/**
 * Google Play services and the Play Store, made up: each part answers Google's unmodified client in the app and has its
 * control commands. The class itself is loaded before the app can have the rest ({@code appPackages}), so it is in a
 * package of its own.
 */
public final class PlayServicesPlugin implements ApksimPlugin {
  @Override
  public String id() {
    return "play-services";
  }

  @Override
  public void onInstall(PluginContext context) {
    PlayServices.install(context);
    FusedLocation.install(context);
    Messaging.install(context);
    SignIn.install(context);
    PlayStore.install(context);
    Maps.install(context);
    Utilities.install(context);
    Ads.install(context);
    Wallet.install(context);
    Cast.install(context);
    Nearby.install(context);
    Home.install(context);
    WearCompanion.install(context);
    AiCore.install(context);
  }

  @Override
  public void onReset() {
    FusedLocation.reset();
    SignIn.reset();
    Wallet.reset();
    Cast.reset();
    Nearby.reset();
    Home.reset();
    AiCore.reset();
  }
}

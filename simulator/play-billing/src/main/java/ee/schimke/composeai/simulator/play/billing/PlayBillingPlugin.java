package ee.schimke.composeai.simulator.play.billing;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play Billing ({@code IInAppBillingService}). */
public final class PlayBillingPlugin implements SimulatorPlugin {

  private PlayBillingService service;

  @Override
  public String id() {
    return "play-billing";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.PLAY_STORE);
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    service = PlayBillingService.install(context.application());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    service = PlayBillingService.install(context.application(), context);
    context.addControlPanel(new PlayBillingControls(service));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("billing");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    PlayBillingService current = service != null ? service : PlayBillingService.current();
    return current != null ? current.command(payload) : null;
  }

  @Override
  public long nextTimerInMs(long wallNowMs, long elapsedNowMs) {
    PlayBillingService current = service != null ? service : PlayBillingService.current();
    return current != null ? current.nextTimerInMs(wallNowMs) : Long.MAX_VALUE;
  }

  @Override
  public void onCycle() {
    PlayBillingService current = service != null ? service : PlayBillingService.current();
    if (current != null) {
      current.processSubscriptionTimers(ee.schimke.composeai.simulator.SimulatorClock.nowMillis());
    }
  }
}

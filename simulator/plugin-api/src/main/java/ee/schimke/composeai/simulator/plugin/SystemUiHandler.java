package ee.schimke.composeai.simulator.plugin;

import android.app.Activity;
import android.content.Intent;

/**
 * Intercepts activity intents that represent system or SDK UI flows (sign-in sheets, purchase
 * dialogs, commissioning flows) started by the simulated app.
 */
@FunctionalInterface
public interface SystemUiHandler {

  /**
   * Inspects {@code intent} started by {@code requester} with {@code requestCode}.
   *
   * @return {@code true} if this handler handled the intent (and delivered or scheduled any
   *     activity result via {@link PluginSessionContext#deliverActivityResult}), {@code false} to
   *     let subsequent handlers or normal activity resolution proceed
   */
  boolean handle(Intent intent, int requestCode, Activity requester);
}

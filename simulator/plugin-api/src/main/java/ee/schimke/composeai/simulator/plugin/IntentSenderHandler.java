package ee.schimke.composeai.simulator.plugin;

import android.app.Activity;
import android.content.IntentSender;

/**
 * Intercepts {@link IntentSender} launches via {@code Activity.startIntentSenderForResult} (for
 * example, ML Kit Document Scanner or Play services resolution dialogs).
 */
@FunctionalInterface
public interface IntentSenderHandler {

  /**
   * Inspects {@code sender} launched by {@code requester} with {@code requestCode}.
   *
   * @return {@code true} if this handler handled the sender, {@code false} otherwise
   */
  boolean handle(IntentSender sender, int requestCode, Activity requester);
}

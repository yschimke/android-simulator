package ee.schimke.composeai.simulator.shadows;

import android.view.InputEvent;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowInputManagerGlobal;

/**
 * Robolectric's {@code InputManagerGlobal} shadow, injecting as {@link SimulatorShadowInputManager}
 * does. A device tool's server, which has no context to ask for an {@code InputManager}, calls this
 * one; the platform's gives the event to an input service that is not there and says it refused it.
 * Added to the shadow map by name, by {@link SimulatorSandbox}.
 */
@Implements(
    className = "android.hardware.input.InputManagerGlobal",
    minSdk = 34,
    isInAndroidSdk = false)
public class SimulatorShadowInputManagerGlobal extends ShadowInputManagerGlobal {

  @Implementation
  protected boolean injectInputEvent(InputEvent event, int mode) {
    return SimulatorShadowInputManager.inject(event, mode);
  }

  @Implementation
  protected boolean injectInputEvent(InputEvent event, int mode, int targetUid) {
    return SimulatorShadowInputManager.inject(event, mode);
  }
}

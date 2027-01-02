package ee.schimke.composeai.simulator.shadows;

import android.os.Bundle;
import android.os.ResultReceiver;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowResultReceiver;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * {@code ResultReceiver.send} as on a device: a receiver made with a {@code Handler} gets its
 * result there, later. Robolectric's shadow calls {@code onReceiveResult} at once, on the sender's
 * thread, ignoring the handler. Added to the shadow map by {@link
 * SimulatorSandbox}.
 */
@Implements(ResultReceiver.class)
public class SimulatorShadowResultReceiver extends ShadowResultReceiver {

  @RealObject private ResultReceiver realObject;

  @Implementation
  @Override
  protected void send(int resultCode, Bundle resultData) {
    Shadow.directlyOn(
        realObject,
        ResultReceiver.class,
        "send",
        ClassParameter.from(int.class, resultCode),
        ClassParameter.from(Bundle.class, resultData));
  }
}

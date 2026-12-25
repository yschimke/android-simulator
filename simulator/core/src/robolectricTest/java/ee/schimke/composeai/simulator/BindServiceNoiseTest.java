package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowContextImpl;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Regression tests for #218 (item 1): unresolved {@code bindService} calls (such as GMS {@code
 * com.google.android.gms.wearable.BIND} or {@code com.google.android.gms.auth.api.signin.service.START})
 * must not leak through Robolectric's {@code startedServices} log as spurious {@code startService}
 * error events.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowContextImpl.class})
public class BindServiceNoiseTest {

  private static final ServiceConnection NOOP_CONNECTION =
      new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {}

        @Override
        public void onServiceDisconnected(ComponentName name) {}
      };

  @Test
  public void unboundForeignBindServiceDoesNotEmitStartServiceError() {
    Application app = RuntimeEnvironment.getApplication();
    Protocol protocol = Protocol.create();
    List<JSONObject> events = new ArrayList<>();
    protocol.addListener(events::add);
    Navigator navigator = new Navigator(app, protocol);

    Intent wearableBind =
        new Intent("com.google.android.gms.wearable.BIND").setPackage("com.google.android.gms");
    Intent authBind =
        new Intent("com.google.android.gms.auth.api.signin.service.START")
            .setPackage("com.google.android.gms");

    // Repeated binds before a single pump() must all be accounted for by count.
    assertTrue(app.bindService(wearableBind, NOOP_CONNECTION, Context.BIND_AUTO_CREATE));
    assertTrue(app.bindService(wearableBind, NOOP_CONNECTION, Context.BIND_AUTO_CREATE));
    assertTrue(app.bindService(authBind, NOOP_CONNECTION, Context.BIND_AUTO_CREATE));

    navigator.pump();

    assertTrue("expected no startService errors for bindService, got: " + events, events.isEmpty());
  }

  @Test
  public void genuineUnresolvedStartServiceStillEmitsError() {
    Application app = RuntimeEnvironment.getApplication();
    Protocol protocol = Protocol.create();
    List<JSONObject> events = new ArrayList<>();
    protocol.addListener(events::add);
    Navigator navigator = new Navigator(app, protocol);

    Intent missing =
        new Intent("com.example.MISSING_SERVICE").setPackage("com.example.missing");
    app.startService(missing);

    navigator.pump();

    assertEquals(1, events.size());
    assertEquals("error", events.get(0).optString("event"));
    assertEquals("startService", events.get(0).optString("kind"));
  }
}

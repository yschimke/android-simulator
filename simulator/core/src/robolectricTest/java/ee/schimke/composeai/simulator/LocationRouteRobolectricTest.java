package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Looper;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * An app collecting {@code requestLocationUpdates} hears a route's fixes in order, each at its own
 * time, as {@code clock advance} steps through them.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class LocationRouteRobolectricTest {

  private Application app;
  private DeviceState state;
  private DeviceClock clock;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    clock = new DeviceClock(app);
    state = new DeviceState(app, new Navigator(app, Protocol.create()));
  }

  @AfterEach
  public void tearDown() {
    DeviceClock.resetCurrent();
  }

  @Test
  public void clockAdvanceDeliversEachFixInOrder() throws Exception {
    state.command("location", new JSONObject().put("lat", 1.0).put("lng", 2.0));
    LocationManager manager = app.getSystemService(LocationManager.class);
    List<Location> heard = new ArrayList<>();
    LocationListener listener = heard::add;
    manager.requestLocationUpdates(
        LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper());

    File gpx = new File("../../fixtures/routes/city-jog.gpx").getAbsoluteFile();
    JSONObject started =
        state.command("location", new JSONObject().put("route", gpx.getPath()));
    assertEquals("playing", started.getString("state"));
    assertEquals(200_000, started.getLong("durationMs"));
    org.robolectric.shadows.ShadowLooper.idleMainLooper();
    assertEquals(1, heard.size());
    assertEquals(37.3861, heard.get(0).getLatitude(), 1e-6);

    clock.command(new JSONObject().put("advance", "10s"));
    org.robolectric.shadows.ShadowLooper.idleMainLooper();
    assertEquals(11, heard.size());
    for (int i = 1; i < heard.size(); i++) {
      Location before = heard.get(i - 1);
      Location after = heard.get(i);
      // The clock runs live until the first advance anchors it: the first gap carries real time.
      assertEquals(1_000, after.getTime() - before.getTime(), i == 1 ? 250 : 0);
      // Heading north-east, up the street.
      assertTrue(after.getLatitude() > before.getLatitude());
      assertTrue(after.getLongitude() > before.getLongitude());
      assertEquals(3.0, after.getSpeed(), 0.05);
      assertEquals(45.0, after.getBearing(), 1.0);
    }

    JSONObject paused = state.command("location", new JSONObject().put("op", "pause"));
    assertEquals("paused", paused.getString("state"));
    clock.command(new JSONObject().put("advance", "30s"));
    org.robolectric.shadows.ShadowLooper.idleMainLooper();
    assertEquals(11, heard.size());

    state.command("location", new JSONObject().put("op", "resume"));
    clock.command(new JSONObject().put("advance", "5m"));
    org.robolectric.shadows.ShadowLooper.idleMainLooper();
    // 200 s of route, a fix a second, and its first: 201, the last back where it began.
    assertEquals(201, heard.size());
    Location last = heard.get(heard.size() - 1);
    assertEquals(37.3861, last.getLatitude(), 1e-6);
    assertEquals(-122.0839, last.getLongitude(), 1e-6);
    assertEquals(
        "finished",
        state.command("location", new JSONObject().put("op", "status")).getString("state"));
  }

  @Test
  public void aFixOfItsOwnStopsThePresetRoute() throws Exception {
    state.command("location", new JSONObject().put("lat", 51.5074).put("lng", -0.1278));
    JSONObject run =
        state.command("location", new JSONObject().put("route", "run").put("loop", true));
    assertEquals("run", run.getString("name"));
    clock.command(new JSONObject().put("advance", "1m"));
    Location moved =
        app.getSystemService(LocationManager.class)
            .getLastKnownLocation(LocationManager.GPS_PROVIDER);
    assertTrue(Math.abs(moved.getLongitude() + 0.1278) > 1e-4);

    state.command("location", new JSONObject().put("place", "Tokyo"));
    assertEquals(
        "none",
        state.command("location", new JSONObject().put("op", "status")).getString("state"));
    clock.command(new JSONObject().put("advance", "1m"));
    Location fixed =
        app.getSystemService(LocationManager.class)
            .getLastKnownLocation(LocationManager.GPS_PROVIDER);
    assertEquals(35.68, fixed.getLatitude(), 0.1);
  }
}

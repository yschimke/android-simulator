package ee.schimke.composeai.samples.play.location;

import static ee.schimke.composeai.samples.play.location.Device.await;
import static ee.schimke.composeai.samples.play.location.Device.location;
import static ee.schimke.composeai.samples.play.location.Device.move;
import static ee.schimke.composeai.samples.play.location.Device.next;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.Manifest;
import android.content.Intent;
import android.location.Location;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.location.Geofence;
import com.google.android.gms.location.GeofenceStatusCodes;
import com.google.android.gms.location.GeofencingClient;
import com.google.android.gms.location.GeofencingEvent;
import com.google.android.gms.location.GeofencingRequest;
import com.google.android.gms.location.LocationServices;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** GeofencingClient, on a device that is moved with {@code apksim location}. */
@RunWith(AndroidJUnit4.class)
public final class GeofencesTest {
  private static final int ALL = Geofence.GEOFENCE_TRANSITION_ENTER | Geofence.GEOFENCE_TRANSITION_EXIT;

  private final GeofencingClient client =
      LocationServices.getGeofencingClient(InstrumentationRegistry.getInstrumentation().getTargetContext());
  private final Device.Inbox inbox = new Device.Inbox("ee.schimke.composeai.samples.play.location.FENCE");

  @Before
  public void start() throws Exception {
    move("48.8584", "2.2945");  // Paris
  }

  @After
  public void stop() throws Exception {
    await(client.removeGeofences(inbox.intent));
    inbox.close();
  }

  private static Geofence.Builder westminster(String id) {
    return new Geofence.Builder().setRequestId(id).setCircularRegion(51.5007, -0.1246, 200)
        .setExpirationDuration(Geofence.NEVER_EXPIRE).setTransitionTypes(ALL);
  }

  private static GeofencingRequest request(int initialTrigger, Geofence... fences) {
    return new GeofencingRequest.Builder().setInitialTrigger(initialTrigger).addGeofences(List.of(fences)).build();
  }

  /** The next event as its transition and the ids of its geofences. */
  private String event() throws Exception {
    GeofencingEvent event = GeofencingEvent.fromIntent(nextIntent());
    assertNotNull(event);
    assertNotNull(event.getTriggeringLocation());
    return event.getGeofenceTransition() + " "
        + event.getTriggeringGeofences().stream().map(Geofence::getRequestId).collect(Collectors.joining(","));
  }

  private Intent nextIntent() throws Exception {
    Intent got = next(inbox.sent, 5000);
    assertNotNull("no event", got);
    return got;
  }

  @Test
  public void enteringAndLeavingAreTold() throws Exception {
    await(client.addGeofences(request(0, westminster("a").build(), westminster("b").build()), inbox.intent));
    assertNull(next(inbox.sent, 1200));
    move("51.5008", "-0.1245");
    assertEquals("1 a,b", event());
    move("51.5007", "-0.1246");
    assertNull("still inside", next(inbox.sent, 1200));
    move("48.8584", "2.2945");
    assertEquals("2 a,b", event());
  }

  @Test
  public void theInitialTriggerTellsWhereItIs() throws Exception {
    move("51.5007", "-0.1246");
    await(client.addGeofences(
        request(GeofencingRequest.INITIAL_TRIGGER_ENTER, westminster("inside").build()), inbox.intent));
    assertEquals("1 inside", event());
    await(client.removeGeofences(List.of("inside")));
    move("48.8584", "2.2945");
    assertNull("removed", next(inbox.sent, 1200));
    await(client.addGeofences(
        request(GeofencingRequest.INITIAL_TRIGGER_EXIT, westminster("outside").build()), inbox.intent));
    assertEquals("2 outside", event());
  }

  @Test
  public void dwellingIsToldOnceItHasStayed() throws Exception {
    await(client.addGeofences(request(0, westminster("a").setLoiteringDelay(2500)
        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_DWELL).build()), inbox.intent));
    move("51.5007", "-0.1246");
    assertNull("too soon", next(inbox.sent, 1500));
    assertEquals("4 a", event());
    assertNull("once", next(inbox.sent, 3500));
  }

  @Test
  public void anExpiredGeofenceIsSilent() throws Exception {
    await(client.addGeofences(request(0, westminster("a").setExpirationDuration(500).build()), inbox.intent));
    assertNull(next(inbox.sent, 1000));
    move("51.5007", "-0.1246");
    assertNull(next(inbox.sent, 1200));
  }

  @Test
  public void thoseOfAPendingIntentAreRemovedWithIt() throws Exception {
    await(client.addGeofences(request(0, westminster("a").build()), inbox.intent));
    await(client.removeGeofences(inbox.intent));
    move("51.5007", "-0.1246");
    assertNull(next(inbox.sent, 1200));
  }

  @Test
  public void theCommandCrossesOne() throws Exception {
    await(client.addGeofences(request(0, westminster("the park").build(), westminster("b").build()), inbox.intent));
    assertNull(next(inbox.sent, 1200));
    assertEquals("ok", Device.shell("apksim gms-location geofence the park enter"));
    assertEquals("1 the park", event());
    assertNull("it stays inside", next(inbox.sent, 2200));
    String state = Device.shell("apksim gms-location");
    assertTrue(state, state.startsWith("location=48.8584,2.2945 updates=0 "));
    assertTrue(state, state.endsWith("geofences=[the park @51.5007,-0.1246 r=200.0 inside, b @51.5007,-0.1246 r=200.0 outside]"));
    move("48.8585", "2.2945");  // the device's place counts again
    assertEquals("2 the park", event());
    String none = Device.shell("apksim gms-location geofence c enter");
    assertTrue(none, none.contains("no geofence c; it has the park, b"));
    String unasked = Device.shell("apksim gms-location geofence b dwell");
    assertTrue(unasked, unasked.contains("did not ask"));
    inbox.intent.cancel();
    String cancelled = Device.shell("apksim gms-location geofence b enter");
    assertTrue(cancelled, cancelled.contains("cancelled the PendingIntent"));
  }

  @Test
  public void theCommandNeedsNoLocation() throws Exception {
    Device.location("none");
    assertTrue(Device.shell("apksim gms-location").startsWith("location=none "));
    await(client.addGeofences(request(0, westminster("a").setLoiteringDelay(1000)
        .setTransitionTypes(ALL | Geofence.GEOFENCE_TRANSITION_DWELL).build()), inbox.intent));
    for (String how : List.of("enter", "dwell", "exit")) {
      assertEquals("ok", Device.shell("apksim gms-location geofence a " + how));
      GeofencingEvent event = GeofencingEvent.fromIntent(nextIntent());
      assertEquals(List.of("enter", "exit", "", "dwell").indexOf(how) + 1, event.getGeofenceTransition());
      float[] distance = new float[1];
      Location.distanceBetween(51.5007, -0.1246, event.getTriggeringLocation().getLatitude(),
          event.getTriggeringLocation().getLongitude(), distance);
      assertEquals(how, !how.equals("exit"), distance[0] <= 200);
    }
  }

  @Test
  public void aHundredAreAllowed() throws Exception {
    List<Geofence> fences = new ArrayList<>();
    for (int i = 0; i < 101; i++) fences.add(westminster("g" + i).build());
    try {
      await(client.addGeofences(request(0, fences.toArray(Geofence[]::new)), inbox.intent));
      fail("101 geofences were taken");
    } catch (ApiException e) {
      assertEquals(GeofenceStatusCodes.GEOFENCE_TOO_MANY_GEOFENCES, e.getStatusCode());
    }
    await(client.addGeofences(request(0, fences.subList(0, 100).toArray(Geofence[]::new)), inbox.intent));
  }

  @Test
  public void theLocationInTheBackgroundIsNeeded() throws Exception {
    Device.revoke(Manifest.permission.ACCESS_BACKGROUND_LOCATION);
    try {
      await(client.addGeofences(request(0, westminster("a").build()), inbox.intent));
      fail("added without the permission");
    } catch (ApiException e) {
      assertEquals(GeofenceStatusCodes.GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION, e.getStatusCode());
    }
  }

  @Test
  public void aRouteCrossesAGeofence() throws Exception {
    await(client.addGeofences(request(0, new Geofence.Builder().setRequestId("start").setCircularRegion(37.3421, -122.0090, 60)
        .setExpirationDuration(Geofence.NEVER_EXPIRE).setTransitionTypes(ALL).build()), inbox.intent));
    location("run");  // from 800 m north of the middle of the loop
    assertEquals("1 start", event());
    assertNotNull("not left", next(inbox.sent, 40_000));
  }
}

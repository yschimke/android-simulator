package ee.schimke.composeai.samples.play.location;

import static ee.schimke.composeai.samples.play.location.Device.await;
import static ee.schimke.composeai.samples.play.location.Device.location;
import static ee.schimke.composeai.samples.play.location.Device.move;
import static ee.schimke.composeai.samples.play.location.Device.next;
import static ee.schimke.composeai.samples.play.location.Device.pause;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.Location;
import android.os.Looper;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.location.CurrentLocationRequest;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationAvailability;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationListener;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.LocationSettingsRequest;
import com.google.android.gms.location.LocationSettingsResponse;
import com.google.android.gms.location.Priority;
import com.google.android.gms.tasks.CancellationTokenSource;
import com.google.android.gms.tasks.Task;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Updates, the current location and the settings check of an unmodified play-services-location client. */
@RunWith(AndroidJUnit4.class)
public final class LocationUpdatesTest {
  private static final double DELTA = 0.0001;
  private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
  private final FusedLocationProviderClient client = LocationServices.getFusedLocationProviderClient(context);
  private final Queue<Location> fixes = new ConcurrentLinkedQueue<>();
  private final Queue<Boolean> available = new ConcurrentLinkedQueue<>();
  private final LocationCallback callback = new LocationCallback() {
    @Override
    public void onLocationResult(LocationResult result) {
      fixes.addAll(result.getLocations());
    }

    @Override
    public void onLocationAvailability(LocationAvailability availability) {
      available.add(availability.isLocationAvailable());
    }
  };

  @Before
  public void start() throws Exception {
    move("51.5007", "-0.1246");
  }

  @After
  public void stop() throws Exception {
    await(client.removeLocationUpdates(callback));
  }

  private static LocationRequest.Builder everySecond() {
    return new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000);
  }

  /** The next fix at {@code latitude}, passing over those from before a move. */
  private Location fixAt(double latitude) throws Exception {
    long end = SystemClock.uptimeMillis() + 5000;
    while (true) {
      Location l = next(fixes, end - SystemClock.uptimeMillis());
      assertNotNull("no fix at " + latitude, l);
      if (Math.abs(l.getLatitude() - latitude) < DELTA) return l;
    }
  }

  @Test
  public void aCallbackIsToldOfEachMove() throws Exception {
    await(client.requestLocationUpdates(everySecond().build(), callback, Looper.getMainLooper()));
    assertEquals(-0.1246, fixAt(51.5007).getLongitude(), DELTA);
    assertEquals(true, next(available, 5000));
    move("48.8584", "2.2945");
    assertEquals("fused", fixAt(48.8584).getProvider());
    location("none");
    assertEquals(false, next(available, 5000));
    move("51.5007", "-0.1246");
    assertEquals(true, next(available, 5000));
  }

  @Test
  public void aRemovedCallbackIsToldNothing() throws Exception {
    await(client.requestLocationUpdates(everySecond().build(), callback, Looper.getMainLooper()));
    fixAt(51.5007);
    await(client.removeLocationUpdates(callback));
    fixes.clear();
    move("48.8584", "2.2945");
    assertNull(next(fixes, 1500));
  }

  /** The request for the same callback again takes the place of the first. */
  @Test
  public void aSecondRequestReplacesTheFirst() throws Exception {
    await(client.requestLocationUpdates(everySecond().build(), callback, Looper.getMainLooper()));
    await(client.requestLocationUpdates(everySecond().setMaxUpdates(1).build(), callback, Looper.getMainLooper()));
    fixAt(51.5007);
    SystemClock.sleep(300);
    fixes.clear();
    move("48.8584", "2.2945");
    assertNull(next(fixes, 1500));
  }

  /** The smallest interval is for fixes that other apps cause, of which there are none. */
  @Test
  public void theSmallestIntervalDoesNotMakeFixesSooner() throws Exception {
    await(client.requestLocationUpdates(
        new LocationRequest.Builder(60_000).setMinUpdateIntervalMillis(1000).build(), callback, Looper.getMainLooper()));
    fixAt(51.5007);
    fixes.clear();
    assertNull(next(fixes, 2500));
  }

  /** An app that shuts its executor down and leaves its request is not to blame for the next fix. */
  @Test
  public void aCallbackWhoseExecutorIsGoneHurtsNobody() throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    await(client.requestLocationUpdates(everySecond().build(), executor, location -> {}));
    executor.shutdown();
    await(client.requestLocationUpdates(everySecond().build(), callback, Looper.getMainLooper()));
    move("48.8584", "2.2945");
    fixAt(48.8584);
  }

  /** The same for what is told first, that there is a location at all. */
  @Test
  public void anAvailabilityThatIsNotTakenHurtsNobody() throws Exception {
    location("none");
    ExecutorService executor = Executors.newSingleThreadExecutor();
    LocationCallback gone = new LocationCallback() {};
    await(client.requestLocationUpdates(everySecond().build(), executor, gone));
    executor.shutdown();
    await(client.requestLocationUpdates(everySecond().build(), callback, Looper.getMainLooper()));
    assertEquals(false, next(available, 5000));
    move("48.8584", "2.2945");
    assertEquals(true, next(available, 5000));
    fixAt(48.8584);
    await(client.removeLocationUpdates(gone));
  }

  @Test
  public void aListenerGetsAsManyUpdatesAsItAskedFor() throws Exception {
    LocationListener listener = fixes::add;
    await(client.requestLocationUpdates(everySecond().setMaxUpdates(2).build(), listener, Looper.getMainLooper()));
    assertNotNull(next(fixes, 5000));
    assertNotNull(next(fixes, 5000));
    assertNull(next(fixes, 1500));
    await(client.removeLocationUpdates(listener));
  }

  @Test
  public void updatesAreNotSoonerThanTheirInterval() throws Exception {
    await(client.requestLocationUpdates(
        new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 60_000).build(), callback, Looper.getMainLooper()));
    fixAt(51.5007);
    move("48.8584", "2.2945");
    assertNull(next(fixes, 1500));
  }

  @Test
  public void smallMovesAreNotDelivered() throws Exception {
    await(client.requestLocationUpdates(
        everySecond().setMinUpdateDistanceMeters(500).build(), callback, Looper.getMainLooper()));
    fixAt(51.5007);
    move("51.5010", "-0.1246");
    assertNull(next(fixes, 1500));
    move("51.6", "-0.1246");
    fixAt(51.6);
  }

  @Test
  public void aPendingIntentCarriesTheResult() throws Exception {
    Queue<Intent> sent = new ConcurrentLinkedQueue<>();
    BroadcastReceiver receiver = new BroadcastReceiver() {
      @Override
      public void onReceive(Context c, Intent intent) {
        sent.add(intent);
      }
    };
    context.registerReceiver(receiver, new IntentFilter("ee.schimke.composeai.samples.play.location.FIX"), Context.RECEIVER_NOT_EXPORTED);
    PendingIntent intent = PendingIntent.getBroadcast(context, 1,
        new Intent("ee.schimke.composeai.samples.play.location.FIX").setPackage(context.getPackageName()), PendingIntent.FLAG_MUTABLE);
    try {
      await(client.requestLocationUpdates(everySecond().build(), intent));
      Intent got = next(sent, 5000);
      assertNotNull(got);
      assertTrue(LocationResult.hasResult(got));
      assertEquals(51.5007, LocationResult.extractResult(got).getLastLocation().getLatitude(), DELTA);
    } finally {
      await(client.removeLocationUpdates(intent));
      sent.clear();
      assertNull(next(sent, 1500));
      context.unregisterReceiver(receiver);
    }
  }

  @Test
  public void theCurrentLocationIsTheDevices() throws Exception {
    assertEquals(51.5007, await(client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)).getLatitude(), DELTA);
    CurrentLocationRequest coarse = new CurrentLocationRequest.Builder()
        .setGranularity(com.google.android.gms.location.Granularity.GRANULARITY_COARSE).build();
    assertEquals(2000f, await(client.getCurrentLocation(coarse, null)).getAccuracy(), 0.1f);
  }

  @Test
  public void theCurrentLocationWaitsForAFix() throws Exception {
    location("none");
    Task<Location> waiting = client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null);
    SystemClock.sleep(300);
    assertFalse(waiting.isComplete());
    move("48.8584", "2.2945");
    assertEquals(48.8584, await(waiting).getLatitude(), DELTA);
  }

  @Test
  public void theCurrentLocationIsNullWhenTimeIsUpOrCancelled() throws Exception {
    location("none");
    assertNull(await(client.getCurrentLocation(new CurrentLocationRequest.Builder().setDurationMillis(300).build(), null)));
    CancellationTokenSource cancel = new CancellationTokenSource();
    Task<Location> cancelled = client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancel.getToken());
    cancel.cancel();
    long end = SystemClock.uptimeMillis() + 5000;
    while (!cancelled.isComplete() && SystemClock.uptimeMillis() < end) pause();
    assertTrue(cancelled.isCanceled());
  }

  @Test
  public void aLocationIsAvailableOnceAskedFor() throws Exception {
    await(client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null));
    assertTrue(await(client.getLocationAvailability()).isLocationAvailable());
    await(client.flushLocations());
  }

  @Test
  public void theSettingsAreAsWanted() throws Exception {
    LocationSettingsResponse response = await(LocationServices.getSettingsClient(context).checkLocationSettings(
        new LocationSettingsRequest.Builder().addLocationRequest(everySecond().build()).build()));
    assertTrue(response.getLocationSettingsStates().isLocationUsable());
    assertTrue(await(LocationServices.getSettingsClient(context).isGoogleLocationAccuracyEnabled()));
  }
}

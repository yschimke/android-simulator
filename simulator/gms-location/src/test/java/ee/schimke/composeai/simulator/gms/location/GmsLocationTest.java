package ee.schimke.composeai.simulator.gms.location;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.ResolvableApiException;
import com.google.android.gms.tasks.Task;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GmsLocationTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private GmsLocation location;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    location = GmsLocation.installForTest(null, queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    GmsLocation.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void fusedClientRegisteredAsSimulatedApi() {
    Object fused = GmsLocationClients.fusedClient(null, loader);
    assertTrue(GmsLocationClients.isLocationClient(fused));
    assertTrue(PlayServices.isSimulatedApi(fused));
    assertEquals(PlayServices.SUCCESS, PlayServices.apiStatus(PlayServices.isSimulatedApi(fused)));
  }

  private static Object call(Object target, String method, Class<?>[] types, Object... args)
      throws Exception {
    Method m = target.getClass().getMethod(method, types);
    m.setAccessible(true);
    return m.invoke(target, args);
  }

  @Test
  public void getLastLocationAndAvailabilityRespectState() throws Exception {
    Object fused = GmsLocationClients.fusedClient(null, loader);

    Task<?> t1 = (Task<?>) call(fused, "getLastLocation", new Class<?>[0]);
    assertFalse("Task must complete asynchronously on main executor", t1.isComplete());
    drain();
    assertTrue(t1.isSuccessful());
    assertNull(t1.getResult());

    Task<?> a0 = (Task<?>) call(fused, "getLocationAvailability", new Class<?>[0]);
    drain();
    assertTrue(a0.isSuccessful());
    assertFalse(
        "Not until the app asks for a location, as on an emulator",
        (Boolean) call(a0.getResult(), "isLocationAvailable", new Class<?>[0]));

    call(fused, "getCurrentLocation", new Class<?>[] {int.class, Object.class}, 100, null);
    drain();
    Task<?> a1 = (Task<?>) call(fused, "getLocationAvailability", new Class<?>[0]);
    drain();
    assertTrue(a1.isSuccessful());
    assertTrue((Boolean) call(a1.getResult(), "isLocationAvailable", new Class<?>[0]));

    location.command(new JSONObject().put("available", false));
    Task<?> a2 = (Task<?>) call(fused, "getLocationAvailability", new Class<?>[0]);
    drain();
    assertFalse((Boolean) call(a2.getResult(), "isLocationAvailable", new Class<?>[0]));
  }

  @Test
  public void settingsClientSucceedsWhenEnabledAndReturnsResolvableExceptionWhenDisabled()
      throws Exception {
    Object settings = GmsLocationClients.settingsClient(null, loader);

    Task<?> okTask =
        (Task<?>) call(settings, "checkLocationSettings", new Class<?>[] {Object.class}, new Object());
    drain();
    assertTrue(okTask.isSuccessful());
    assertNotNull(okTask.getResult());

    location.command(new JSONObject().put("settingsEnabled", false));
    Task<?> failTask =
        (Task<?>) call(settings, "checkLocationSettings", new Class<?>[] {Object.class}, new Object());
    drain();
    assertFalse(failTask.isSuccessful());
    assertTrue(
        "Expected ResolvableApiException, got " + failTask.getException(),
        failTask.getException() instanceof ResolvableApiException);
    assertEquals(
        GmsLocationTasks.STATUS_RESOLUTION_REQUIRED,
        ((ApiException) failTask.getException()).getStatusCode());
  }

  @Test
  public void clientsFailWhenPlayServicesMissing() throws Exception {
    PlayServices.set(PlayServices.State.NONE);
    Object fused = GmsLocationClients.fusedClient(null, loader);
    Task<?> task = (Task<?>) call(fused, "getLastLocation", new Class<?>[0]);
    drain();
    assertFalse(task.isSuccessful());
    assertTrue(task.getException() instanceof ApiException);
    assertEquals(PlayServices.SERVICE_MISSING, ((ApiException) task.getException()).getStatusCode());
  }

  @Test
  public void activityRecognitionCommandUpdatesState() throws Exception {
    JSONObject reply =
        location.command(new JSONObject().put("activity", "WALKING").put("confidence", 92));
    assertEquals("WALKING", reply.getString("activity"));
    assertEquals(92, reply.getInt("activityConfidence"));

    JSONObject cleared = location.command(new JSONObject().put("action", "clear"));
    assertEquals("STILL", cleared.getString("activity"));
    assertEquals(100, cleared.getInt("activityConfidence"));
  }

  @Test
  public void haversineDistanceAccuracy() {
    // Same point -> 0 m
    assertEquals(0.0, GmsLocation.haversineMeters(37.422, -122.084, 37.422, -122.084), 0.01);
    // ~111.19 km per degree of latitude
    double oneDegLat = GmsLocation.haversineMeters(0.0, 0.0, 1.0, 0.0);
    assertEquals(111_195.0, oneDegLat, 200.0);
  }

  @Test
  public void installPreservesExistingStartupEngine() {
    GmsLocation before = GmsLocation.current();
    assertNotNull(before);
    GmsLocation after = GmsLocation.install(null);
    assertEquals("Session install must preserve startup-created engine", before, after);
  }

  @Test
  public void nonPublicCallbackSubclassReceivesAvailabilityUpdates() throws Exception {
    java.util.concurrent.atomic.AtomicBoolean received =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    // Anonymous subclass of package-private test LocationCallback.
    Object callback =
        Class.forName("com.google.android.gms.location.TestLocationApi", true, loader)
            .getMethod("newAvailabilityCallback", java.util.function.Consumer.class)
            .invoke(null, (java.util.function.Consumer<Boolean>) received::set);
    location.registerLocationCallback(callback, Runnable::run);
    location.command(new JSONObject().put("available", false));
    assertFalse("Non-public LocationCallback subclass must receive availability update", received.get());
  }

  @Test
  public void passesMinIntervalEnforcesMinimumUpdateInterval() {
    assertTrue(GmsLocation.passesMinInterval(Long.MIN_VALUE, 1000L, 5000L));
    assertFalse(GmsLocation.passesMinInterval(1000L, 4999L, 5000L));
    assertFalse(GmsLocation.passesMinInterval(1000L, 5999L, 5000L));
    assertTrue(GmsLocation.passesMinInterval(1000L, 6000L, 5000L));
    assertTrue(GmsLocation.passesMinInterval(1000L, 1000L, 0L));
  }

  @Test
  public void setMockLocationFailsWhenMockModeDisabled() throws Exception {
    Object fused = GmsLocationClients.fusedClient(null, loader);
    Task<?> task =
        (Task<?>)
            call(
                fused,
                "setMockLocation",
                new Class<?>[] {android.location.Location.class},
                (Object) null);
    drain();
    assertFalse(task.isSuccessful());
    assertTrue(task.getException() instanceof ApiException);
    assertEquals(10, ((ApiException) task.getException()).getStatusCode());
  }

  @Test
  public void locationCallsFailWithoutTheirPermissionsAsPlayServicesWordsIt() throws Exception {
    FakeContext context = attachContext(37);
    Object fused = GmsLocationClients.fusedClient(null, loader);
    Object geofencing = GmsLocationClients.geofencingClient(null, loader);
    String neither =
        "uid 10235 does not have any of [android.permission.ACCESS_FINE_LOCATION,"
            + " android.permission.ACCESS_COARSE_LOCATION].";

    assertRefused(neither, call(fused, "getLastLocation", new Class<?>[0]));
    assertRefused(neither, call(fused, "getLocationAvailability", new Class<?>[0]));
    // Flushing names them the other way round.
    assertRefused(
        "uid 10235 does not have any of [android.permission.ACCESS_COARSE_LOCATION,"
            + " android.permission.ACCESS_FINE_LOCATION].",
        call(fused, "flushLocations", new Class<?>[0]));
    // Removing needs no permission.
    Task<?> removed =
        (Task<?>)
            call(
                geofencing,
                "removeGeofences",
                new Class<?>[] {java.util.List.class},
                java.util.List.of("home"));
    drain();
    assertTrue(removed.isSuccessful());

    // Coarse location answers the fused calls, but a geofence needs fine.
    context.granted.add(GmsLocationClients.COARSE_LOCATION);
    Task<?> last = (Task<?>) call(fused, "getLastLocation", new Class<?>[0]);
    drain();
    assertTrue(last.isSuccessful());
    assertRefused(
        "uid 10235 does not have android.permission.ACCESS_FINE_LOCATION.",
        addGeofences(geofencing));
  }

  /**
   * A watch has no geofencing (Wear OS 6): with fine location, GEOFENCE_INSUFFICIENT_LOCATION_
   * PERMISSION until background location is granted too, then GEOFENCE_NOT_AVAILABLE.
   */
  @Test
  public void aWatchHasNoGeofences() throws Exception {
    String before = System.getProperty("composeai.simulator.formFactor");
    System.setProperty("composeai.simulator.formFactor", "wear");
    try {
      FakeContext context = attachContext(37);
      context.granted.add(GmsLocationClients.FINE_LOCATION);
      Object geofencing = GmsLocationClients.geofencingClient(null, loader);
      Task<?> foreground = (Task<?>) addGeofences(geofencing);
      drain();
      assertEquals(1004, ((ApiException) foreground.getException()).getStatusCode());
      context.granted.add(GmsLocationClients.BACKGROUND_LOCATION);
      Task<?> background = (Task<?>) addGeofences(geofencing);
      drain();
      assertEquals(1000, ((ApiException) background.getException()).getStatusCode());
      assertEquals("1000: ", background.getException().getMessage());
    } finally {
      if (before == null) System.clearProperty("composeai.simulator.formFactor");
      else System.setProperty("composeai.simulator.formFactor", before);
    }
  }

  @Test
  public void activityRecognitionNeedsItsPermissionEvenToRemove() throws Exception {
    FakeContext context = attachContext(37);
    Object client = GmsLocationClients.activityRecognitionClient(null, loader);
    String refusal = "Activity detection usage requires the ACTIVITY_RECOGNITION permission";
    assertRefused(
        refusal,
        call(
            client,
            "requestActivityUpdates",
            new Class<?>[] {long.class, android.app.PendingIntent.class},
            1000L,
            null));
    assertRefused(
        refusal,
        call(
            client,
            "removeActivityUpdates",
            new Class<?>[] {android.app.PendingIntent.class},
            (Object) null));

    context.granted.add("android.permission.ACTIVITY_RECOGNITION");
    Task<?> removed =
        (Task<?>)
            call(
                client,
                "removeActivityUpdates",
                new Class<?>[] {android.app.PendingIntent.class},
                (Object) null);
    drain();
    assertTrue(removed.isSuccessful());

    // Before targeting Android 10, it is Play services' own permission.
    FakeContext older = attachContext(28);
    older.granted.add("com.google.android.gms.permission.ACTIVITY_RECOGNITION");
    Task<?> request =
        (Task<?>)
            call(
                client,
                "removeActivityUpdates",
                new Class<?>[] {android.app.PendingIntent.class},
                (Object) null);
    drain();
    assertTrue(request.isSuccessful());
  }

  /** {@code addGeofences(GeofencingRequest, PendingIntent)}, found by name. */
  private static Object addGeofences(Object client) throws Exception {
    for (Method m : client.getClass().getMethods()) {
      if (m.getName().equals("addGeofences") && m.getParameterCount() == 2) {
        m.setAccessible(true);
        return m.invoke(client, null, null);
      }
    }
    throw new AssertionError("no addGeofences");
  }

  private void assertRefused(String message, Object task) {
    drain();
    Task<?> t = (Task<?>) task;
    assertTrue(t.isComplete());
    assertTrue(String.valueOf(t.getException()), t.getException() instanceof SecurityException);
    assertEquals(message, t.getException().getMessage());
  }

  /** An app context holding only the permissions a test grants, behind {@link #location}. */
  private FakeContext attachContext(int targetSdk) throws Exception {
    java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    f.setAccessible(true);
    sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
    FakeContext context = (FakeContext) unsafe.allocateInstance(FakeContext.class);
    context.granted = new java.util.HashSet<>();
    context.info =
        (android.content.pm.ApplicationInfo)
            unsafe.allocateInstance(android.content.pm.ApplicationInfo.class);
    context.info.uid = 10235;
    context.info.targetSdkVersion = targetSdk;
    context.loader = loader;
    java.lang.reflect.Field field = GmsLocation.class.getDeclaredField("context");
    field.setAccessible(true);
    field.set(location, context);
    return context;
  }

  private static final class FakeContext extends android.content.ContextWrapper {
    java.util.Set<String> granted;
    android.content.pm.ApplicationInfo info;
    ClassLoader loader;

    FakeContext() {
      super(null);
    }

    @Override
    public int checkSelfPermission(String permission) {
      return granted.contains(permission)
          ? android.content.pm.PackageManager.PERMISSION_GRANTED
          : android.content.pm.PackageManager.PERMISSION_DENIED;
    }

    @Override
    public android.content.pm.ApplicationInfo getApplicationInfo() {
      return info;
    }

    @Override
    public ClassLoader getClassLoader() {
      return loader;
    }
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import ee.schimke.composeai.simulator.launch.DataLayerHub;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowPowerManager;
import ee.schimke.composeai.simulator.world.NotificationService;
import ee.schimke.composeai.simulator.world.ThermalService;
import ee.schimke.composeai.simulator.world.World;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import kotlin.Unit;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * {@link WorldServices} against the device's world itself: the CLI's {@link DataLayerHub} and a
 * {@link World} serving {@link ThermalService}, in this JVM, with the app's framework in the
 * sandbox. {@code PowerManager}'s own code calls the world through {@code IThermalService}'s proxy,
 * and the world calls the app's {@code IThermalStatusListener} back over the same bus.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = {SimulatorShadowPowerManager.class})
public class WorldServicesTest {

  /** One hub and world for the class: the app joins the bus once, as a simulator does. */
  private static DataLayerHub hub;

  private static ThermalService thermal;

  private static NotificationService notifications;

  private Application app;

  @Before
  public void setUp() throws Exception {
    app = RuntimeEnvironment.getApplication();
    if (hub == null) {
      hub = new DataLayerHub(line -> Unit.INSTANCE).start();
      thermal = new ThermalService();
      notifications = new NotificationService();
      new World(List.of(thermal), World.SYSTEM, line -> Unit.INSTANCE, List.of(notifications))
          .connect(String.valueOf(hub.getPort()));
      System.setProperty(DeviceBus.BUS_PROPERTY, String.valueOf(hub.getPort()));
      System.setProperty(WorldServices.PROPERTY, "true");
      DeviceBus.start(app.getPackageName());
    }
    BinderParcels.serve(app);
    thermal.setStatus(ThermalService.STATUS_NONE);
    thermal.setHeadroom(Float.NaN);
    // Robolectric resets ServiceManager between tests; a simulator installs once, at its start.
    assertEquals(List.of("thermalservice"), WorldServices.install());
  }

  /** The bus's properties are the JVM's: later test classes run with no bus, as they expect. */
  @AfterClass
  public static void leaveTheBus() {
    System.clearProperty(DeviceBus.BUS_PROPERTY);
    System.clearProperty(WorldServices.PROPERTY);
    if (hub != null) hub.close();
    hub = null;
  }

  @Test
  public void theServiceIsTheWorldsBinderNotALocalOne() throws Exception {
    IBinder binder =
        ReflectionHelpers.callStaticMethod(
            Class.forName("android.os.ServiceManager"),
            "getService",
            ClassParameter.from(String.class, "thermalservice"));
    assertTrue(binder instanceof BinderParcels.Peer);
    assertNull(binder.queryLocalInterface(ThermalService.DESCRIPTOR));
    assertTrue(WorldServices.serves("thermalservice"));
  }

  @Test
  public void aPowerManagerMadeBeforeTheInstallReadsTheWorld() throws Exception {
    // As the simulator's device state takes the app context's PowerManager before the world joins:
    // a manager holding another IThermalService.
    PowerManager power = app.getSystemService(PowerManager.class);
    Class<?> service = Class.forName(ThermalService.DESCRIPTOR);
    ReflectionHelpers.setField(power, "mThermalService", ReflectionHelpers.createNullProxy(service));

    WorldServices.install();
    thermal.setStatus(ThermalService.STATUS_SEVERE);
    assertEquals(PowerManager.THERMAL_STATUS_SEVERE, power.getCurrentThermalStatus());
  }

  @Test
  public void powerManagerReadsTheWorldsStatus() {
    thermal.setStatus(ThermalService.STATUS_SEVERE);
    PowerManager power = app.getSystemService(PowerManager.class);
    assertEquals(PowerManager.THERMAL_STATUS_SEVERE, power.getCurrentThermalStatus());
  }

  @Test
  public void aFloatAnswerCrosses() {
    thermal.setHeadroom(0.75f);
    PowerManager power = app.getSystemService(PowerManager.class);
    // The platform's PowerManager answers NaN within 500 ms of its last update, as on a device.
    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
    assertEquals(0.75f, power.getThermalHeadroom(10), 0f);
  }

  @Test
  public void aListenerHearsTheStatusNowAndEachChangeOnTheMainThread() {
    PowerManager power = app.getSystemService(PowerManager.class);
    List<Integer> heard = new CopyOnWriteArrayList<>();
    List<Boolean> onMain = new CopyOnWriteArrayList<>();
    PowerManager.OnThermalStatusChangedListener listener =
        status -> {
          heard.add(status);
          onMain.add(Looper.myLooper() == Looper.getMainLooper());
        };
    power.addThermalStatusListener(listener);
    await(() -> heard.size() == 1);
    assertEquals(List.of(PowerManager.THERMAL_STATUS_NONE), heard);

    thermal.setStatus(ThermalService.STATUS_CRITICAL);
    await(() -> heard.size() == 2);
    assertEquals(PowerManager.THERMAL_STATUS_CRITICAL, (int) heard.get(1));
    assertEquals(List.of(true, true), onMain);

    power.removeThermalStatusListener(listener);
    assertTrue(thermal.getStatusListeners().isEmpty());
  }

  @Test
  public void aListenerRegisteredBeforeTheInstallHearsTheWorld() throws Exception {
    // As an app registering in Application.onCreate, before the simulator joins the world: the
    // shadow keeps the listener in Robolectric's own list.
    java.util.Set<?> installed = ReflectionHelpers.getStaticField(WorldServices.class, "installed");
    installed.clear();
    PowerManager power = app.getSystemService(PowerManager.class);
    List<Integer> heard = new CopyOnWriteArrayList<>();
    PowerManager.OnThermalStatusChangedListener listener = heard::add;
    power.addThermalStatusListener(listener);

    WorldServices.install();
    await(() -> heard.size() == 1);
    thermal.setStatus(ThermalService.STATUS_LIGHT);
    await(() -> heard.size() == 2);
    assertEquals(PowerManager.THERMAL_STATUS_LIGHT, (int) heard.get(1));

    power.removeThermalStatusListener(listener);
    assertTrue(thermal.getStatusListeners().isEmpty());
  }

  @Test
  public void aListenerAdoptedFromAnotherManagerIsRemovedThroughAny() throws Exception {
    java.util.Set<?> installed = ReflectionHelpers.getStaticField(WorldServices.class, "installed");
    installed.clear();
    // An activity's PowerManager is its own, not the application context's.
    PowerManager own =
        (PowerManager)
            ReflectionHelpers.callConstructor(
                PowerManager.class,
                ClassParameter.from(android.content.Context.class, app),
                ClassParameter.from(
                    Class.forName("android.os.IPowerManager"), null),
                ClassParameter.from(Class.forName(ThermalService.DESCRIPTOR), null),
                ClassParameter.from(android.os.Handler.class, null));
    PowerManager.OnThermalStatusChangedListener listener = status -> {};
    own.addThermalStatusListener(listener);
    WorldServices.install();
    await(() -> thermal.getStatusListeners().size() == 1);

    own.removeThermalStatusListener(listener);
    assertTrue(thermal.getStatusListeners().isEmpty());
  }

  @Test
  public void theAppsNotificationsAreTheWorldsToo() throws Exception {
    shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    android.app.NotificationManager manager =
        app.getSystemService(android.app.NotificationManager.class);
    manager.createNotificationChannel(
        new android.app.NotificationChannel(
            "chat", "Chat", android.app.NotificationManager.IMPORTANCE_HIGH));
    android.app.PendingIntent open =
        android.app.PendingIntent.getActivity(
            app,
            0,
            new android.content.Intent("open"),
            android.app.PendingIntent.FLAG_IMMUTABLE);
    android.app.Notification posted =
        new android.app.Notification.Builder(app, "chat")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Ada")
            .setContentText("Lunch?")
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(
                new android.app.Notification.Action.Builder(null, "Open", open).build())
            .build();
    NotificationStream stream =
        new NotificationStream(app, new Navigator(app, Protocol.create()), Protocol.create());
    stream.cycle();
    manager.notify("chat", 42, posted);
    stream.cycle();

    await(() -> notifications.notifications().size() == 1);
    NotificationService.Posted item = notifications.notifications().get(0);
    assertEquals(app.getPackageName(), item.getPkg());
    assertEquals("chat:42", item.getKey());
    assertTrue(item.getShown());
    assertTrue(item.getHeadsUp());
    org.json.JSONObject body = new org.json.JSONObject(item.getBody().toString());
    assertEquals("Ada", body.getString("title"));
    assertEquals(4, body.getJSONObject("channel").getInt("importance"));
    assertTrue(body.getBoolean("autoCancel"));
    org.json.JSONObject intent = body.getJSONObject("contentIntent");
    assertEquals(app.getPackageName(), intent.getString("owner"));
    assertEquals(DeviceBus.LIFE, intent.getString("life"));
    assertEquals(
        intent.toString(),
        body.getJSONArray("actions").getJSONObject(0).getJSONObject("intent").toString());
    assertTrue(body.isNull("deleteIntent"));
    // The world sends the reference back as the token: it names this app's own PendingIntent.
    assertTrue(
        PendingIntentTokens.read(
                intent.getString("owner")
                    + "\u0001"
                    + intent.getString("life")
                    + "\u0001"
                    + intent.getLong("id"))
            == open);

    // Turning the app's notifications off hides it: the world hears it again, not shown.
    shadowOf(manager).setNotificationsEnabled(false);
    stream.cycle();
    await(() -> !notifications.notifications().get(0).getShown());
    assertEquals(
        "notifications disabled for the app",
        new org.json.JSONObject(notifications.notifications().get(0).getBody().toString())
            .getString("hiddenBecause"));
    shadowOf(manager).setNotificationsEnabled(true);
    stream.cycle();
    await(() -> notifications.notifications().get(0).getShown());

    // So does revoking POST_NOTIFICATIONS, which no channel or app setting shows, from an app that
    // targets 33 or later (it does not decide for one targeting less).
    int targetSdk = app.getApplicationInfo().targetSdkVersion;
    app.getApplicationInfo().targetSdkVersion = 34;
    shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    stream.cycle();
    await(() -> !notifications.notifications().get(0).getShown());
    assertEquals(
        "POST_NOTIFICATIONS denied",
        new org.json.JSONObject(notifications.notifications().get(0).getBody().toString())
            .getString("hiddenBecause"));
    shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    app.getApplicationInfo().targetSdkVersion = targetSdk;

    manager.cancel("chat", 42);
    stream.cycle();
    await(() -> notifications.notifications().isEmpty());
  }

  /** Lets the main looper run until [done]: callbacks arrive on binder threads, then post to it. */
  private static void await(BooleanSupplier done) {
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (!done.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out");
      shadowOf(Looper.getMainLooper()).idle();
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }
  }
}

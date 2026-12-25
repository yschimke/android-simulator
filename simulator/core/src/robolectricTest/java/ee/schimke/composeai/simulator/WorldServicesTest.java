package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import ee.schimke.composeai.simulator.launch.DataLayerHub;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowPowerManager;
import ee.schimke.composeai.simulator.world.DeviceStateService;
import ee.schimke.composeai.simulator.world.NotificationService;
import ee.schimke.composeai.simulator.world.PendingIntentService;
import ee.schimke.composeai.simulator.world.ThermalService;
import ee.schimke.composeai.simulator.world.World;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import kotlin.Unit;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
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
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowPowerManager.class})
public class WorldServicesTest {

  /** One hub and world for the class: the app joins the bus once, as a simulator does. */
  private static DataLayerHub hub;

  private static ThermalService thermal;

  private static PendingIntentService pendingIntents;

  private static NotificationService notifications;

  private static DeviceStateService deviceState;

  private static World world;

  private Application app;

  @BeforeEach
  public void setUp() throws Exception {
    app = RuntimeEnvironment.getApplication();
    if (hub == null) {
      hub = new DataLayerHub(line -> Unit.INSTANCE).start();
      thermal = new ThermalService();
      pendingIntents = new PendingIntentService();
      notifications = new NotificationService(pendingIntents);
      deviceState = new DeviceStateService();
      world =
          new World(
                  List.of(thermal),
                  World.SYSTEM,
                  line -> Unit.INSTANCE,
                  List.of(pendingIntents, notifications, deviceState))
              .connect(String.valueOf(hub.getPort()));
      System.setProperty(DeviceBus.BUS_PROPERTY, String.valueOf(hub.getPort()));
      System.setProperty(WorldServices.PROPERTY, "true");
      // Another app on the device, whose shade draws this app's notifications.
      System.setProperty(DeviceBus.PEERS_PROPERTY, "peer.apk");
      DeviceBus.start(app.getPackageName());
    }
    BinderParcels.serve(app);
    PendingIntentRecords.serve(app);
    thermal.setStatus(ThermalService.STATUS_NONE);
    thermal.setHeadroom(Float.NaN);
    // Robolectric resets ServiceManager between tests; a simulator installs once, at its start.
    assertEquals(List.of("thermalservice"), WorldServices.install());
  }

  /** This app's one post in [notifications], as the world keeps it. */
  private static String ownPost(NotificationService notifications) {
    return notifications.notifications().stream()
        .filter(n -> n.getPkg().equals(RuntimeEnvironment.getApplication().getPackageName()))
        .findFirst()
        .map(n -> n.getBody().toString())
        .orElse("");
  }

  /** The bus's properties are the JVM's: later test classes run with no bus, as they expect. */
  @AfterAll
  public static void leaveTheBus() {
    System.clearProperty(DeviceBus.BUS_PROPERTY);
    System.clearProperty(WorldServices.PROPERTY);
    System.clearProperty(DeviceBus.PEERS_PROPERTY);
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
  public void aRequestTheWorldCannotDoFailsWithItsErrorCode() throws Exception {
    BusError noOp = failure(DeviceBus.request(World.SYSTEM, "teleport", new JSONObject()));
    assertEquals(BusError.UNKNOWN_TRANSACTION, noOp.code);

    JSONObject act =
        new JSONObject().put("package", "com.example.nobody").put("key", "5").put("act", "tap");
    BusError refused = failure(DeviceBus.request(World.SYSTEM, "notificationAct", act));
    assertEquals(BusError.EX_ILLEGAL_STATE, refused.code);
    assertEquals("no notification 5 of com.example.nobody", refused.getMessage());
  }

  private static BusError failure(java.util.concurrent.Future<JSONObject> request)
      throws Exception {
    try {
      fail("answered " + request.get(10, java.util.concurrent.TimeUnit.SECONDS));
      throw new AssertionError();
    } catch (java.util.concurrent.ExecutionException e) {
      return (BusError) e.getCause();
    }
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
  public void theBatteryNetworksAndClockAreTheDevicesForEveryApp() throws Exception {
    DeviceState battery = new DeviceState(app, new Navigator(app, Protocol.create()));
    NetworkSim.connect(app);
    DeviceClock clock = new DeviceClock(app);
    try {
      WorldDeviceState state = WorldDeviceState.join(battery, clock);
      // Joining a world with none of them, this app's are the device's.
      await(
          () -> {
            state.cycle();
            return deviceState.part("battery") != null
                && deviceState.part("network") != null
                && deviceState.part("clock") != null;
          });

      // This app's change is the device's.
      battery.command(
          "battery", new org.json.JSONObject().put("level", 15).put("plugged", "none"));
      await(
          () -> {
            state.cycle();
            return "15".equals(String.valueOf(deviceState.part("battery").get("level")));
          });

      List<String> heard = new CopyOnWriteArrayList<>();
      android.content.BroadcastReceiver receiver =
          new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context context, android.content.Intent intent) {
              heard.add(intent.getAction());
            }
          };
      android.content.IntentFilter filter = new android.content.IntentFilter();
      filter.addAction(android.content.Intent.ACTION_POWER_CONNECTED);
      filter.addAction(android.content.Intent.ACTION_TIME_CHANGED);
      filter.addAction(android.net.ConnectivityManager.CONNECTIVITY_ACTION);
      app.registerReceiver(receiver, filter);

      try (Peer peer = new Peer(hub.getPort(), "com.example.peer")) {
        // Another app plugs the charger in: this app's battery is plugged in, and it hears so.
        org.json.JSONObject plugged =
            new org.json.JSONObject(battery.batteryPart().toString())
                .put("level", 42)
                .put("plugged", "usb");
        peer.request(
            WorldServices.SYSTEM,
            WorldDeviceState.SET,
            new org.json.JSONObject().put("battery", plugged));
        android.os.BatteryManager manager = app.getSystemService(android.os.BatteryManager.class);
        await(
            () ->
                manager.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) == 42);
        assertTrue(manager.isCharging());
        assertEquals(plugged.toString(), battery.batteryPart().toString());

        // It switches the device to mobile data: this app's default network is cellular.
        org.json.JSONObject cellular =
            new org.json.JSONObject(NetworkSim.get().devicePart().toString())
                .put("mode", "cellular");
        peer.request(
            WorldServices.SYSTEM,
            WorldDeviceState.SET,
            new org.json.JSONObject().put("network", cellular));
        await(() -> "cellular".equals(NetworkSim.get().state().optString("default")));

        // It turned Wi-Fi off, then airplane mode on: turning airplane mode off here leaves Wi-Fi
        // off, as it would there, whatever this app's own radio was when it followed.
        org.json.JSONObject airplane =
            new org.json.JSONObject(cellular.toString())
                .put("airplane", true)
                .put("wifi", false)
                .put("wifiBeforeAirplane", false);
        peer.request(
            WorldServices.SYSTEM,
            WorldDeviceState.SET,
            new org.json.JSONObject().put("network", airplane));
        await(() -> NetworkSim.get().devicePart().optBoolean("airplane"));
        NetworkSim.get().command(new org.json.JSONObject().put("airplane", false));
        assertFalse(NetworkSim.get().devicePart().getBoolean("wifi"));

        // It sets the clock: this app's clock reads it, frozen, and hears the time changed.
        long noon = 1_900_000_000_000L;
        org.json.JSONObject set =
            new org.json.JSONObject(clock.part().toString())
                .put("wallMillis", noon)
                .put("at", System.currentTimeMillis())
                .put("frozen", true);
        peer.request(
            WorldServices.SYSTEM, WorldDeviceState.SET, new org.json.JSONObject().put("clock", set));
        await(() -> clock.nowMillis() == noon);
        await(() -> heard.contains(android.content.Intent.ACTION_TIME_CHANGED));
        assertTrue(heard.contains(android.content.Intent.ACTION_POWER_CONNECTED));
        assertTrue(heard.contains(android.net.ConnectivityManager.CONNECTIVITY_ACTION));

        // A frozen clock moved by half a second is moved here too: it never catches up.
        org.json.JSONObject later =
            new org.json.JSONObject(set.toString()).put("wallMillis", noon + 500);
        peer.request(
            WorldServices.SYSTEM,
            WorldDeviceState.SET,
            new org.json.JSONObject().put("clock", later));
        await(() -> clock.nowMillis() == noon + 500);

        // A 24-hour clock set elsewhere is this app's setting too, which its bar's DateFormat reads.
        peer.request(
            WorldServices.SYSTEM,
            WorldDeviceState.SET,
            new org.json.JSONObject()
                .put("clock", new org.json.JSONObject(later.toString()).put("is24Hour", true)));
        await(() -> android.text.format.DateFormat.is24HourFormat(app));

        // The state asked for while joining, overtaken by a later change, is not followed.
        org.json.JSONObject stale =
            new org.json.JSONObject(battery.batteryPart().toString()).put("level", 7);
        state.follow(new org.json.JSONObject().put("battery", stale).put("version", 1));
        assertEquals(42, battery.batteryPart().getInt("level"));

        // What this app followed, it does not send back as its own change.
        String before = String.valueOf(deviceState.part("clock"));
        state.cycle();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(before, String.valueOf(deviceState.part("clock")));
      } finally {
        app.unregisterReceiver(receiver);
      }
    } finally {
      DeviceClock.resetCurrent();
    }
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
    // Its intents are records the world holds, recorded before the post: the action's is the
    // content intent's, as it is the same PendingIntent.
    org.json.JSONObject intent = body.getJSONObject("contentIntent");
    assertEquals(
        intent.toString(),
        body.getJSONArray("actions").getJSONObject(0).getJSONObject("intent").toString());
    assertTrue(!intent.optBoolean("mutable"));
    assertTrue(body.isNull("deleteIntent"));
    assertTrue(!body.getBoolean("foregroundService"));
    PendingIntentService.Record record = pendingIntents.record(intent.getLong("id"));
    assertEquals(app.getPackageName(), record.getPkg());
    assertEquals("activity", record.getKind());
    assertEquals(
        "open",
        new org.json.JSONObject(record.getIntents().get(0).toString()).getString("action"));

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

  @Test
  public void anotherAppsNotificationsAreInTheShadeAndActedOnByTheirOwner() throws Exception {
    shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    android.app.NotificationManager manager =
        app.getSystemService(android.app.NotificationManager.class);
    manager.createNotificationChannel(
        new android.app.NotificationChannel(
            "chat", "Chat", android.app.NotificationManager.IMPORTANCE_HIGH));
    NotificationStream stream =
        new NotificationStream(app, new Navigator(app, Protocol.create()), Protocol.create());
    List<org.json.JSONObject> answers = new CopyOnWriteArrayList<>();
    stream.onActed(answers::add);
    // This app draws its notifications for the others' shades.
    stream.drawViews(
        item -> new Protocol.Json().put("widthPx", 1000).put("density", 2.5).object());
    stream.cycle();

    try (Peer peer = new Peer(hub.getPort(), "com.example.peer")) {
      // The peer posts a notification with a reply action; this app's shade lists it.
      org.json.JSONObject post =
          new org.json.JSONObject()
              .put("package", "com.example.peer")
              .put("key", "7")
              .put("id", 7)
              .put("channel", new org.json.JSONObject().put("id", "messages"))
              .put("title", "Grace")
              .put("text", "Coffee?")
              .put("shown", true)
              .put("headsUp", true)
              .put("postTime", System.currentTimeMillis())
              .put("contentIntent", new org.json.JSONObject().put("id", 1))
              .put("deleteIntent", org.json.JSONObject.NULL)
              .put(
                  "actions",
                  new org.json.JSONArray()
                      .put(
                          new org.json.JSONObject()
                              .put("title", "Reply")
                              .put(
                                  "remoteInputs",
                                  new org.json.JSONArray()
                                      .put(
                                          new org.json.JSONObject()
                                              .put("key", "text")
                                              .put("label", "Reply")
                                              .put("choices", new org.json.JSONArray())
                                              .put("freeForm", true)))));
      assertEquals("{}", peer.request(World.SYSTEM, "notificationPost", post).toString());
      await(() -> stream.active("com.example.peer/7"));
      NotificationStream.Item item =
          stream.item(
              new Protocol.Json().put("package", "com.example.peer").put("key", "7").object());
      assertTrue(stream.shown().contains(item));
      assertTrue(stream.headsUp(item));
      assertNull(stream.whyHidden(item));
      assertEquals(
          "Grace",
          item.notification
              .extras
              .getCharSequence(android.app.Notification.EXTRA_TITLE)
              .toString());
      assertEquals(1, NotificationStream.actions(item.notification).size());
      // Not this app's own: the commands' list does not have it.
      assertTrue(stream.items().isEmpty());

      // A reply typed in this app's shade goes through the world to the peer.
      org.json.JSONObject sent = stream.action(item, 0, "Yes");
      assertEquals(
          "{\"package\":\"com.example.peer\",\"key\":\"7\",\"act\":\"reply\"}",
          sent.toString());
      org.json.JSONObject asked = peer.nextRequest("notificationAct");
      assertEquals(World.SYSTEM, asked.getString("from"));
      org.json.JSONObject body = asked.getJSONObject("body");
      assertEquals("com.example.peer", body.getString("package"));
      assertEquals("7", body.getString("key"));
      assertEquals("reply", body.getString("act"));
      assertEquals(0, body.getInt("action"));
      assertEquals("Yes", body.getString("text"));
      assertEquals(5, body.length());
      peer.reply(asked, new org.json.JSONObject().put("started", "broadcast"));
      await(() -> !answers.isEmpty());
      assertEquals(
          "{\"package\":\"com.example.peer\",\"key\":\"7\",\"act\":\"reply\","
              + "\"started\":\"broadcast\"}",
          answers.get(0).toString());

      // This app's own notification, dismissed in the peer's shade: the world asks this app.
      manager.notify(
          3,
          new android.app.Notification.Builder(app, "chat")
              .setSmallIcon(android.R.drawable.ic_dialog_info)
              .setContentTitle("Ada")
              .build());
      stream.cycle();
      await(() -> notifications.notifications().size() == 2);
      org.json.JSONObject own =
          new org.json.JSONObject(
              notifications.notifications().stream()
                  .filter(n -> n.getPkg().equals(app.getPackageName()))
                  .findFirst()
                  .get()
                  .getBody()
                  .toString());
      assertEquals(1000, own.getJSONObject("views").getInt("widthPx"));
      assertTrue(own.getJSONObject("smallIcon").getString("png").length() > 0);
      // Alone on its device, the app's cards are drawn by its own shade only: not for the world.
      System.clearProperty(DeviceBus.PEERS_PROPERTY);
      try {
        manager.notify(
            3,
            new android.app.Notification.Builder(app, "chat")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Ada Lovelace")
                .build());
        stream.cycle();
        await(() -> ownPost(notifications).contains("Ada Lovelace"));
        assertFalse(new org.json.JSONObject(ownPost(notifications)).has("views"));
      } finally {
        System.setProperty(DeviceBus.PEERS_PROPERTY, "peer.apk");
      }
      java.util.concurrent.CompletableFuture<org.json.JSONObject> dismissed =
          java.util.concurrent.CompletableFuture.supplyAsync(
              () ->
                  peer.request(
                      World.SYSTEM,
                      "notificationAct",
                      new Protocol.Json()
                          .put("package", app.getPackageName())
                          .put("key", "3")
                          .put("act", "dismiss")
                          .object()));
      await(dismissed::isDone);
      assertEquals("{}", dismissed.get().toString());
      stream.cycle();
      await(
          () ->
              notifications.notifications().stream()
                  .noneMatch(n -> n.getPkg().equals(app.getPackageName())));
    }
    // The peer left: its notification stays, as on a device, no longer naming its process.
    await(() -> notifications.notifications().stream().allMatch(n -> n.getFrom() == null));
    assertTrue(stream.active("com.example.peer/7"));
    // The world is the class's: the next test starts from an empty list.
    removeAs("com.example.peer", "com.example.peer", "7");
    await(() -> !stream.active("com.example.peer/7"));
  }

  /** Removes [pkg]'s notification [key] as one of its processes, [address], would. */
  private static void removeAs(String address, String pkg, String key) throws Exception {
    try (Peer peer = new Peer(hub.getPort(), address, pkg)) {
      peer.request(
          World.SYSTEM,
          "notificationRemove",
          new Protocol.Json().put("package", pkg).put("key", key).put("reason", "cancel").object());
    }
  }

  @Test
  public void anotherProcessOfThisAppHasItsNotificationsInTheShade() throws Exception {
    shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    android.app.NotificationManager manager =
        app.getSystemService(android.app.NotificationManager.class);
    manager.createNotificationChannel(
        new android.app.NotificationChannel(
            "chat", "Chat", android.app.NotificationManager.IMPORTANCE_DEFAULT));
    NotificationStream stream =
        new NotificationStream(app, new Navigator(app, Protocol.create()), Protocol.create());
    List<org.json.JSONObject> answers = new CopyOnWriteArrayList<>();
    stream.onActed(answers::add);
    manager.notify(
        1,
        new android.app.Notification.Builder(app, "chat")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Mine")
            .build());
    stream.cycle();
    await(() -> notifications.notifications().size() == 1);

    // An android:process service is a JVM of its own, posting as this app.
    try (Peer remote = new Peer(hub.getPort(), app.getPackageName() + ":remote", app.getPackageName())) {
      org.json.JSONObject post =
          new org.json.JSONObject()
              .put("package", app.getPackageName())
              .put("key", "9")
              .put("id", 9)
              .put("channel", new org.json.JSONObject().put("id", "sync"))
              .put("title", "Syncing")
              .put("shown", true)
              .put("postTime", System.currentTimeMillis())
              .put("contentIntent", new org.json.JSONObject().put("id", 1))
              .put("deleteIntent", org.json.JSONObject.NULL)
              .put("actions", new org.json.JSONArray());
      assertEquals("{}", remote.request(World.SYSTEM, "notificationPost", post).toString());
      String key = app.getPackageName() + "/9";
      await(() -> stream.active(key));
      // This process's own is not shown twice.
      assertTrue(!stream.active(app.getPackageName() + "/1"));
      assertEquals(2, stream.shown().size());

      // Named by package and key, it is the remote process's, and the tap goes there.
      NotificationStream.Item item =
          stream.item(
              new Protocol.Json().put("package", app.getPackageName()).put("key", "9").object());
      assertEquals(key, item.key);
      stream.tap(item);
      org.json.JSONObject asked = remote.nextRequest("notificationAct");
      assertEquals("tap", asked.getJSONObject("body").getString("act"));
      remote.reply(asked, new org.json.JSONObject().put("started", "service"));
      await(() -> !answers.isEmpty());
      assertEquals("service", answers.get(0).getString("started"));
      // An ongoing one (a foreground service's): Clear all leaves it, but a swipe asks its owner,
      // which knows the flags the stand-in lacks.
      post.put("key", "10").put("id", 10).put("ongoing", true);
      assertEquals("{}", remote.request(World.SYSTEM, "notificationPost", post).toString());
      String ongoing = app.getPackageName() + "/10";
      await(() -> stream.active(ongoing));
      NotificationStream.Item running =
          stream.item(
              new Protocol.Json().put("package", app.getPackageName()).put("key", "10").object());
      assertEquals(
          "ongoing", stream.dismiss(running, /* fromClearAll= */ true).getString("reason"));
      assertEquals("dismiss", stream.dismiss(running, false).getString("act"));
      org.json.JSONObject swiped = remote.nextRequest("notificationAct");
      assertEquals("10", swiped.getJSONObject("body").getString("key"));
      remote.reply(swiped, new org.json.JSONObject());
      // This process's own, by the same package, is still its own.
      assertNull(
          stream.item(
                  new Protocol.Json().put("package", app.getPackageName()).put("key", "1").object())
              .foreign);

      // The remote process posts the key this one posted: on a device the app has one list, so
      // the shade shows the remote one in its place, once.
      post.put("key", "1").put("id", 1).put("ongoing", false).put("title", "Replaced");
      assertEquals("{}", remote.request(World.SYSTEM, "notificationPost", post).toString());
      await(() -> stream.active(app.getPackageName() + "/1"));
      assertTrue(
          stream.shown().stream()
              .noneMatch(i -> i.foreign == null && i.key.equals("1")));
      // This process posts it again: its own again.
      manager.notify(
          1,
          new android.app.Notification.Builder(app, "chat")
              .setSmallIcon(android.R.drawable.ic_dialog_info)
              .setContentTitle("Mine again")
              .build());
      stream.cycle();
      await(() -> !stream.active(app.getPackageName() + "/1"));
      assertTrue(
          stream.shown().stream().anyMatch(i -> i.foreign == null && i.key.equals("1")));
    }
    // The process left: its notifications stay, as on a device. The world is the class's, so the
    // next test starts from an empty list.
    await(() -> stream.active(app.getPackageName() + "/9"));
    removeAs(app.getPackageName() + ":remote", app.getPackageName(), "9");
    removeAs(app.getPackageName() + ":remote", app.getPackageName(), "10");
    manager.cancel(1);
    stream.cycle();
    await(() -> notifications.notifications().isEmpty());
  }

  @Test
  public void aNotificationOutlivesItsProcessAndATapStartsItsAppAgain() throws Exception {
    shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    android.app.NotificationManager manager =
        app.getSystemService(android.app.NotificationManager.class);
    manager.createNotificationChannel(
        new android.app.NotificationChannel(
            "chat", "Chat", android.app.NotificationManager.IMPORTANCE_HIGH));
    List<android.content.Intent> received = new CopyOnWriteArrayList<>();
    app.registerReceiver(
        new android.content.BroadcastReceiver() {
          @Override
          public void onReceive(android.content.Context context, android.content.Intent intent) {
            received.add(intent);
          }
        },
        new android.content.IntentFilter("com.example.OPEN"),
        android.content.Context.RECEIVER_NOT_EXPORTED);
    android.app.PendingIntent open =
        android.app.PendingIntent.getBroadcast(
            app,
            3,
            new android.content.Intent("com.example.OPEN")
                .setPackage(app.getPackageName())
                .putExtra("thread", "ada"),
            android.app.PendingIntent.FLAG_IMMUTABLE);
    NotificationStream stream =
        new NotificationStream(app, new Navigator(app, Protocol.create()), Protocol.create());
    stream.cycle();
    manager.notify(
        5,
        new android.app.Notification.Builder(app, "chat")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Ada")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build());
    stream.cycle();
    await(() -> notifications.notifications().size() == 1);

    // This process leaves the device, as the hub tells the world, and the app starts again: a
    // new process, which holds none of the old one's PendingIntents.
    String self = DeviceBus.address();
    notifications.onGone(self);
    pendingIntents.onGone(self);
    PendingIntentRecords.forget();
    assertNull(notifications.notifications().get(0).getFrom());

    try (Peer peer = new Peer(hub.getPort(), "com.example.peer")) {
      // A tap in another app's shade: the world sends the record to the app, which makes its
      // PendingIntent again from it and sends it as itself.
      java.util.concurrent.CompletableFuture<org.json.JSONObject> tapped =
          java.util.concurrent.CompletableFuture.supplyAsync(
              () ->
                  peer.request(
                      World.SYSTEM,
                      "notificationAct",
                      new Protocol.Json()
                          .put("package", app.getPackageName())
                          .put("key", "5")
                          .put("act", "tap")
                          .object()));
      await(tapped::isDone);
      assertEquals("{\"started\":\"broadcast\"}", tapped.get().toString());
      await(() -> !received.isEmpty());
      assertEquals("ada", received.get(0).getStringExtra("thread"));
      // It auto-cancels: the world removed it.
      await(() -> notifications.notifications().isEmpty());
    }
    manager.cancel(5);
    stream.cycle();
  }

  @Test
  public void aClickOnACustomControlGoesToItsOwnerWhichClicksItsOwn() throws Exception {
    shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
    android.app.NotificationManager manager =
        app.getSystemService(android.app.NotificationManager.class);
    manager.createNotificationChannel(
        new android.app.NotificationChannel(
            "timers", "Timers", android.app.NotificationManager.IMPORTANCE_LOW));
    NotificationStream stream =
        new NotificationStream(app, new Navigator(app, Protocol.create()), Protocol.create());
    List<org.json.JSONObject> answers = new CopyOnWriteArrayList<>();
    stream.onActed(answers::add);
    List<String> clicked = new CopyOnWriteArrayList<>();
    stream.drawViews(
        new NotificationStream.ViewRenderer() {
          @Override
          public org.json.JSONObject views(NotificationStream.Item item) {
            return null;
          }

          @Override
          public org.json.JSONObject click(NotificationStream.Item item, String view, int index) {
            clicked.add(item.key + " " + view + " " + index);
            return new Protocol.Json()
                .put("sent", new Protocol.Json().put("kind", "broadcast").object())
                .object();
          }
        });
    manager.notify(
        5,
        new android.app.Notification.Builder(app, "timers")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Tea")
            .build());
    stream.cycle();
    await(() -> notifications.notifications().size() == 1);

    try (Peer peer = new Peer(hub.getPort(), "com.example.peer")) {
      // The peer's shade replayed this app's card and a control on it was tapped: this app
      // clicks the same control of its own card.
      java.util.concurrent.CompletableFuture<org.json.JSONObject> answered =
          java.util.concurrent.CompletableFuture.supplyAsync(
              () ->
                  peer.request(
                      World.SYSTEM,
                      "notificationAct",
                      new Protocol.Json()
                          .put("package", app.getPackageName())
                          .put("key", "5")
                          .put("act", "click")
                          .put("view", "expanded")
                          .put("click", 0)
                          .object()));
      await(answered::isDone);
      assertEquals("{\"started\":\"broadcast\"}", answered.get().toString());
      assertEquals(List.of("5 expanded 0"), clicked);

      // The other way: a control on the peer's card, replayed in this app's shade.
      org.json.JSONObject post =
          new org.json.JSONObject()
              .put("package", "com.example.peer")
              .put("key", "8")
              .put("id", 8)
              .put("channel", new org.json.JSONObject().put("id", "timers"))
              .put("title", "Eggs")
              .put("shown", true)
              .put("postTime", System.currentTimeMillis())
              .put("contentIntent", org.json.JSONObject.NULL)
              .put("deleteIntent", org.json.JSONObject.NULL)
              .put("actions", new org.json.JSONArray());
      assertEquals("{}", peer.request(World.SYSTEM, "notificationPost", post).toString());
      await(() -> stream.active("com.example.peer/8"));
      NotificationStream.Item item =
          stream.item(
              new Protocol.Json().put("package", "com.example.peer").put("key", "8").object());
      assertEquals("click", stream.click(item, "collapsed", 1).getString("act"));
      org.json.JSONObject asked = peer.nextRequest("notificationAct");
      org.json.JSONObject body = asked.getJSONObject("body");
      assertEquals("collapsed", body.getString("view"));
      assertEquals(1, body.getInt("click"));
      peer.reply(asked, new org.json.JSONObject().put("started", "broadcast"));
      await(() -> !answers.isEmpty());
      assertEquals("broadcast", answers.get(0).getString("started"));
    }
    // The peer's stays once it left, as on a device: removed for the next test.
    removeAs("com.example.peer", "com.example.peer", "8");
    manager.cancel(5);
    stream.cycle();
    await(() -> notifications.notifications().isEmpty());
  }

  /** Another app's simulator, as the bus sees it: a socket that speaks the frames. */
  private static final class Peer implements AutoCloseable {
    private final java.net.Socket socket;
    private final java.io.DataOutputStream out;
    private final java.util.concurrent.LinkedBlockingQueue<org.json.JSONObject> frames =
        new java.util.concurrent.LinkedBlockingQueue<>();
    private final String address;
    private final String pkg;
    private long nextId = 1;

    Peer(int port, String address) throws java.io.IOException {
      this(port, address, address);
    }

    /** One of [pkg]'s processes, at [address]. */
    Peer(int port, String address, String pkg) throws java.io.IOException {
      this.address = address;
      this.pkg = pkg;
      socket = new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port);
      out = new java.io.DataOutputStream(socket.getOutputStream());
      send(
          new Protocol.Json()
              .put("type", "hello")
              .put("from", address)
              .put("package", pkg)
              .object());
      Thread reader =
          new Thread(
              () -> {
                try {
                  java.io.DataInputStream in = new java.io.DataInputStream(socket.getInputStream());
                  while (true) {
                    byte[] bytes = new byte[in.readInt()];
                    in.readFully(bytes);
                    frames.put(
                        new org.json.JSONObject(
                            new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
                  }
                } catch (Exception e) {
                  // Closed.
                }
              });
      reader.setDaemon(true);
      reader.start();
    }

    org.json.JSONObject request(String to, String op, org.json.JSONObject body) {
      long id;
      synchronized (this) {
        id = nextId++;
      }
      send(
          new Protocol.Json()
              .put("type", "request")
              .put("from", address)
              .put("package", pkg)
              .put("to", to)
              .put("id", id)
              .put("op", op)
              .put("body", body)
              .object());
      org.json.JSONObject reply =
          next(f -> f.optString("type").equals("reply") && f.optLong("id") == id);
      return reply.optJSONObject("body");
    }

    org.json.JSONObject nextRequest(String op) {
      return next(f -> f.optString("type").equals("request") && f.optString("op").equals(op));
    }

    void reply(org.json.JSONObject request, org.json.JSONObject body) {
      send(
          new Protocol.Json()
              .put("type", "reply")
              .put("from", address)
              .put("to", request.optString("from"))
              .put("id", request.optLong("id"))
              .put("body", body)
              .object());
    }

    /** Frames another wait skipped, in order. */
    private final List<org.json.JSONObject> skipped = new CopyOnWriteArrayList<>();

    private org.json.JSONObject next(java.util.function.Predicate<org.json.JSONObject> match) {
      synchronized (skipped) {
        for (org.json.JSONObject f : skipped) {
          if (match.test(f)) {
            skipped.remove(f);
            return f;
          }
        }
      }
      long deadline = System.nanoTime() + 5_000_000_000L;
      while (true) {
        org.json.JSONObject f;
        try {
          f =
              frames.poll(
                  Math.max(0, deadline - System.nanoTime()),
                  java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
          throw new AssertionError(e);
        }
        if (f == null) throw new AssertionError("timed out");
        if (!address.equals(f.optString("to")) && !f.optString("type").equals("broadcast")) {
          continue;
        }
        if (match.test(f)) return f;
        synchronized (skipped) {
          skipped.add(f);
        }
      }
    }

    private void send(org.json.JSONObject frame) {
      byte[] bytes = frame.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
      synchronized (out) {
        try {
          out.writeInt(bytes.length);
          out.write(bytes);
          out.flush();
        } catch (java.io.IOException e) {
          throw new AssertionError(e);
        }
      }
    }

    @Override
    public void close() throws java.io.IOException {
      socket.close();
    }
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

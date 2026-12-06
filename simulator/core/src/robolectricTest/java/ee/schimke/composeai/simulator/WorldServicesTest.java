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

  private Application app;

  @Before
  public void setUp() throws Exception {
    app = RuntimeEnvironment.getApplication();
    if (hub == null) {
      hub = new DataLayerHub(line -> Unit.INSTANCE).start();
      thermal = new ThermalService();
      new World(List.of(thermal), World.SYSTEM, line -> Unit.INSTANCE)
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

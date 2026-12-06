package ee.schimke.composeai.simulator;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowServiceManager;
import org.robolectric.util.ReflectionHelpers;

/**
 * The system services the device's world serves ({@code :simulator-world}, {@code
 * docs/design/SIMULATOR_WORLD.md}): one process on the device bus, at address {@link #SYSTEM}, that
 * every app's simulator shares, as a device's apps share {@code system_server}.
 *
 * <p>{@link #install} asks the world which services it serves and puts each one's binder in {@code
 * ServiceManager} under its name. The framework's own manager code then runs unchanged: {@code
 * IThermalService.Stub.asInterface} finds no local interface and makes its {@code Proxy}, each call
 * writes a real parcel and {@code transact}s, and {@link BinderParcels.Peer} carries it to the
 * world as typed items ({@link ParcelItems}). A binder in the parcel (a listener) is exported as
 * any other, so the world calls back into this app through the same bus.
 *
 * <p>Robolectric's {@code ServiceManager} answers from a {@code BinderService} per name, which makes
 * a local binder around a delegating proxy: calls through it never become parcels. Each installed
 * service's entry is pointed at the world's binder instead.
 */
public final class WorldServices {

  /** The world's address on the bus: the package {@code system_server} runs as. */
  public static final String SYSTEM = "android";

  /** The bus op that lists the world's services ({@code World.SERVICES}). */
  static final String SERVICES = "worldServices";

  /** Set (to {@code true}) when the device has a world on its bus. */
  static final String PROPERTY = "composeai.simulator.world";

  private static final long TIMEOUT_S = 30;

  /** The services installed from the world, by name. */
  private static final Set<String> installed = ConcurrentHashMap.newKeySet();

  private WorldServices() {}

  /** Whether this device has a world: a bus, and the CLI's word that the world is on it. */
  public static boolean enabled() {
    return DeviceBus.enabled() && Boolean.getBoolean(PROPERTY);
  }

  /** Whether [name]'s binder in {@code ServiceManager} is the world's. */
  public static boolean serves(String name) {
    return installed.contains(name);
  }

  /**
   * Installs the world's services in {@code ServiceManager}: the names installed. A manager the app
   * context already made over one of them is pointed at the world's binder too.
   */
  public static List<String> install() throws Exception {
    DeviceBus.awaitRunning(SYSTEM);
    JSONObject answer =
        DeviceBus.request(SYSTEM, SERVICES, new JSONObject()).get(TIMEOUT_S, TimeUnit.SECONDS);
    String error = Protocol.string(answer, "busError");
    if (error != null) throw new IllegalStateException(error);
    JSONArray services = answer.getJSONArray("services");
    List<String> names = new ArrayList<>();
    for (int i = 0; i < services.length(); i++) {
      JSONObject service = services.getJSONObject(i);
      String name = service.getString("name");
      String descriptor = service.getString("descriptor");
      IBinder binder = BinderParcels.binder(service.getJSONObject("binder"));
      if (register(name, descriptor, binder)) names.add(name);
    }
    return Collections.unmodifiableList(names);
  }

  /**
   * Makes [binder] {@code ServiceManager}'s [name]: false when this platform has no [descriptor]
   * (a service of a newer API level than the simulator runs), which is then left as it was.
   */
  static boolean register(String name, String descriptor, IBinder binder) {
    Class<? extends IInterface> type = interfaceOf(descriptor);
    if (type == null || !(binder instanceof Binder)) return false;
    ShadowServiceManager.addBinderService(name, type, ReflectionHelpers.createNullProxy(type));
    Map<String, ?> services =
        ReflectionHelpers.getStaticField(ShadowServiceManager.class, "binderServices");
    ReflectionHelpers.setField(services.get(name), "cachedBinder", binder);
    installed.add(name);
    rebind(name, descriptor, binder);
    return true;
  }

  /**
   * Managers that take their service's interface when they are made, by name: the manager class and
   * its field. One the app context made before the install (the simulator's own device state, or
   * the app while starting) would otherwise keep the local service.
   */
  private static final Map<String, String[]> MANAGERS =
      Map.of("thermalservice", new String[] {"android.os.PowerManager", "mThermalService"});

  /** Points the app context's cached manager over [name], if it has one, at the world's [binder]. */
  private static void rebind(String name, String descriptor, IBinder binder) {
    String[] manager = MANAGERS.get(name);
    if (manager == null) return;
    try {
      Object instance =
          RuntimeEnvironment.getApplication()
              .getSystemService(Class.forName(manager[0], false, Binder.class.getClassLoader()));
      if (instance == null) return;
      Object proxy =
          Class.forName(descriptor + "$Stub", true, Binder.class.getClassLoader())
              .getMethod("asInterface", IBinder.class)
              .invoke(null, binder);
      ReflectionHelpers.setField(instance, manager[1], proxy);
      // Listeners the app registered before the world served it now hear the world.
      if (instance instanceof android.os.PowerManager power) {
        ee.schimke.composeai.simulator.shadows.SimulatorShadowPowerManager.adoptListeners(power);
      }
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("world: " + name + ": the cached manager keeps its service: " + e);
    }
  }

  @SuppressWarnings("unchecked")
  private static Class<? extends IInterface> interfaceOf(String descriptor) {
    try {
      Class<?> type = Class.forName(descriptor, false, Binder.class.getClassLoader());
      return IInterface.class.isAssignableFrom(type) ? (Class<? extends IInterface>) type : null;
    } catch (ClassNotFoundException e) {
      return null;
    }
  }
}

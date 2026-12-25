package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.os.Looper;
import android.os.PowerManager;
import ee.schimke.composeai.simulator.launch.DataLayerHub;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowPowerManager;
import ee.schimke.composeai.simulator.world.ThermalService;
import ee.schimke.composeai.simulator.world.World;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import kotlin.Unit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * What a call into the device's world costs against the in-process path it replaces: {@code
 * PowerManager.getCurrentThermalStatus()} answered by Robolectric's shadow in this JVM, then by
 * the {@link World}'s {@link ThermalService} over the device bus ({@code BinderParcels.Peer}, a
 * loopback {@link DataLayerHub}, binder-wire/1 JSON), and a listener callback's round trip. Prints a
 * table; run with {@code ./gradlew :simulator-core:worldBenchmark} (the {@code robolectricTest}
 * suite leaves it out).
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowPowerManager.class})
public class WorldBenchmark {

  private static final int WARMUP = Integer.getInteger("benchmark.warmup", 2_000);
  private static final int CALLS = Integer.getInteger("benchmark.calls", 10_000);
  private static final int CALLBACKS = Integer.getInteger("benchmark.callbacks", 500);

  @Test
  public void thermalStatusInProcessAndOverTheWorld() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    PowerManager power = app.getSystemService(PowerManager.class);
    List<String> rows = new ArrayList<>();

    // Today's path: no world, the shadow answers from this JVM.
    rows.add(row("in-process (shadow)", CALLS, power::getCurrentThermalStatus));

    DataLayerHub hub = new DataLayerHub(line -> Unit.INSTANCE).start();
    ThermalService thermal = new ThermalService();
    World world =
        new World(List.of(thermal), World.SYSTEM, line -> Unit.INSTANCE)
            .connect(String.valueOf(hub.getPort()));
    try {
      System.setProperty(DeviceBus.BUS_PROPERTY, String.valueOf(hub.getPort()));
      System.setProperty(WorldServices.PROPERTY, "true");
      DeviceBus.start(app.getPackageName());
      BinderParcels.serve(app);
      assertEquals(List.of("thermalservice"), WorldServices.install());
      thermal.setStatus(ThermalService.STATUS_MODERATE);
      PowerManager worldPower = app.getSystemService(PowerManager.class);
      assertEquals(PowerManager.THERMAL_STATUS_MODERATE, worldPower.getCurrentThermalStatus());
      rows.add(row("world (binder-wire/1)", CALLS, worldPower::getCurrentThermalStatus));

      // A change the world makes, heard by the app's listener: oneway out, then the main thread.
      AtomicInteger heard = new AtomicInteger();
      PowerManager.OnThermalStatusChangedListener listener = status -> heard.incrementAndGet();
      worldPower.addThermalStatusListener(listener);
      awaitHeard(heard, 1);
      int[] next = {0};
      rows.add(
          row(
              "world callback (set -> listener)",
              CALLBACKS,
              () -> {
                int before = heard.get();
                next[0] = next[0] == 1 ? 2 : 1;
                thermal.setStatus(next[0]);
                awaitHeard(heard, before + 1);
                return before;
              }));
      worldPower.removeThermalStatusListener(listener);
    } finally {
      System.clearProperty(DeviceBus.BUS_PROPERTY);
      System.clearProperty(WorldServices.PROPERTY);
      world.close();
      hub.close();
    }

    StringBuilder table = new StringBuilder();
    table.append("\n| Path | Calls | Median us | p90 us | p99 us | Mean us |\n");
    table.append("|---|---:|---:|---:|---:|---:|\n");
    for (String row : rows) table.append(row).append('\n');
    System.out.println(table);
  }

  /** [call] [WARMUP] times, then [calls] times each timed: a markdown row of its latencies. */
  private static String row(String name, int calls, IntSupplier call) {
    int warmup = Math.min(WARMUP, calls);
    for (int i = 0; i < warmup; i++) call.getAsInt();
    long[] nanos = new long[calls];
    long total = 0;
    for (int i = 0; i < calls; i++) {
      long start = System.nanoTime();
      call.getAsInt();
      nanos[i] = System.nanoTime() - start;
      total += nanos[i];
    }
    Arrays.sort(nanos);
    return String.format(
        Locale.ROOT,
        "| %s | %d | %.1f | %.1f | %.1f | %.1f |",
        name,
        calls,
        nanos[calls / 2] / 1e3,
        nanos[(int) (calls * 0.9)] / 1e3,
        nanos[(int) (calls * 0.99)] / 1e3,
        total / (double) calls / 1e3);
  }

  /** Runs the main looper until the listener has heard [count] changes. */
  private static void awaitHeard(AtomicInteger heard, int count) {
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (heard.get() < count) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out");
      shadowOf(Looper.getMainLooper()).idle();
      Thread.onSpinWait();
    }
  }
}

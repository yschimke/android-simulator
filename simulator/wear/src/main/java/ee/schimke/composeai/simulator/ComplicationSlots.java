package ee.schimke.composeai.simulator;

import android.content.ComponentName;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The watch's active complication slots, as its complication host has them: each slot whose data
 * source the watch face host ({@code watchface} command, {@code op} {@code complication}) bound in
 * this process. The Wear SDK's {@code ComplicationsManager} (the {@code wear-complications}
 * plugin) reads these as its active configs, and an app's {@code updateComplication} for one of
 * them makes the host ask that source for fresh data, as the system does.
 */
public final class ComplicationSlots {

  /** One active slot: the face's complication id, its data source and the type it shows. */
  public static final class Slot {
    public final int id;
    public final ComponentName component;
    public final int type;

    Slot(int id, ComponentName component, int type) {
      this.id = id;
      this.component = component;
      this.type = type;
    }
  }

  private static final List<ComplicationSourceClient> ACTIVE = new CopyOnWriteArrayList<>();

  private ComplicationSlots() {}

  static void activated(ComplicationSourceClient client) {
    ACTIVE.remove(client);
    ACTIVE.add(client);
  }

  static void released(ComplicationSourceClient client) {
    ACTIVE.remove(client);
  }

  /** The active slots, in the order they were bound. */
  public static List<Slot> active() {
    List<Slot> out = new ArrayList<>();
    for (ComplicationSourceClient client : ACTIVE) {
      out.add(new Slot(client.instanceId, client.component, client.type));
    }
    return Collections.unmodifiableList(out);
  }

  /**
   * Asks the data source of slot {@code id} for fresh data on the main thread, as the host does
   * when a source requests an update. Returns false when no active slot has that id and source.
   */
  public static boolean requestUpdate(int id, ComponentName component) {
    for (ComplicationSourceClient client : ACTIVE) {
      if (client.instanceId != id || !client.component.equals(component)) continue;
      new Handler(Looper.getMainLooper())
          .post(
              () -> {
                if (!ACTIVE.contains(client)) return;
                try {
                  client.update();
                } catch (ReflectiveOperationException | RuntimeException e) {
                  // The source went away; the host reports it on its next update.
                }
              });
      return true;
    }
    return false;
  }
}

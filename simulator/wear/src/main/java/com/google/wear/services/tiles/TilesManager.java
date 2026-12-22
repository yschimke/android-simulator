package com.google.wear.services.tiles;

import android.os.OutcomeReceiver;
import ee.schimke.composeai.simulator.TileUpdates;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * The Wear SDK's tiles service as the simulator's watch has it: the tiles and Wear Widgets in its
 * carousel. Glance Wear's {@code GlanceWearWidgetManager.fetchActiveWidgets}, and so {@code
 * triggerUpdateAll}, reads it on API 34+. Apps compile against the real library and never package
 * it, so this copy on the simulator's class path is the only one.
 */
public class TilesManager {
  public static final int WIDGET_CONTAINER_TYPE_FULLSCREEN = 0;
  public static final int WIDGET_CONTAINER_TYPE_LARGE = 1;
  public static final int WIDGET_CONTAINER_TYPE_SMALL = 2;

  public void getActiveTiles(
      Executor executor, OutcomeReceiver<List<TileInstance>, Exception> receiver) {
    List<TileInstance> tiles = new ArrayList<>();
    for (TileUpdates.Active active : TileUpdates.active()) {
      tiles.add(
          new TileInstance(
              active.instanceId, new TileProvider(active.component, active.containerType)));
    }
    executor.execute(() -> receiver.onResult(tiles));
  }
}

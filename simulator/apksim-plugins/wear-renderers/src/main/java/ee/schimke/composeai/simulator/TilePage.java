package ee.schimke.composeai.simulator;

import android.app.Application;
import android.os.IBinder;
import dev.apksim.plugin.TileRenderer;

/** A tile, drawn by {@link TileClient}. */
final class TilePage extends RendererPage {
  private final TileClient client;
  private boolean inFront;
  private boolean entered;

  TilePage(Application app, SystemData systemData, TileRenderer.Request request) {
    super(app, request, TileHost.TILE_ACTION);
    client =
        new TileClient(
            app,
            this,
            systemData,
            service,
            id,
            (tile, view, error) -> {
              if (error == null) shown();
              else failed(error);
            });
    client.attach(context, page);
  }

  @Override
  void connected(boolean added) {
    if (added) event("TileAddEvent", "onTileAddEvent");
    client.request();
    if (inFront) enter();
  }

  @Override
  void removed() {
    event("TileRemoveEvent", "onTileRemoveEvent");
  }

  @Override
  void request() {
    client.request();
  }

  @Override
  int requests() {
    return client.requests();
  }

  @Override
  boolean drawn() {
    return client.view() != null;
  }

  @Override
  public void enter() {
    inFront = true;
    if (entered || !connected()) return;
    entered = true;
    event("TileEnterEvent", "onTileEnterEvent");
  }

  @Override
  public void leave() {
    inFront = false;
    if (!entered || !connected()) return;
    entered = false;
    event("TileLeaveEvent", "onTileLeaveEvent");
  }

  /** Only a widget has them. */
  @Override
  public IBinder widgetUpdates() {
    return null;
  }

  /** Best effort, as on a watch: an old library's service has no such call. */
  private void event(String name, String method) {
    try {
      client.event(name, method);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println(
          "wear-renderers: " + service.getClassName() + " did not take " + name + ": "
              + RendererHost.rootCause(e));
    }
  }
}

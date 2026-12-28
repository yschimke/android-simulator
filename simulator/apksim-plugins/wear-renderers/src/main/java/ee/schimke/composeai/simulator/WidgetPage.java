package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.PendingIntent;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import dev.apksim.plugin.TileRenderer;

/** A Wear Widget on a page of its own, drawn by {@link WidgetClient}. */
final class WidgetPage extends RendererPage implements WidgetClient.Listener {
  private final WidgetClient client;
  private final WidgetClient.Container container;
  private final FrameLayout frame;
  private final String label;

  WidgetPage(Application app, SystemData systemData, TileRenderer.Request request) {
    super(app, request, TileHost.WIDGET_ACTION);
    TileHost.Item item = null;
    for (TileHost.Item i : new TileHost(app, this, systemData, null, null).available()) {
      if (i.component.equals(service)) item = i;
    }
    if (item == null) throw new IllegalArgumentException(service + " is not a widget");
    int type = request.container() < 0 ? item.containerType : request.container();
    int width = context.getResources().getConfiguration().screenWidthDp;
    container =
        type == WidgetClient.TILE_COMPAT
            ? WidgetClient.Container.tileCompat(width)
            : WidgetClient.Container.page(type, width);
    label = item.label;
    frame = new FrameLayout(context);
    client = new WidgetClient(app, this, systemData, service, id, this);
    client.attach(context, frame, container);
  }

  @Override
  void connected(boolean added) {
    client.request();
  }

  @Override
  void removed() {} // WidgetClient does not tell a widget that it is added or removed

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
  public int container() {
    return container.type;
  }

  @Override
  public void enter() {}

  @Override
  public void leave() {}

  /** Each page's own: what the app sends once this widget is off the screen is shown to nobody. */
  @Override
  public IBinder widgetUpdates() {
    return new TileUpdates.PushBinder(
        (id, content, extras) -> {
          if (id != this.id || !connected()) return false;
          client.push(content, extras);
          return true;
        });
  }

  @Override
  public void rendered(WidgetClient widget, View view, String error) {
    if (error != null) {
      failed(error);
      return;
    }
    shown();
    if (frame.getParent() != null) return;
    page.removeAllViews();
    boolean compat = container.type == WidgetClient.TILE_COMPAT;
    FrameLayout.LayoutParams at =
        new FrameLayout.LayoutParams(
            dp(container.drawnWidthDp),
            dp(container.drawnHeightDp),
            compat ? Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL : Gravity.CENTER);
    page.addView(frame, at);
    if (!compat) return;
    // As the simulator's carousel shows a widget in a tile's place: under its label.
    at.bottomMargin =
        dp(
            WidgetClient.Container.tileCompatBottomDp(
                context.getResources().getConfiguration().screenWidthDp));
    TextView title = text(label, 0xFFE8EAED);
    title.setMaxLines(1);
    FrameLayout.LayoutParams top =
        new FrameLayout.LayoutParams(
            dp(110), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    top.topMargin = dp(22);
    page.addView(title, top);
  }

  @Override
  public void tapped(WidgetClient widget, PendingIntent pending) {
    try {
      pending.send(context, 0, null);
    } catch (PendingIntent.CanceledException e) {
      System.err.println("wear-renderers: the tapped intent was cancelled");
    }
  }
}

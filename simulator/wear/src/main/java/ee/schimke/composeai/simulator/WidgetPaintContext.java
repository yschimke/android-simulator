package ee.schimke.composeai.simulator;

import android.graphics.Canvas;
import android.text.Layout;
import android.text.StaticLayout;
import ee.schimke.composeai.simulator.shaded.remote.core.RcPlatformServices;
import ee.schimke.composeai.simulator.shaded.remote.core.RemoteContext;
import ee.schimke.composeai.simulator.shaded.remote.core.operations.layout.LayoutComponent;
import ee.schimke.composeai.simulator.shaded.remote.player.core.platform.AndroidComputedTextLayout;
import ee.schimke.composeai.simulator.shaded.remote.player.core.platform.AndroidPaintContext;

/**
 * Draws a widget's text as a watch's renderer does. A paragraph is laid out across all the width it
 * may use, and its component is then only as wide as the text. Players before Remote Compose
 * 1.0.0-alpha18, the watch's among them (seen on renderers 1.6.1.87 and 1.6.5.46), do not take the space before the text
 * off again: centred or end-aligned text in a component that wraps it is drawn off to the right,
 * and cut at the component's edge.
 */
final class WidgetPaintContext extends AndroidPaintContext {

  private WidgetPaintContext(RemoteContext context, Canvas canvas) {
    super(context, canvas);
  }

  /** Has [remoteContext], a player's own, paint with this before it first draws. */
  static void install(Object remoteContext) {
    RemoteContext context = (RemoteContext) remoteContext;
    // The player gives it the canvas to draw on, each time it draws.
    context.setPaintContext(new WidgetPaintContext(context, new Canvas()));
  }

  @Override
  public void drawComplexText(RcPlatformServices.ComputedTextLayout layout) {
    if (layout == null) return;
    Canvas canvas = getCanvas();
    StaticLayout text = ((AndroidComputedTextLayout) layout).get();
    float added = 0;
    if (getContext().mLastComponent instanceof LayoutComponent component) {
      // What the player here has moved the canvas by, which the older ones do not.
      float spare = component.resolveContentFrame(getContext())[2] - layout.getWidth();
      if (text.getAlignment() == Layout.Alignment.ALIGN_CENTER) added = spare / 2;
      if (text.getAlignment() == Layout.Alignment.ALIGN_OPPOSITE) added = spare;
    }
    canvas.translate(-added, 0);
    text.draw(canvas);
    canvas.translate(added, 0);
  }
}

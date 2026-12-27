package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.glance.wear.parcel.IWearWidgetCallback;
import androidx.glance.wear.parcel.WearWidgetRawContentParcel;
import androidx.wear.tiles.ResourcesCallback;
import androidx.wear.tiles.ResourcesData;
import androidx.wear.tiles.TileCallback;
import androidx.wear.tiles.TileData;
import dev.apksim.plugin.TileRenderer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * One tile or widget on apksim's screen, and the {@link RendererHost} its client draws in: the
 * service is bound as any app binds one, its answer comes later, and what crosses is a parcel.
 */
abstract class RendererPage implements TileRenderer.Tile, RendererHost {
  final Application app;
  final Context context;
  final ComponentName service;
  final int id;
  final FrameLayout page;
  private final Intent intent;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final SimulatorBitmapLoader images = new SimulatorBitmapLoader(false);
  private IBinder binder;
  private boolean bound;
  private BooleanSupplier added = () -> false;
  private boolean removing;
  private String error;

  private final ServiceConnection connection =
      new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
          if (!bound) return;
          binder = service;
          if (removing) {
            goodbye();
          } else {
            connected(added.getAsBoolean());
          }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
          binder = null;
        }

        @Override
        public void onNullBinding(ComponentName name) {
          failed("the service returned no binder");
        }
      };

  RendererPage(Application app, TileRenderer.Request request, String action) {
    this.app = app;
    context = request.context();
    service = request.service();
    id = request.id();
    intent = new Intent(action).setComponent(service);
    page = new FrameLayout(context);
    page.setBackgroundColor(Color.BLACK);
    page.addView(text("Loading\u2026", 0xFFBDC1C6), centred());
  }

  /** The service is there: say that the user added it, if so, and ask for the content. */
  abstract void connected(boolean added);

  /** Tell the service that the user removed it. */
  abstract void removed();

  /** Ask for the content. */
  abstract void request();

  /** How often it was asked. */
  abstract int requests();

  abstract boolean drawn();

  @Override
  public final View view() {
    return page;
  }

  @Override
  public final void bind(BooleanSupplier added) {
    this.added = added;
    bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
    if (!bound) failed("the service cannot be bound");
  }

  final boolean connected() {
    return binder != null;
  }

  @Override
  public final void refresh() {
    if (connected()) request(); // else it is asked once it is bound
  }

  @Override
  public final void remove() {
    removing = true;
    if (connected()) {
      goodbye();
    } else if (!bound) {
      bind(() -> false);
    }
  }

  private void goodbye() {
    removed();
    main.post(this::close); // the service takes the event from its main thread's queue
  }

  @Override
  public void close() {
    if (bound) context.unbindService(connection);
    bound = false;
    binder = null;
  }

  @Override
  public final String status() {
    if (error != null) return "error: " + error;
    return drawn() ? "shown by android-simulator requests=" + requests() : "loading";
  }

  final void shown() {
    error = null;
  }

  final void failed(String why) {
    error = why.replaceAll("\\R", " ");
    page.removeAllViews();
    page.addView(text("Tile failed:\n" + why, 0xFFF28B82), centred());
  }

  final TextView text(String text, int color) {
    TextView view = new TextView(context);
    view.setText(text);
    view.setTextColor(color);
    view.setTextSize(13);
    view.setGravity(Gravity.CENTER);
    return view;
  }

  private static FrameLayout.LayoutParams centred() {
    return new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
  }

  final int dp(float dp) {
    return Math.round(dp * context.getResources().getDisplayMetrics().density);
  }

  // The client's host.

  @Override
  public ClassLoader classes() {
    return RendererPage.class.getClassLoader();
  }

  @Override
  public IBinder bind(Intent ignored) {
    return binder;
  }

  @Override
  public void unbind(Intent ignored) {
    close();
  }

  @Override
  public long currentTimeMillis() {
    return System.currentTimeMillis();
  }

  @Override
  public boolean round() {
    return context.getResources().getConfiguration().isScreenRound();
  }

  /** None from the network: this one would go around apksim's recording and its offline mode. */
  @Override
  public SimulatorBitmapLoader images() {
    return images;
  }

  /** The library's own stubs, which read the parcel. The answer is handled on the main thread. */
  @Override
  public Object callback(Class<?> type, String method, Consumer<Object> onResult) {
    Consumer<Object> onMain = answer -> main.post(() -> {
      if (bound) onResult.accept(answer);
    });
    if (type == TileCallback.class) {
      return new TileCallback.Stub() {
        @Override
        public void updateTileData(TileData data) {
          onMain.accept(data);
        }
      };
    }
    if (type == ResourcesCallback.class) {
      return new ResourcesCallback.Stub() {
        @Override
        public void updateResources(ResourcesData data) {
          onMain.accept(data);
        }
      };
    }
    if (type == IWearWidgetCallback.class) {
      return new IWearWidgetCallback.Stub() {
        @Override
        public void updateWidgetContent(WearWidgetRawContentParcel content) {
          onMain.accept(content);
        }

        @Override
        public int getInterfaceVersion() throws RemoteException {
          return IWearWidgetCallback.VERSION;
        }
      };
    }
    throw new IllegalArgumentException("no stub for " + type);
  }
}

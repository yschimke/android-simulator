package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.Intent;
import android.os.IBinder;

/** The simulator's own runtime: the app's classes, and its services through {@link Navigator}. */
final class SimulatorRendererHost implements RendererHost {
  private final Application app;
  private final Navigator navigator;

  SimulatorRendererHost(Application app, Navigator navigator) {
    this.app = app;
    this.navigator = navigator;
  }

  @Override
  public ClassLoader classes() {
    return app.getClassLoader();
  }

  @Override
  public IBinder bind(Intent intent) {
    return navigator.bindForHost(intent);
  }

  @Override
  public void unbind(Intent intent) {
    navigator.unbindService(intent);
  }

  @Override
  public long currentTimeMillis() {
    return WatchState.currentTimeMillis();
  }

  @Override
  public boolean round() {
    return FormFactor.isRound();
  }

  @Override
  public SimulatorBitmapLoader images() {
    return SimulatorBitmapLoader.shared();
  }
}

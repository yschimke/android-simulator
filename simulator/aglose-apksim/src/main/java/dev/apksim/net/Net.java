/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim.net;

import java.util.function.Consumer;

/**
 * The simulated network, as the macOS shim's sockets follow it. Not connected: native code's own
 * sockets are the host's, whatever the simulated network says.
 */
public final class Net {
  private Net() {}

  public static boolean offline() {
    return false;
  }

  public static void onOfflineChange(Consumer<Boolean> listener) {}
}

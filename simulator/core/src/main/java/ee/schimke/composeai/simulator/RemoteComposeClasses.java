package ee.schimke.composeai.simulator;

/**
 * Resolves the simulator's bundled Remote Compose player classes ({@code remote-core}, {@code
 * remote-player-core}, {@code remote-player-view}), which {@code :simulator-wear} shades out of
 * {@code androidx.compose.remote.} so they never collide with an app's own Remote Compose
 * dependencies on the sandbox classpath.
 */
final class RemoteComposeClasses {

  static final String SHADED_PREFIX = "ee.schimke.composeai.simulator.shaded.remote.";
  static final String UPSTREAM_PREFIX = "androidx.compose.remote.";

  /**
   * Loads a Remote Compose class named by {@code suffix} relative to {@code
   * androidx.compose.remote.} (for example {@code "player.view.RemoteComposePlayer"}), preferring
   * the simulator's shaded copy and falling back to the unshaded name for unit-test stubs.
   */
  static Class<?> load(ClassLoader loader, String suffix) throws ClassNotFoundException {
    try {
      return Class.forName(SHADED_PREFIX + suffix, true, loader);
    } catch (ClassNotFoundException e) {
      return Class.forName(UPSTREAM_PREFIX + suffix, true, loader);
    }
  }

  /** Returns the Remote Compose package prefix matching {@code playerType}. */
  static String prefixOf(Class<?> playerType) {
    if (playerType != null && playerType.getName().startsWith(SHADED_PREFIX)) {
      return SHADED_PREFIX;
    }
    return UPSTREAM_PREFIX;
  }

  private RemoteComposeClasses() {}
}

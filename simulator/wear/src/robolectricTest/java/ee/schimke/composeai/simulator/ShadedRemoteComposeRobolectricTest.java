package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;
import android.content.Context;
import android.view.View;
import java.util.Set;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Verifies that `:simulator-wear`'s bundled Remote Compose player (`remote-core`,
 * `remote-player-core`, `remote-player-view`) is shaded out of `androidx.compose.remote.*` so an
 * app's own Remote Compose classes never collide with it, and that the shaded player still loads
 * and instantiates inside Robolectric.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public final class ShadedRemoteComposeRobolectricTest {

  @Test
  public void unshadedRemoteComposeClassesAreNotBundled() {
    ClassLoader loader = RuntimeEnvironment.getApplication().getClassLoader();
    String[] unshaded = {
      "androidx.compose.remote.core.CoreDocument",
      "androidx.compose.remote.player.core.RemoteDocument",
      "androidx.compose.remote.player.view.RemoteComposePlayer",
    };
    for (String name : unshaded) {
      try {
        Class.forName(name, false, loader);
        fail("Expected unshaded Remote Compose class to be absent from runtime classpath: " + name);
      } catch (ClassNotFoundException expected) {
        // Shaded out of androidx.compose.remote.*.
      }
    }
  }

  @Test
  public void shadedRemoteComposePlayerLoadsAndInstantiates() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    ClassLoader loader = app.getClassLoader();

    Class<?> core = RemoteComposeClasses.load(loader, "core.CoreDocument");
    assertTrue(core.getName().startsWith(RemoteComposeClasses.SHADED_PREFIX));
    Class<?> profiles = RemoteComposeClasses.load(loader, "core.RcProfiles");
    Class<?> operations = RemoteComposeClasses.load(loader, "core.Operations");
    int apiLevel = core.getField("DOCUMENT_API_LEVEL").getInt(null);
    int profile = profiles.getField("PROFILE_WEAR_WIDGETS").getInt(null);
    Object known =
        operations.getMethod("getOperations", int.class, int.class).invoke(null, apiLevel, profile);
    assertNotNull(known);
    Set<?> keys = (Set<?>) known.getClass().getMethod("keySet").invoke(known);
    assertFalse(keys.isEmpty());

    DwfWatchFaceClient.configureRemoteCoreLimits(RemoteComposeClasses.load(loader, "core.Limits"));
    assertNotNull(RemoteComposeClasses.load(loader, "core.RemoteClock"));
    assertNotNull(RemoteComposeClasses.load(loader, "core.SystemClock"));
    assertNotNull(RemoteComposeClasses.load(loader, "core.RemoteComposeBuffer"));
    assertNotNull(RemoteComposeClasses.load(loader, "core.operations.NamedVariable"));
    assertNotNull(RemoteComposeClasses.load(loader, "core.RemoteContext"));
    assertNotNull(RemoteComposeClasses.load(loader, "player.core.RemoteDocument"));

    Class<?> playerType = RemoteComposeClasses.load(loader, "player.view.RemoteComposePlayer");
    assertTrue(playerType.getName().startsWith(RemoteComposeClasses.SHADED_PREFIX));
    View view = (View) playerType.getConstructor(Context.class).newInstance(app);
    assertNotNull(view);
    SimulatorBitmapLoader.installOnPlayer(playerType, view, new SimulatorBitmapLoader(false));
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;
import android.content.Context;
import android.view.View;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Verifies that `:simulator-wear`'s bundled Remote Compose player (`remote-core`,
 * `remote-player-core`, `remote-player-view`) is shaded out of `androidx.compose.remote.*` so an
 * app's own Remote Compose classes never collide with it, and that the shaded player still loads
 * and instantiates inside Robolectric.
 */
@ExtendWith(RobolectricExtension.class)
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

  /** Two clicks as Livery writes them: the numbers both send are declared inside the first. */
  @Test
  public void numbersDeclaredInsideAClickAreFound() throws Exception {
    Class<?> writer = load("core.WireBuffer");
    Object buffer = writer.getConstructor().newInstance();
    Class<?> number = load("core.types.IntegerConstant");
    Class<?> click = load("core.operations.layout.ClickModifierOperation");
    Class<?> action = load("core.operations.layout.modifiers.HostNamedActionOperation");
    Class<?> end = load("core.operations.layout.ContainerEnd");
    List<Object> operations = new ArrayList<>();
    read(number, buffer, operations, 50, 9);
    read(click, buffer, operations);
    read(number, buffer, operations, 60, 0);
    read(number, buffer, operations, 61, 1);
    read(action, buffer, operations, 44, 1, 60);
    read(end, buffer, operations);
    read(click, buffer, operations);
    read(action, buffer, operations, 44, 1, 61);
    read(end, buffer, operations);

    List<Object> found =
        WidgetOperations.inActionLists(
            operations,
            number,
            load("core.operations.layout.ActionOperation"),
            load("core.operations.layout.Container"),
            end);
    // Not the one outside a click, which the player loads itself.
    assertEquals(operations.subList(2, 4), found);
  }

  private static Class<?> load(String name) throws ClassNotFoundException {
    return RemoteComposeClasses.load(
        RuntimeEnvironment.getApplication().getClassLoader(), name);
  }

  /** Writes an operation of [type] with [fields], and reads it back into [operations]. */
  private static void read(Class<?> type, Object buffer, List<Object> operations, int... fields)
      throws Exception {
    Class<?> bufferType = buffer.getClass();
    bufferType.getMethod("reset", int.class).invoke(buffer, 1024);
    Class<?>[] types = new Class<?>[fields.length + 1];
    Object[] args = new Object[fields.length + 1];
    types[0] = bufferType;
    args[0] = buffer;
    for (int i = 0; i < fields.length; i++) {
      types[i + 1] = int.class;
      args[i + 1] = fields[i];
    }
    type.getMethod("apply", types).invoke(null, args);
    bufferType.getMethod("setIndex", int.class).invoke(buffer, 1); // Past the operation's code.
    type.getMethod("read", bufferType, List.class).invoke(null, buffer, operations);
  }
}

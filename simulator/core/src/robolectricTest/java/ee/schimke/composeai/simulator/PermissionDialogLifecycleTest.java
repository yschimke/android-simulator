package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** The permission dialog covers the activity that asked, as GrantPermissionsActivity does. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class PermissionDialogLifecycleTest {

  /**
   * Registers in onResume only once granted, and unregisters in onPause whenever granted: Etar's
   * AllInOneActivity, which crashed on its next pause when the result came without one.
   */
  public static final class Asker extends Activity {
    final List<String> calls = new ArrayList<>();
    boolean registered;

    @Override
    protected void onResume() {
      super.onResume();
      calls.add("resume");
      if (checkSelfPermission(Manifest.permission.READ_CALENDAR)
          == PackageManager.PERMISSION_GRANTED) {
        registered = true;
      }
    }

    @Override
    protected void onPause() {
      super.onPause();
      calls.add("pause");
      if (checkSelfPermission(Manifest.permission.READ_CALENDAR)
          == PackageManager.PERMISSION_GRANTED) {
        if (!registered) throw new IllegalArgumentException("Receiver not registered: null");
        registered = false;
      }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] names, int[] results) {
      calls.add("result " + requestCode);
    }
  }

  @Test
  public void theAskerPausesForTheDialogAndResumesWithItsResult() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    android.content.pm.PackageInfo info =
        org.robolectric.Shadows.shadowOf(app.getPackageManager())
            .getInternalMutablePackageInfo(app.getPackageName());
    info.requestedPermissions = new String[] {Manifest.permission.READ_CALENDAR};
    Protocol protocol = Protocol.create();
    Navigator navigator = new Navigator(app, protocol);
    navigator.permissions.command(new JSONObject().put("policy", "grant"));
    Asker asker = new Asker();
    navigator.startHome(
        asker, new Intent(Intent.ACTION_MAIN).setComponent(new ComponentName(app, Asker.class)));
    asker.calls.clear();

    asker.requestPermissions(new String[] {Manifest.permission.READ_CALENDAR}, 7);
    navigator.pump();

    assertEquals(List.of("pause", "result 7", "resume"), asker.calls);
    assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.READ_CALENDAR));
    assertEquals(true, asker.registered);
  }
}

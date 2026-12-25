package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import android.Manifest;
import android.app.Application;
import android.content.pm.PackageManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class PermissionsCommandTest {

  private Application app;
  private Permissions permissions;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    permissions = new Permissions(app, Protocol.create(), (activity, code, names, results) -> {});
  }

  @Test
  public void commandAcceptsScalarStringForGrantAndDeny() throws Exception {
    String perm = Manifest.permission.POST_NOTIFICATIONS;

    permissions.command(new JSONObject().put("grant", perm));
    assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(perm));

    permissions.command(new JSONObject().put("deny", perm));
    assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(perm));
  }

  @Test
  public void commandAcceptsJsonArrayForGrantAndDeny() throws Exception {
    String perm = Manifest.permission.CAMERA;

    permissions.command(new JSONObject().put("grant", new JSONArray().put(perm)));
    assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(perm));

    permissions.command(new JSONObject().put("deny", new JSONArray().put(perm)));
    assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(perm));
  }

  @Test
  public void commandRejectsInvalidGrantType() {
    assertThrows(
        IllegalArgumentException.class,
        () -> permissions.command(new JSONObject().put("grant", true)));
  }
}

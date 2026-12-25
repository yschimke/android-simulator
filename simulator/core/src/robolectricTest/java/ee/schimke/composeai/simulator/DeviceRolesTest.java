package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.app.role.RoleManager;
import android.content.Intent;
import android.provider.Telephony;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The device's roles ({@link DeviceHome}): a phone's default-app roles are available to ask for,
 * the {@code roles} command makes the app the default, and a role request is answered by its
 * policy.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class DeviceRolesTest {

  private Application app;
  private RoleManager roles;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    DeviceHome.install(app);
    roles = app.getSystemService(RoleManager.class);
  }

  @AfterEach
  public void tearDown() throws Exception {
    DeviceHome.command(app, new JSONObject().put("policy", "cancel"));
  }

  @Test
  public void aPhonesRolesAreAvailable() {
    assertTrue(roles.isRoleAvailable(RoleManager.ROLE_SMS));
    assertTrue(roles.isRoleAvailable(RoleManager.ROLE_DIALER));
    assertFalse(roles.isRoleHeld(RoleManager.ROLE_SMS));
  }

  @Test
  public void grantingSmsMakesTheAppTheDefaultSmsApp() throws Exception {
    JSONObject reply = DeviceHome.command(app, new JSONObject().put("grant", "sms"));

    assertTrue(roles.isRoleHeld(RoleManager.ROLE_SMS));
    assertEquals(app.getPackageName(), Telephony.Sms.getDefaultSmsPackage(app));
    assertEquals(RoleManager.ROLE_SMS, reply.getJSONArray("held").getString(0));

    DeviceHome.command(app, new JSONObject().put("revoke", "android.app.role.SMS"));
    assertFalse(roles.isRoleHeld(RoleManager.ROLE_SMS));
    assertNull(Telephony.Sms.getDefaultSmsPackage(app));
  }

  @Test
  public void aRoleRequestIsGrantedUnderTheGrantPolicy() throws Exception {
    Intent request = roles.createRequestRoleIntent(RoleManager.ROLE_SMS);
    assertEquals(DeviceHome.REQUEST_ROLE, request.getAction());

    DeviceHome.command(app, new JSONObject().put("policy", "grant"));
    Navigator navigator = new Navigator(app, Protocol.create());
    assertTrue(DeviceHome.answer(app, navigator, Protocol.create(), request, -1, null));

    assertTrue(roles.isRoleHeld(RoleManager.ROLE_SMS));
  }

  @Test
  public void theHomeRoleIsNeverGrantedByARequest() throws Exception {
    DeviceHome.command(app, new JSONObject().put("policy", "grant"));
    Intent request = roles.createRequestRoleIntent(RoleManager.ROLE_HOME);
    Navigator navigator = new Navigator(app, Protocol.create());
    DeviceHome.answer(app, navigator, Protocol.create(), request, -1, (Activity) null);

    assertFalse(roles.isRoleHeld(RoleManager.ROLE_HOME));
  }
}

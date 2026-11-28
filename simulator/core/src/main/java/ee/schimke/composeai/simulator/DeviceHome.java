package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.app.role.RoleManager;
import android.content.Intent;
import android.os.Process;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowRoleManager;

/**
 * The device's home app ({@code --home <launcher.apk>}): another app's {@code MAIN} / {@code HOME}
 * activity is the home screen, in place of the simulator's own ({@code HomeScreen}, {@code
 * --launcher}). It runs in a simulator of its own, as a launcher runs in a process of its own, and
 * HOME, Back from an app's root and {@code am start -c android.intent.category.HOME} bring it on
 * screen ({@code DeviceApps#goHome}). It sees the device's other apps through their manifests
 * ({@link DevicePeers}) and starts them as any app starts another's activity.
 */
public final class DeviceHome {

  /** The home app's package, set for every app of its device. */
  public static final String PROPERTY = "composeai.simulator.device.home";

  private DeviceHome() {}

  /** The home app's package, or null when the device has none (the simulator's own, or none). */
  public static String packageName() {
    String home = System.getProperty(PROPERTY);
    return home == null || home.isBlank() ? null : home.trim();
  }

  public static boolean enabled() {
    return packageName() != null;
  }

  /** Whether [app] is the device's home app. */
  public static boolean isHome(Application app) {
    return app.getPackageName().equals(packageName());
  }

  /** The intent the system starts the home screen with, as {@code HOME} sends it. */
  public static Intent intent(String packageName) {
    return new Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_HOME)
        .setPackage(packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
  }

  /** {@code RoleManager.createRequestRoleIntent}'s action, and the role it asks for. */
  static final String REQUEST_ROLE = "android.app.role.action.REQUEST_ROLE";

  static final String EXTRA_ROLE_NAME = "android.app.role.extra.ROLE_NAME";

  /**
   * Before {@code Application.onCreate()}: the home app holds {@code ROLE_HOME}, as the default
   * launcher does, and every app of its device sees it hold it ({@code getRoleHolders}). Launchers
   * ask {@code isRoleHeld(ROLE_HOME)} at start, and send the user to choose them otherwise.
   */
  static void install(Application app) {
    String home = packageName();
    if (home == null) return;
    RoleManager roles = app.getSystemService(RoleManager.class);
    if (roles == null) return;
    ShadowRoleManager.addRoleHolder(RoleManager.ROLE_HOME, home, Process.myUserHandle());
    ShadowRoleManager shadow = Shadow.extract(roles);
    shadow.addAvailableRole(RoleManager.ROLE_HOME);
    if (isHome(app)) shadow.addHeldRole(RoleManager.ROLE_HOME);
  }

  /**
   * A role request ({@code RoleManager.createRequestRoleIntent}) or the default-apps settings
   * screens a launcher opens to be chosen as home: the permission controller's dialog. A role the
   * app holds already is granted ({@code RESULT_OK}) without asking, as on a device; any other the
   * user declines ({@code RESULT_CANCELED}), since roles are the device's to give (the home role is
   * {@code --home}'s). Each is a {@code systemUi} event. False for any other intent.
   */
  static boolean answer(
      Application app,
      Navigator navigator,
      Protocol protocol,
      Intent intent,
      int requestCode,
      Activity requester) {
    String action = intent.getAction();
    if (action == null) return false;
    int result;
    String role = null;
    switch (action) {
      case REQUEST_ROLE:
        role = intent.getStringExtra(EXTRA_ROLE_NAME);
        RoleManager roles = app.getSystemService(RoleManager.class);
        result =
            role != null && roles != null && roles.isRoleHeld(role)
                ? Activity.RESULT_OK
                : Activity.RESULT_CANCELED;
        break;
      case "android.settings.HOME_SETTINGS":
      case "android.settings.MANAGE_DEFAULT_APPS_SETTINGS":
        result = Activity.RESULT_CANCELED;
        break;
      default:
        return false;
    }
    boolean forResult = requester != null && requestCode >= 0;
    protocol.event(
        "systemUi",
        new Protocol.Json()
            .put("action", action)
            .put("role", role)
            .put("intent", Intents.toJson(intent))
            .put("requestCode", requestCode)
            .put(
                "answer",
                !forResult
                    ? null
                    : result == Activity.RESULT_OK ? "RESULT_OK" : "RESULT_CANCELED")
            .object());
    if (forResult) navigator.deliverResult(requester, requestCode, result, null);
    return true;
  }
}

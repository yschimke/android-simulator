package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.app.role.RoleManager;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.telecom.TelecomManager;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowRoleManager;
import org.robolectric.shadows.ShadowTelecomManager;
import org.robolectric.shadows.ShadowTelephony;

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

  static final String EXTRA_ROLE_NAME = "android.intent.extra.ROLE_NAME";

  /**
   * Before {@code Application.onCreate()}: the home app holds {@code ROLE_HOME}, as the default
   * launcher does, and every app of its device sees it hold it ({@code getRoleHolders}). Launchers
   * ask {@code isRoleHeld(ROLE_HOME)} at start, and send the user to choose them otherwise.
   */
  static void install(Application app) {
    RoleManager roles = app.getSystemService(RoleManager.class);
    if (roles == null) return;
    ShadowRoleManager shadow = Shadow.extract(roles);
    // The roles a phone offers: an app asks isRoleAvailable before it asks to be the default
    // (Fossify Messages finishes when ROLE_SMS is not).
    for (String role : ROLES) shadow.addAvailableRole(role);
    policy = "cancel";
    String home = packageName();
    if (home == null) return;
    ShadowRoleManager.addRoleHolder(RoleManager.ROLE_HOME, home, Process.myUserHandle());
    if (isHome(app)) shadow.addHeldRole(RoleManager.ROLE_HOME);
  }

  /** The roles of a phone's default-apps screen, each available to ask for. */
  static final String[] ROLES = {
    RoleManager.ROLE_HOME,
    RoleManager.ROLE_SMS,
    RoleManager.ROLE_DIALER,
    RoleManager.ROLE_BROWSER,
    RoleManager.ROLE_ASSISTANT,
    RoleManager.ROLE_CALL_SCREENING,
    RoleManager.ROLE_CALL_REDIRECTION,
  };

  /** How a role request is answered: {@code cancel} (the user declines) or {@code grant}. */
  private static volatile String policy = "cancel";

  /** [name], or {@code android.app.role.<NAME>} for a short name such as {@code sms}. */
  static String roleName(String name) {
    return name.contains(".") ? name : "android.app.role." + name.toUpperCase(java.util.Locale.ROOT);
  }

  /**
   * [app] holds [role], as when the user picks it as the default: {@code isRoleHeld}, {@code
   * getRoleHolders} and, for SMS and the dialer, {@code Telephony.Sms.getDefaultSmsPackage} and
   * {@code TelecomManager.getDefaultDialerPackage} say so.
   */
  static void grant(Application app, String role) {
    RoleManager roles = app.getSystemService(RoleManager.class);
    if (roles == null) return;
    ShadowRoleManager shadow = Shadow.extract(roles);
    shadow.addAvailableRole(role);
    // The app's own holder entry, which isRoleHeld and getRoleHolders read.
    if (!roles.isRoleHeld(role)) shadow.addHeldRole(role);
    if (RoleManager.ROLE_SMS.equals(role)) {
      ShadowTelephony.ShadowSms.setDefaultSmsPackage(app.getPackageName());
    }
    if (RoleManager.ROLE_DIALER.equals(role)) {
      TelecomManager telecom = (TelecomManager) app.getSystemService(Context.TELECOM_SERVICE);
      if (telecom != null) {
        ((ShadowTelecomManager) Shadow.extract(telecom))
            .setDefaultDialerPackage(app.getPackageName());
      }
    }
  }

  /** [app] no longer holds [role]. */
  static void revoke(Application app, String role) {
    RoleManager roles = app.getSystemService(RoleManager.class);
    if (roles == null) return;
    ShadowRoleManager shadow = Shadow.extract(roles);
    if (roles.isRoleHeld(role)) shadow.removeHeldRole(role);
    if (RoleManager.ROLE_SMS.equals(role)) ShadowTelephony.ShadowSms.setDefaultSmsPackage(null);
    if (RoleManager.ROLE_DIALER.equals(role)) {
      TelecomManager telecom = (TelecomManager) app.getSystemService(Context.TELECOM_SERVICE);
      if (telecom != null) {
        ((ShadowTelecomManager) Shadow.extract(telecom)).setDefaultDialerPackage(null);
      }
    }
  }

  /**
   * The {@code roles} command: {@code grant} and {@code revoke} (a role or a list, {@code sms} or
   * {@code android.app.role.SMS}) make the app the default for those roles or not, as the user
   * would in Settings; {@code policy} ({@code grant} or {@code cancel}) is how the app's next role
   * requests are answered. Answers the roles the app holds and the policy.
   */
  static JSONObject command(Application app, JSONObject c) throws JSONException {
    for (String role : names(c.opt("grant"))) grant(app, role);
    for (String role : names(c.opt("revoke"))) revoke(app, role);
    String next = c.optString("policy", null);
    if (next != null) {
      if (!next.equals("grant") && !next.equals("cancel")) {
        throw new IllegalArgumentException("policy is grant or cancel, not " + next);
      }
      policy = next;
    }
    RoleManager roles = app.getSystemService(RoleManager.class);
    JSONArray held = new JSONArray();
    JSONArray available = new JSONArray();
    for (String role : ROLES) {
      if (roles != null && roles.isRoleAvailable(role)) available.put(role);
      if (roles != null && roles.isRoleHeld(role)) held.put(role);
    }
    return new JSONObject().put("held", held).put("available", available).put("policy", policy);
  }

  private static List<String> names(Object value) throws JSONException {
    List<String> names = new ArrayList<>();
    if (value instanceof String) {
      names.add(roleName((String) value));
    } else if (value instanceof JSONArray) {
      JSONArray array = (JSONArray) value;
      for (int i = 0; i < array.length(); i++) names.add(roleName(array.getString(i)));
    }
    return names;
  }

  /**
   * A role request ({@code RoleManager.createRequestRoleIntent}) or the default-apps settings
   * screens a launcher opens to be chosen as home: the permission controller's dialog. A role the
   * app holds already is granted ({@code RESULT_OK}) without asking, as on a device; any other is
   * answered by the {@code roles} command's policy: declined ({@code RESULT_CANCELED}) by default,
   * or granted, as the user choosing the app as the default would. The home role is {@code
   * --home}'s, and never granted by a request. Each is a {@code systemUi} event. False for any
   * other intent.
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
        boolean held = role != null && roles != null && roles.isRoleHeld(role);
        if (!held
            && role != null
            && "grant".equals(policy)
            && !RoleManager.ROLE_HOME.equals(role)) {
          grant(app, role);
          held = true;
        }
        result = held ? Activity.RESULT_OK : Activity.RESULT_CANCELED;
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

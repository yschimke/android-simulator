package ee.schimke.composeai.simulator.shadows;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.UserHandle;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLauncherApps;

/**
 * {@code LauncherApps} as a launcher sees it on a device: the launchable activities are the ones
 * the package manager holds, the app's own and the device's other apps' ({@code DevicePeers}), and
 * {@code startMainActivity} starts one, as the system does for a launcher's icon. Robolectric's
 * shadow lists only what a test added ({@code addActivity}), and has no {@code startMainActivity},
 * {@code getProfiles} or {@code getLauncherUserInfo}, which reach the platform's absent service:
 * a launcher APK (KISS, Kvaesitso) has no apps to show or open.
 * What a test adds is still listed.
 */
@Implements(value = LauncherApps.class)
public class SimulatorShadowLauncherApps extends ShadowLauncherApps {

  private static Context context() {
    return RuntimeEnvironment.getApplication();
  }

  @Implementation
  @Override
  protected List<LauncherActivityInfo> getActivityList(String packageName, UserHandle user) {
    List<LauncherActivityInfo> all = new ArrayList<>(super.getActivityList(packageName, user));
    Set<ComponentName> seen = new LinkedHashSet<>();
    for (LauncherActivityInfo info : all) seen.add(info.getComponentName());
    Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
    if (packageName != null) launcher.setPackage(packageName);
    for (ResolveInfo resolved : context().getPackageManager().queryIntentActivities(launcher, 0)) {
      ActivityInfo activity = resolved.activityInfo;
      ComponentName name = new ComponentName(activity.packageName, activity.name);
      if (!seen.add(name)) continue;
      LauncherActivityInfo info = launcherActivityInfo(activity, user);
      if (info != null) all.add(info);
    }
    return all;
  }

  @Implementation
  protected LauncherActivityInfo resolveActivity(Intent intent, UserHandle user) {
    ResolveInfo resolved = context().getPackageManager().resolveActivity(intent, 0);
    return resolved == null ? null : launcherActivityInfo(resolved.activityInfo, user);
  }

  /** As the system starts a launcher's icon: a new task, or the running one brought forward. */
  @Implementation
  protected void startMainActivity(
      ComponentName component, UserHandle user, Rect sourceBounds, Bundle opts) {
    Intent intent =
        new Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
    intent.setSourceBounds(sourceBounds);
    context().startActivity(intent, opts);
  }

  /** The app's details screen in Settings, which the system has; reported where it is answered. */
  @Implementation
  @Override
  protected void startAppDetailsActivity(
      ComponentName component, UserHandle user, Rect sourceBounds, Bundle opts) {
    Intent intent =
        new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(android.net.Uri.fromParts("package", component.getPackageName(), null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    intent.setSourceBounds(sourceBounds);
    context().startActivity(intent, opts);
  }

  @Implementation
  @Override
  protected boolean isPackageEnabled(String packageName, UserHandle user) {
    if (super.isPackageEnabled(packageName, user)) return true;
    try {
      return context().getPackageManager().getApplicationInfo(packageName, 0).enabled;
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  @Implementation
  @Override
  protected boolean isActivityEnabled(ComponentName component, UserHandle user) {
    if (super.isActivityEnabled(component, user)) return true;
    try {
      return context().getPackageManager().getActivityInfo(component, 0).isEnabled();
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  @Implementation
  @Override
  protected ApplicationInfo getApplicationInfo(String packageName, int flags, UserHandle user)
      throws PackageManager.NameNotFoundException {
    try {
      return super.getApplicationInfo(packageName, flags, user);
    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
      return context().getPackageManager().getApplicationInfo(packageName, flags);
    }
  }

  /**
   * The profiles a launcher shows apps for: the user's, from {@code UserManager}. The platform asks
   * the launcher-apps service, which Robolectric does not have (Kvaesitso builds its app list per
   * profile).
   */
  @Implementation(minSdk = android.os.Build.VERSION_CODES.O)
  protected List<UserHandle> getProfiles() {
    android.os.UserManager users = context().getSystemService(android.os.UserManager.class);
    List<UserHandle> profiles = users == null ? null : users.getUserProfiles();
    return profiles == null || profiles.isEmpty()
        ? java.util.Collections.singletonList(android.os.Process.myUserHandle())
        : profiles;
  }

  /** What a launcher knows of [user] (API 35): the full system user, its serial number. */
  @Implementation(minSdk = 35)
  protected @org.robolectric.annotation.ClassName("android.content.pm.LauncherUserInfo") Object
      getLauncherUserInfo(UserHandle user) {
    android.os.UserManager users = context().getSystemService(android.os.UserManager.class);
    int serial = users == null ? 0 : (int) users.getSerialNumberForUser(user);
    String type = "android.os.usertype.full.SYSTEM";
    try {
      Class<?> info = Class.forName("android.content.pm.LauncherUserInfo");
      for (Constructor<?> c : info.getDeclaredConstructors()) {
        Class<?>[] types = c.getParameterTypes();
        if (types.length < 2 || types[0] != String.class || types[1] != int.class) continue;
        c.setAccessible(true);
        return types.length == 2
            ? c.newInstance(type, serial)
            : c.newInstance(type, serial, new Bundle());
      }
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("LauncherApps: cannot describe user " + user + ": " + e);
    }
    return null;
  }

  /**
   * The default launcher may read and pin other apps' shortcuts: the device's home app ({@code
   * --home}) holds it, as the system grants it to the {@code ROLE_HOME} holder.
   */
  @Implementation
  @Override
  protected boolean hasShortcutHostPermission() {
    return super.hasShortcutHostPermission()
        || ee.schimke.composeai.simulator.DeviceHome.isHome(RuntimeEnvironment.getApplication());
  }

  /**
   * A {@code LauncherActivityInfo} for [activity], built as the system service builds it: through
   * {@code LauncherActivityInfoInternal} from API 31, from the activity directly before. Null when
   * this platform has neither constructor.
   */
  static LauncherActivityInfo launcherActivityInfo(ActivityInfo activity, UserHandle user) {
    Context context = context();
    try {
      Class<?> internalClass;
      try {
        internalClass = Class.forName("android.content.pm.LauncherActivityInfoInternal");
      } catch (ClassNotFoundException e) {
        internalClass = null;
      }
      if (internalClass != null) {
        Object internal = null;
        for (Constructor<?> c : internalClass.getConstructors()) {
          Class<?>[] types = c.getParameterTypes();
          if (types.length == 0 || types[0] != ActivityInfo.class) continue;
          Object[] args = new Object[types.length];
          for (int i = 0; i < types.length; i++) args[i] = argument(types[i], activity, user);
          internal = c.newInstance(args);
          break;
        }
        if (internal != null) {
          Constructor<LauncherActivityInfo> c =
              LauncherActivityInfo.class.getDeclaredConstructor(Context.class, internalClass);
          c.setAccessible(true);
          return c.newInstance(context, internal);
        }
      }
      Constructor<LauncherActivityInfo> c =
          LauncherActivityInfo.class.getDeclaredConstructor(
              Context.class, ActivityInfo.class, UserHandle.class);
      c.setAccessible(true);
      return c.newInstance(context, activity, user);
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("LauncherApps: cannot describe " + activity.name + ": " + e);
      return null;
    }
  }

  private static Object argument(Class<?> type, ActivityInfo activity, UserHandle user)
      throws ReflectiveOperationException {
    if (type == ActivityInfo.class) return activity;
    if (type == UserHandle.class) return user != null ? user : android.os.Process.myUserHandle();
    if (type == boolean.class) return false;
    if (type == int.class) return 0;
    if (type == long.class) return 0L;
    if (type == float.class) return 0f;
    if (type.getName().equals("android.content.pm.IncrementalStatesInfo")) {
      // Fully loaded: not an app still streaming in.
      try {
        return type.getConstructor(boolean.class, float.class, long.class)
            .newInstance(false, 1f, 0L);
      } catch (NoSuchMethodException e) {
        return type.getConstructor(boolean.class, float.class).newInstance(false, 1f);
      }
    }
    return null;
  }
}

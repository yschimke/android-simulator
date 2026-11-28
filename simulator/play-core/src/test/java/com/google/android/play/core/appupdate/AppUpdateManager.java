package com.google.android.play.core.appupdate;

import android.app.Activity;
import com.google.android.gms.tasks.Task;

/** Test-only mirror of {@code com.google.android.play.core.appupdate.AppUpdateManager}. */
public interface AppUpdateManager {
  Task<AppUpdateInfo> getAppUpdateInfo();

  boolean startUpdateFlowForResult(
      AppUpdateInfo appUpdateInfo, int appUpdateType, Activity activity, int requestCode);

  boolean startUpdateFlowForResult(
      AppUpdateInfo appUpdateInfo,
      androidx.activity.result.ActivityResultLauncher<?> launcher,
      Object options);

  boolean startUpdateFlowForResult(
      AppUpdateInfo appUpdateInfo,
      int appUpdateType,
      com.google.android.play.core.common.IntentSenderForResultStarter starter,
      int requestCode);

  Task<Integer> startUpdateFlow(AppUpdateInfo appUpdateInfo, Activity activity, Object options);

  Task<Void> completeUpdate();

  void registerListener(Object listener);

  void unregisterListener(Object listener);
}

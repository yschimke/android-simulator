package ee.schimke.composeai.simulator.shadows.play;

import ee.schimke.composeai.simulator.play.core.PlayCore;
import java.lang.reflect.Method;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.play.core.appupdate.AppUpdateInfo} reading update
 * availability, version code, staleness, priority, install status, and allowed update types from
 * {@link PlayCore}.
 */
@Implements(className = ShadowAppUpdateInfo.APP_UPDATE_INFO, isInAndroidSdk = false)
public class ShadowAppUpdateInfo {

  public static final String APP_UPDATE_INFO =
      "com.google.android.play.core.appupdate.AppUpdateInfo";
  private static final String APP_UPDATE_OPTIONS =
      "com.google.android.play.core.appupdate.AppUpdateOptions";

  @Implementation
  protected int updateAvailability() {
    return PlayCore.getOrCreate().updateAvailability();
  }

  @Implementation
  protected int availableVersionCode() {
    return PlayCore.getOrCreate().availableVersionCode();
  }

  @Implementation
  protected Integer clientVersionStalenessDays() {
    return PlayCore.getOrCreate().stalenessDays();
  }

  @Implementation
  protected int updatePriority() {
    return PlayCore.getOrCreate().updatePriority();
  }

  @Implementation
  protected int installStatus() {
    return PlayCore.getOrCreate().installStatus();
  }

  @Implementation
  protected long bytesDownloaded() {
    return PlayCore.getOrCreate().bytesDownloaded();
  }

  @Implementation
  protected long totalBytesToDownload() {
    return PlayCore.getOrCreate().totalBytesToDownload();
  }

  @Implementation
  protected boolean isUpdateTypeAllowed(int appUpdateType) {
    return PlayCore.getOrCreate().isUpdateTypeAllowed(appUpdateType);
  }

  @Implementation
  protected boolean isUpdateTypeAllowed(@ClassName(APP_UPDATE_OPTIONS) Object options) {
    int type = PlayCore.APP_UPDATE_TYPE_FLEXIBLE;
    if (options != null) {
      try {
        Method m = options.getClass().getMethod("appUpdateType");
        m.setAccessible(true);
        Object val = m.invoke(options);
        if (val instanceof Number) type = ((Number) val).intValue();
      } catch (ReflectiveOperationException | RuntimeException ignored) {
      }
    }
    return PlayCore.getOrCreate().isUpdateTypeAllowed(type);
  }
}

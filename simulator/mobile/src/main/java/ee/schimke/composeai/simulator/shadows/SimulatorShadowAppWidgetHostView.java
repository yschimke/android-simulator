package ee.schimke.composeai.simulator.shadows;

import android.appwidget.AppWidgetHostView;
import android.content.Context;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowViewGroup;

/**
 * Lets {@code AppWidgetHostView} be itself. Robolectric's shadow runs the framework's {@code
 * updateAppWidget} but replaces {@code setAppWidget}, so a widget gets neither the default padding
 * nor the provider's label as its content description that a launcher's host view gives it. Added to the shadow map by
 * {@link SimulatorSandbox} in place of Robolectric's.
 */
@Implements(AppWidgetHostView.class)
public class SimulatorShadowAppWidgetHostView extends ShadowViewGroup {

  /**
   * The provider's context, which the host view builds from the provider's {@code ApplicationInfo}
   * after checking its APK paths against the package manager's; Robolectric's has no code path to
   * check. The only provider here is the app itself.
   */
  @Implementation
  protected Context getRemoteContextEnsuringCorrectCachedApkPath() {
    return RuntimeEnvironment.getApplication();
  }
}

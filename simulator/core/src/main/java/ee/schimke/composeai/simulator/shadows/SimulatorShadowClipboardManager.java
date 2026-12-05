package ee.schimke.composeai.simulator.shadows;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import ee.schimke.composeai.simulator.AppFocus;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowClipboardManager;

/**
 * Robolectric's {@code ClipboardManager} shadow, hiding the clip from an app in the background, as
 * Android 10 does for a target of API 29 and up ({@link AppFocus#clipboardHidden}): it reads null
 * until it is on screen again. Added to the shadow map by name, by {@code SimulatorSandbox}.
 */
@Implements(ClipboardManager.class)
public class SimulatorShadowClipboardManager extends ShadowClipboardManager {

  @Implementation
  @Override
  protected ClipData getPrimaryClip() {
    if (AppFocus.clipboardHidden()) return null;
    ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
        "ClipboardManager.getPrimaryClip", "clipboard", "Personal info", null);
    return super.getPrimaryClip();
  }

  @Implementation
  @Override
  protected ClipDescription getPrimaryClipDescription() {
    return AppFocus.clipboardHidden() ? null : super.getPrimaryClipDescription();
  }

  @Implementation
  @Override
  protected boolean hasPrimaryClip() {
    return !AppFocus.clipboardHidden() && super.hasPrimaryClip();
  }

  @Implementation
  @Override
  protected boolean hasText() {
    return !AppFocus.clipboardHidden() && super.hasText();
  }
}

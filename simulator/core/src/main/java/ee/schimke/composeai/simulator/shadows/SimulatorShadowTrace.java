package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.TraceLog;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowTrace;

/**
 * Robolectric's {@code android.os.Trace}, and each section's begin and end on both clocks for the
 * {@code capture} command's timeline ({@link TraceLog}), so an app's own sections ({@code
 * Trace.beginSection}, {@code androidx.tracing}'s {@code trace { }}) line up with its frames. Added
 * to the shadow map by name, by {@code SimulatorSandbox}.
 */
@Implements(className = "android.os.Trace", isInAndroidSdk = false)
public class SimulatorShadowTrace extends ShadowTrace {

  @Implementation
  protected static void beginSection(String sectionName) {
    ShadowTrace.beginSection(sectionName);
    TraceLog.begin(sectionName);
  }

  @Implementation
  protected static void endSection() {
    ShadowTrace.endSection();
    TraceLog.end();
  }

  @Implementation
  protected static synchronized void beginAsyncSection(String sectionName, int cookie) {
    ShadowTrace.beginAsyncSection(sectionName, cookie);
    TraceLog.beginAsync(sectionName, cookie);
  }

  @Implementation
  protected static synchronized void endAsyncSection(String sectionName, int cookie) {
    ShadowTrace.endAsyncSection(sectionName, cookie);
    TraceLog.endAsync(sectionName, cookie);
  }
}

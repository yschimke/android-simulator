package ee.schimke.composeai.simulator.firebase;

import java.lang.reflect.Method;

/**
 * Tells the simulator's privacy audit what a Firebase SDK would have uploaded, where a stand-in
 * keeps it on the device. By reflection: this module does not depend on the simulator's core.
 */
final class SdkTelemetryAudit {

  private static volatile Method method;
  private static volatile boolean resolved;

  private SdkTelemetryAudit() {}

  static void record(String sdkPrefix, String host, String detail, String payload) {
    if (!resolved) {
      try {
        method =
            Class.forName("ee.schimke.composeai.simulator.privacy.PrivacyAudit")
                .getMethod(
                    "recordSdkTelemetry",
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    String.class);
      } catch (ReflectiveOperationException ignored) {
        // No audit here, as in a unit test.
      } finally {
        resolved = true;
      }
    }
    Method m = method;
    if (m == null) return;
    try {
      m.invoke(null, sdkPrefix, host, "firebase", detail, payload);
    } catch (ReflectiveOperationException ignored) {
      // The audit is best effort.
    }
  }
}

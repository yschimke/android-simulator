package ee.schimke.composeai.simulator.shadows;

import android.os.Debug;
import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDebug;

/**
 * {@link Debug#dumpHprofData(String)} writes a heap dump, as ART's does: the simulator JVM's own,
 * from {@link HotSpotDiagnosticMXBean#dumpHeap}, which is the same HPROF format. LeakCanary (and
 * any tool built on Shark) reads it. Robolectric's {@link ShadowDebug} has no heap dump, so the
 * call reached the framework's native {@code VMDebug} and wrote nothing.
 *
 * <p>The dump is the whole JVM's, live objects only (a full GC first, as ART's dump after
 * LeakCanary's {@code Runtime.gc()}): the app's objects, and the framework's and Robolectric's next
 * to them. A leak's path from a GC root through the app's classes is the same as on a device.
 */
@Implements(Debug.class)
public class SimulatorShadowDebug extends ShadowDebug {

  @Implementation
  protected static void dumpHprofData(String fileName) throws IOException {
    dump(new File(fileName).toPath());
  }

  /** Writes the JVM's live heap to [target] as HPROF, replacing any file there. */
  public static void dump(Path target) throws IOException {
    Path absolute = target.toAbsolutePath();
    if (absolute.getParent() != null) Files.createDirectories(absolute.getParent());
    // HotSpot refuses a file that exists and a name without .hprof; ART overwrites either.
    Path out = absolute;
    if (!absolute.getFileName().toString().endsWith(".hprof")) {
      out = Files.createTempFile(absolute.getParent(), "dump", ".hprof");
    }
    Files.deleteIfExists(out);
    HotSpotDiagnosticMXBean bean =
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
    if (bean == null) throw new IOException("this JVM cannot dump its heap");
    bean.dumpHeap(out.toString(), /* live= */ true);
    if (!out.equals(absolute)) {
      Files.move(out, absolute, StandardCopyOption.REPLACE_EXISTING);
    }
  }
}

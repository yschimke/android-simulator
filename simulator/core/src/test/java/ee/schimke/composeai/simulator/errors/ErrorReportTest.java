package ee.schimke.composeai.simulator.errors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ErrorReportTest {

  private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
  private PrintStream realStderr;
  private String nativeText;
  private int nativeClears;

  @Before
  public void setUp() {
    realStderr = System.err;
    System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
    nativeText = null;
    nativeClears = 0;
    ErrorReport.nativeSource(() -> nativeText, () -> nativeClears++);
    ErrorReport.clear();
  }

  @After
  public void tearDown() {
    System.setErr(realStderr);
    ErrorReport.nativeSource(null, null);
    ErrorReport.clear();
  }

  @Test
  public void eachDistinctErrorIsOneEntryThatCountsAndIsPrintedOnce() {
    ErrorReport.simulator("dlopen", "libvulkan.so: cannot open shared object file");
    ErrorReport.simulator("dlopen", "libvulkan.so: cannot open shared object file");
    ErrorReport.app("Unity", "Curl error 56: CONNECT tunnel failed, response 403");
    ErrorReport.network("connect", "example.com (93.184.215.14:443): refused");

    assertEquals(
        List.of(
            new ErrorReport.Entry(
                "simulator", "dlopen", "libvulkan.so: cannot open shared object file", 2),
            new ErrorReport.Entry("network", "connect", "example.com (93.184.215.14:443): refused", 1),
            new ErrorReport.Entry(
                "app", "Unity", "Curl error 56: CONNECT tunnel failed, response 403", 1)),
        ErrorReport.entries());
    // The app's own error is in its log already; the simulator's and the network's are printed once.
    assertEquals(
        "android-simulator: dlopen: libvulkan.so: cannot open shared object file\n"
            + "android-simulator: connect: example.com (93.184.215.14:443): refused\n",
        stderr.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
  }

  @Test
  public void nativeCodesEntriesJoinTheReportAndAClearEmptiesNativeCodesToo() {
    nativeText =
        "simulator\taudio\t1\tOpenSL ES has no output here\n"
            + "app\tUnity\t3\t[GDPR] isgdpr failed: Failed to receive data\n"
            + "dropped\t4\n";
    ErrorReport.simulator("AudioManager", "getProperty(x) has no value here");

    assertEquals(
        List.of(
            new ErrorReport.Entry("simulator", "AudioManager", "getProperty(x) has no value here", 1),
            new ErrorReport.Entry("simulator", "audio", "OpenSL ES has no output here", 1),
            new ErrorReport.Entry("app", "Unity", "[GDPR] isgdpr failed: Failed to receive data", 3)),
        ErrorReport.entries());
    assertEquals(4, ErrorReport.dropped());

    int before = nativeClears;
    ErrorReport.clear();
    // Native code's recorder is emptied, its cap with it, not just counted from here.
    assertEquals(before + 1, nativeClears);
    nativeText = "app\tUnity\t2\t[GDPR] isgdpr failed: Failed to receive data\n";
    assertEquals(
        List.of(
            new ErrorReport.Entry("app", "Unity", "[GDPR] isgdpr failed: Failed to receive data", 2)),
        ErrorReport.entries());
    assertEquals(0, ErrorReport.dropped());
  }

  @Test
  public void theSummaryHeadsTheEntriesWithTheirCountsPerSource() {
    List<ErrorReport.Entry> entries =
        List.of(
            new ErrorReport.Entry("simulator", "dlopen", "libvulkan.so: missing", 2),
            new ErrorReport.Entry("app", "Unity", "a", 1),
            new ErrorReport.Entry("app", "Unity", "b", 1));

    assertEquals(
        List.of(
            "android-simulator: errors this run: 1 simulator, 2 app",
            "  [simulator] dlopen: libvulkan.so: missing (×2)",
            "  [app] Unity: a",
            "  … 1 more (the errors command lists all)"),
        ErrorReport.summary(entries, 0, 2));
    assertTrue(ErrorReport.summary(List.of(), 0, 2).isEmpty());
  }
}

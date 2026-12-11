package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import ee.schimke.composeai.simulator.errors.ErrorReport;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.shadows.ShadowLog;

public class AppErrorsTest {

  /** ShadowLog's logging calls, which are its shadows' and so protected. */
  private static final class Logs extends ShadowLog {
    static void error(String tag, String message) {
      e(tag, message);
    }

    static void warning(String tag, String message) {
      w(tag, message);
    }
  }

  @Before
  public void setUp() {
    ShadowLog.reset();
    ShadowLog.setCaptureLogsEnabled(true);
    AppErrors.beforeLogCleared();
    ErrorReport.clear();
  }

  @After
  public void tearDown() {
    ShadowLog.reset();
    AppErrors.beforeLogCleared();
    ErrorReport.clear();
  }

  @Test
  public void theAppsErrorLogsAreKeptWhenLogcatIsCleared() {
    Logs.error("Game", "could not load level 3");
    Logs.warning("Game", "only a warning");
    Logs.error("Game", "could not load level 3");
    assertEquals(
        List.of(new ErrorReport.Entry("app", "Game", "could not load level 3", 2)),
        AppErrors.entries());

    // logcat -c empties ShadowLog, as Logcat's clear does; the report already has what it held.
    AppErrors.beforeLogCleared();
    ShadowLog.clear();
    ShadowLog.setCaptureLogsEnabled(true);
    Logs.error("Game", "could not load level 3");
    Logs.error("Net", "timeout");
    assertEquals(
        List.of(
            new ErrorReport.Entry("app", "Game", "could not load level 3", 3),
            new ErrorReport.Entry("app", "Net", "timeout", 1)),
        AppErrors.entries());

    AppErrors.clear();
    assertEquals(List.of(), AppErrors.entries());
  }
}

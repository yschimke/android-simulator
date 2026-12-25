package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.AsyncQueryHandler;
import android.database.Cursor;
import android.os.Looper;
import android.provider.CalendarContract;
import ee.schimke.composeai.simulator.CalendarProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowAsyncQueryHandler.class)
public class SimulatorShadowAsyncQueryHandlerTest {

  @Test
  public void theResultComesLaterOnTheHandlersLooper() throws Exception {
    Application app = RuntimeEnvironment.getApplication();
    CalendarProvider.install(app);
    List<String> calls = new ArrayList<>();
    Cursor[] result = new Cursor[1];
    AsyncQueryHandler handler =
        new AsyncQueryHandler(app.getContentResolver()) {
          @Override
          protected void onQueryComplete(int token, Object cookie, Cursor cursor) {
            calls.add("complete " + token + " on main " + (Looper.myLooper() == Looper.getMainLooper()));
            result[0] = cursor;
          }
        };

    handler.startQuery(3, null, CalendarContract.Calendars.CONTENT_URI, null, null, null, null);
    calls.add("started");
    assertNull("not inside startQuery", result[0]);

    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (result[0] == null && System.nanoTime() < deadline) {
      Shadows.shadowOf(Looper.getMainLooper()).idle();
      Thread.sleep(10);
    }
    assertEquals(List.of("started", "complete 3 on main true"), calls);
    assertTrue(result[0] != null);
    result[0].close();
  }
}

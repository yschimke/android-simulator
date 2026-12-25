package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import android.widget.Toast;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowToast;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** A toast the app shows reaches the agent: kept for the {@code toasts} command. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowToast.class)
public class ToastsTest {

  @Test
  public void aShownToastIsKeptWithItsTextAndDuration() throws Exception {
    Toasts.command(new JSONObject().put("clear", true));
    Toast.makeText(RuntimeEnvironment.getApplication(), "No barcode found", Toast.LENGTH_LONG)
        .show();
    JSONArray toasts = Toasts.command(new JSONObject().put("clear", true)).getJSONArray("toasts");
    assertEquals(1, toasts.length());
    assertEquals("No barcode found", toasts.getJSONObject(0).getString("text"));
    assertEquals("long", toasts.getJSONObject(0).getString("duration"));
    assertEquals(0, Toasts.command(new JSONObject()).getJSONArray("toasts").length());
  }
}

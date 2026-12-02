package ee.schimke.composeai.simulator.wear.complications;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.wear.expression.ProtoLayoutDynamicFloat;
import com.google.wear.services.complications.ComplicationData;
import com.google.wear.services.complications.PlainComplicationText;
import com.google.wear.services.complications.TimeDifferenceComplicationText;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Test;

public class WearComplicationsTest {

  /** {@code ComplicationType.SHORT_TEXT.toWireComplicationType()}. */
  private static final int SHORT_TEXT = 3;

  @Test
  public void builderKeepsWhatTheAppSetAndCopies() {
    ComplicationData data =
        new ComplicationData.Builder(SHORT_TEXT)
            .setShortText(new PlainComplicationText("Song"))
            .setShortTitle(new PlainComplicationText("Artist"))
            .setRangedValue(0.25f)
            .setColorRampInterpolated(true)
            .build();

    assertEquals(SHORT_TEXT, data.getType());
    assertEquals("Song", ((PlainComplicationText) data.getShortText()).getText());
    assertEquals(0.25f, data.getRangedValue(), 0f);
    assertTrue(data.isColorRampInterpolated());
    assertEquals(0f, data.getRangedMaxValue(), 0f);
    assertNull(data.getLongText());

    ComplicationData copy =
        new ComplicationData.Builder(data)
            .setShortText(new PlainComplicationText("Next song"))
            .build();
    assertEquals("Next song", copy.getShortText().summary());
    assertEquals("Artist", copy.getShortTitle().summary());
    assertEquals("Song", data.getShortText().summary());
  }

  @Test
  public void fieldsSummarizeTextsAndNumbers() throws Exception {
    ComplicationData data =
        new ComplicationData.Builder(SHORT_TEXT)
            .setShortText(
                new TimeDifferenceComplicationText.Builder()
                    .setReferencePeriodStartMillis(1000)
                    .setReferencePeriodEndMillis(2000)
                    .setSurroundingText("in")
                    .setMinimumUnit(TimeUnit.MINUTES)
                    .build())
            .setContentDescription(new PlainComplicationText("Now playing"))
            .setRangedDynamicValue(ProtoLayoutDynamicFloat.fromBytes(new byte[] {1, 2}))
            .setRangedMaxValue(100f)
            .build();

    JSONObject fields = WearComplications.fields(data);
    assertEquals("in (time difference 1000..2000)", fields.getString("shortText"));
    assertEquals("Now playing", fields.getString("contentDescription"));
    assertEquals(100.0, fields.getDouble("rangedMaxValue"), 0.0);
    assertEquals("ProtoLayoutDynamicFloat", fields.getString("rangedDynamicValue"));
    assertFalse(fields.has("longText"));
  }

  @Test
  public void dynamicExpressionsKeepTheirBytes() {
    byte[] bytes = {7, 8, 9};
    ProtoLayoutDynamicFloat value = ProtoLayoutDynamicFloat.fromBytes(bytes);
    bytes[0] = 0;
    assertEquals(7, value.toBytes()[0]);
    assertEquals(value, ProtoLayoutDynamicFloat.fromBytes(new byte[] {7, 8, 9}));
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * {@code evaluateJavascript}'s values as a device's WebView hands them back, which is {@code
 * JSON.stringify}'s writing of them: numbers above all, as JavaScript prints them.
 */
public class WebViewJsonTest {

  @Test
  public void wholeNumbersBelow1e21HaveNoExponentAndNoDecimalPoint() {
    assertEquals("1", WebViewTab.number(1.0));
    assertEquals("-42", WebViewTab.number(-42.0));
    // Past what a long holds, still as JavaScript writes it, not 9223372036854775807.
    assertEquals("100000000000000000000", WebViewTab.number(1e20));
    assertEquals("-100000000000000000000", WebViewTab.number(-1e20));
    // The shortest digits that round-trip, then zeros: 2^60.
    assertEquals("1152921504606847000", WebViewTab.number(Math.pow(2, 60)));
    assertEquals("9007199254740992", WebViewTab.number(Math.pow(2, 53)));
  }

  @Test
  public void from1e21AndBelow1eMinus6ItIsAnExponent() {
    assertEquals("1e+21", WebViewTab.number(1e21));
    assertEquals("1.5e+300", WebViewTab.number(1.5e300));
    assertEquals("1.5e-7", WebViewTab.number(1.5e-7));
    assertEquals("0.000001", WebViewTab.number(1e-6));
  }

  @Test
  public void fractionsZeroAndWhatJsonHasNot() {
    assertEquals("0.1", WebViewTab.number(0.1));
    assertEquals("123.456", WebViewTab.number(123.456));
    assertEquals("0", WebViewTab.number(-0.0));
    assertEquals("null", WebViewTab.number(Double.NaN));
    assertEquals("null", WebViewTab.number(Double.POSITIVE_INFINITY));
  }

  @Test
  public void nestedNumbersAndMinusZeroAtTheTop() throws Exception {
    JSONObject nested =
        new JSONObject()
            .put("result", new JSONObject().put("value", new JSONArray().put(1e20).put(0.5)));
    assertEquals("[100000000000000000000,0.5]", WebViewTab.evaluationJson(nested));
    JSONObject minusZero =
        new JSONObject()
            .put("result", new JSONObject().put("type", "number").put("unserializableValue", "-0"));
    assertEquals("0", WebViewTab.evaluationJson(minusZero));
    // However the parser read the number: a long past 2^53, a BigDecimal.
    JSONObject parsed =
        new JSONObject()
            .put(
                "result",
                new JSONObject()
                    .put(
                        "value",
                        new JSONArray()
                            .put(1152921504606846976L)
                            .put(new java.math.BigDecimal("1E+20"))
                            .put(7)));
    assertEquals("[1152921504606847000,100000000000000000000,7]", WebViewTab.evaluationJson(parsed));
  }
}

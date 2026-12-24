package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class CarHostTest {

  public static final class FakeDistance {
    private final double value;
    private final int unit;

    FakeDistance(double value, int unit) {
      this.value = value;
      this.unit = unit;
    }

    public double getDisplayDistance() {
      return value;
    }

    public int getDisplayUnit() {
      return unit;
    }
  }

  public static final class DistanceSpan {
    private final FakeDistance distance;

    DistanceSpan(FakeDistance distance) {
      this.distance = distance;
    }

    public FakeDistance getDistance() {
      return distance;
    }
  }

  public static final class DurationSpan {
    private final long seconds;

    DurationSpan(long seconds) {
      this.seconds = seconds;
    }

    public long getDurationSeconds() {
      return seconds;
    }
  }

  public static final class FakeSpanWrapper {
    private final int start;
    private final int end;
    private final Object span;

    FakeSpanWrapper(int start, int end, Object span) {
      this.start = start;
      this.end = end;
      this.span = span;
    }

    public int getStart() {
      return start;
    }

    public int getEnd() {
      return end;
    }

    public Object getCarSpan() {
      return span;
    }
  }

  public static final class FakeCarText {
    private final String text;
    private final List<FakeSpanWrapper> spans;

    FakeCarText(String text, List<FakeSpanWrapper> spans) {
      this.text = text;
      this.spans = spans;
    }

    public List<FakeSpanWrapper> getSpans() {
      return spans;
    }

    @Override
    public String toString() {
      return text;
    }
  }

  @Test
  public void carTextExpandsDistanceAndDurationSpans() {
    FakeCarText placeDetail =
        new FakeCarText(
            "  \u00b7 Hall A",
            Collections.singletonList(
                new FakeSpanWrapper(0, 1, new DistanceSpan(new FakeDistance(2.5, 2)))));
    assertEquals("2.5 km \u00b7 Hall A", CarTextFormat.carText(placeDetail));

    FakeCarText eta =
        new FakeCarText(
            "  \u00b7  ",
            Arrays.asList(
                new FakeSpanWrapper(0, 1, new DurationSpan(900L)),
                new FakeSpanWrapper(4, 5, new DistanceSpan(new FakeDistance(12.3, 3)))));
    assertEquals("15 min \u00b7 12.3 km", CarTextFormat.carText(eta));
  }

  @Test
  public void formatDistanceAndDurationCoverAllUnits() {
    assertEquals("250 m", CarTextFormat.formatDistance(250, 1));
    assertEquals("1 km", CarTextFormat.formatDistance(1.0, 2));
    assertEquals("1.0 km", CarTextFormat.formatDistance(1.0, 3));
    assertEquals("2.5 mi", CarTextFormat.formatDistance(2.5, 4));
    assertEquals("2.5 mi", CarTextFormat.formatDistance(2.5, 5));
    assertEquals("500 ft", CarTextFormat.formatDistance(500, 6));
    assertEquals("100 yd", CarTextFormat.formatDistance(100, 7));

    assertEquals("1 min", CarTextFormat.formatDuration(20));
    assertEquals("15 min", CarTextFormat.formatDuration(900));
    assertEquals("1 hr", CarTextFormat.formatDuration(3600));
    assertEquals("2 hr 5 min", CarTextFormat.formatDuration(7500));
    assertNull(CarTextFormat.formatDuration(-1));
  }

  @Test
  public void contentLimitsMatchConstraintManagerConstants() {
    assertEquals(6, CarTextFormat.contentLimit(0)); // LIST
    assertEquals(6, CarTextFormat.contentLimit(1)); // GRID
    assertEquals(6, CarTextFormat.contentLimit(2)); // PLACE_LIST
    assertEquals(3, CarTextFormat.contentLimit(3)); // ROUTE_LIST
    assertEquals(4, CarTextFormat.contentLimit(4)); // PANE
  }

  /** What the library hands a host's {@code OnDoneCallback}. */
  public static final class FakeBundleable {
    private final Object value;

    FakeBundleable(Object value) {
      this.value = value;
    }

    public Object get() {
      return value;
    }
  }

  @Test
  public void aSectionsItemsComeInOnSuccessesBundleable() throws Exception {
    Object[] sent = {new FakeBundleable(Arrays.asList("Garage", "Gate"))};
    assertEquals(Arrays.asList("Garage", "Gate"), CarValues.deliveredItems("onSuccess", sent));
    assertEquals(
        Collections.emptyList(), CarValues.deliveredItems("onSuccess", new Object[] {null}));
    Object[] failure = {new FakeBundleable("could not serialize")};
    assertEquals(Collections.emptyList(), CarValues.deliveredItems("onFailure", failure));
  }

  /** Stands in for {@code ListDelegateImpl} and the stub that holds its list. */
  public static final class FakeListDelegate {
    private final Object mStub = new FakeRemoteList();
  }

  private static final class FakeRemoteList {
    private final List<String> mContent = Arrays.asList("Garage", "Gate");
  }

  @Test
  public void aSectionsItemsAreReadFromTheAppsOwnList() {
    assertEquals(Arrays.asList("Garage", "Gate"), CarValues.ownItems(new FakeListDelegate()));
    assertNull(CarValues.ownItems("another library's"));
  }

  /** Stands in for {@code CarColor}. */
  public static final class FakeCarColor {
    private final int type;

    FakeCarColor(int type) {
      this.type = type;
    }

    public int getType() {
      return type;
    }

    public int getColor() {
      return 0xFF111111;
    }

    public int getColorDark() {
      return 0xFFEEEEEE;
    }
  }

  @Test
  public void coloursAreTheDarkScreens() {
    int otherwise = 0xFF000001;
    int primary = 0xFF000002;
    assertEquals(otherwise, CarValues.color(null, otherwise, primary));
    assertEquals(otherwise, CarValues.color(new FakeCarColor(1), otherwise, primary));
    assertEquals(primary, CarValues.color(new FakeCarColor(2), otherwise, primary));
    assertEquals(0xFFEEEEEE, CarValues.color(new FakeCarColor(0), otherwise, primary));
    assertEquals(0xFFFFFFFF, CarValues.on(0xFF1F242A));
    assertEquals(0xFF0E1114, CarValues.on(0xFFFDD663));
  }
}

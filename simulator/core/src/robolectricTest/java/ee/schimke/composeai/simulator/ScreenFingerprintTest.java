package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class ScreenFingerprintTest {

  private static Hierarchy.Node node(String cls, String id, String text, String... flags) {
    Hierarchy.Node n = new Hierarchy.Node();
    n.cls = cls;
    n.id = id;
    n.text = text;
    n.flags.addAll(Arrays.asList(flags));
    return n;
  }

  @Test
  public void emptyWindowsProduceEmptyFingerprint() {
    assertEquals("", ScreenFingerprint.of(Collections.emptyList()));
  }

  @Test
  public void masksTextAndBoundsAndAppIdPrefix() {
    Hierarchy.Node rootA = node("android.widget.LinearLayout", null, null);
    rootA.children.add(node("android.widget.TextView", "com.example.debug:id/title", "09:30"));
    rootA.children.add(
        node("android.widget.Button", "com.example.debug:id/save", "Save", "clickable", "focused"));

    Hierarchy.Node rootB = node("android.widget.LinearLayout", null, null);
    rootB.children.add(node("android.widget.TextView", "com.example:id/title", "10:45"));
    rootB.children.add(
        node("android.widget.Button", "com.example:id/save", "Submit", "clickable"));

    String fpA = ScreenFingerprint.of(Collections.singletonList(rootA));
    String fpB = ScreenFingerprint.of(Collections.singletonList(rootB));
    assertEquals(16, fpA.length());
    assertEquals(fpA, fpB);
  }

  @Test
  public void collapsesRepeatedIdenticalListItems() {
    Hierarchy.Node listA =
        node("androidx.recyclerview.widget.RecyclerView", null, null, "scrollable");
    for (int i = 0; i < 3; i++) {
      Hierarchy.Node row = node("android.widget.LinearLayout", null, null, "clickable");
      row.children.add(node("android.widget.TextView", null, "Item " + i));
      listA.children.add(row);
    }

    Hierarchy.Node listB =
        node("androidx.recyclerview.widget.RecyclerView", null, null, "scrollable");
    for (int i = 0; i < 12; i++) {
      Hierarchy.Node row = node("android.widget.LinearLayout", null, null, "clickable");
      row.children.add(node("android.widget.TextView", null, "Different " + i));
      listB.children.add(row);
    }

    assertEquals(
        ScreenFingerprint.of(Collections.singletonList(listA)),
        ScreenFingerprint.of(Collections.singletonList(listB)));
  }

  @Test
  public void differentStructureProducesDifferentFingerprint() {
    Hierarchy.Node screenA = node("android.widget.FrameLayout", null, null);
    screenA.children.add(
        node("android.widget.Button", "com.example:id/login", "Login", "clickable"));

    Hierarchy.Node screenB = node("android.widget.FrameLayout", null, null);
    screenB.children.add(
        node("android.widget.EditText", "com.example:id/search", "", "editable"));
    screenB.children.add(
        node("android.widget.Button", "com.example:id/checkout", "Checkout", "clickable"));

    String fpA = ScreenFingerprint.of(Collections.singletonList(screenA));
    String fpB = ScreenFingerprint.of(Collections.singletonList(screenB));
    assertTrue(fpA.matches("[0-9a-f]{16}"));
    assertNotEquals(fpA, fpB);
  }
}

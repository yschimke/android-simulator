package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/** The layout inspector's pick: which node a point on the device window lands on. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class HierarchyNodeAtTest {

  private static Hierarchy.Node node(
      String cls, int l, int t, int r, int b, Hierarchy.Node... kids) {
    Hierarchy.Node node = new Hierarchy.Node();
    node.cls = cls;
    node.bounds.set(l, t, r, b);
    node.children.addAll(List.of(kids));
    return node;
  }

  @Test
  public void picksTheDeepestNodeAndTheLaterOfOverlappingSiblings() {
    Hierarchy.Node button = node("Button", 10, 10, 50, 30);
    Hierarchy.Node under = node("Under", 0, 0, 100, 100);
    Hierarchy.Node over = node("Over", 40, 0, 100, 100, button);
    Hierarchy.Node root = node("Root", 0, 0, 200, 200, under, over);
    Hierarchy.Node dialog = node("Dialog", 150, 150, 200, 200);

    List<Hierarchy.Node> windows = List.of(root, node("Overlay", 0, 0, 0, 0), dialog);
    assertSame(dialog, Hierarchy.nodeAt(windows, 160, 160)); // the top-most window first
    assertSame(button, Hierarchy.nodeAt(windows, 45, 20)); // in Over, which is drawn last
    assertSame(over, Hierarchy.nodeAt(windows, 60, 50));
    assertSame(under, Hierarchy.nodeAt(windows, 20, 50));
    assertSame(root, Hierarchy.nodeAt(windows, 120, 20));
    assertNull(Hierarchy.nodeAt(windows, 250, 20));
    assertSame(root, Hierarchy.nodeAt(windows, 199, 0)); // right and bottom edges are outside
    assertNull(Hierarchy.nodeAt(windows, 200, 0));
  }
}

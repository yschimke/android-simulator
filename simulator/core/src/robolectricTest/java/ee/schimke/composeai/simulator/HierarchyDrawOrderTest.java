package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertSame;

import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Picking follows the order Android draws siblings in: custom order, then Z. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class HierarchyDrawOrderTest {

  private static Context context() {
    return RuntimeEnvironment.getApplication();
  }

  private static FrameLayout group(View... children) {
    FrameLayout group = new FrameLayout(context());
    for (View child : children) group.addView(child);
    return group;
  }

  @Test
  public void indexOrderWithoutZOrCustomOrder() {
    assertArrayEquals(
        new int[] {0, 1, 2},
        Hierarchy.drawRanks(group(new View(context()), new View(context()), new View(context()))));
  }

  @Test
  public void anElevatedChildIsDrawnOverLaterOnes() {
    View raised = new View(context());
    raised.setElevation(8);
    View lifted = new View(context());
    lifted.setTranslationZ(2);
    // raised (z 8) on top, then lifted (z 2), then the flat one, which keeps its place under them.
    assertArrayEquals(
        new int[] {2, 0, 1}, Hierarchy.drawRanks(group(raised, new View(context()), lifted)));
  }

  @Test
  public void aCustomChildDrawingOrderIsFollowed() {
    FrameLayout reversed =
        new FrameLayout(context()) {
          {
            setChildrenDrawingOrderEnabled(true);
          }

          @Override
          protected int getChildDrawingOrder(int childCount, int drawingPosition) {
            return childCount - 1 - drawingPosition;
          }
        };
    reversed.addView(new View(context()));
    reversed.addView(new View(context()));
    reversed.addView(new View(context()));
    assertArrayEquals(new int[] {2, 1, 0}, Hierarchy.drawRanks(reversed));
  }

  @Test
  public void nodeAtSearchesTheTopDrawnSiblingFirst() {
    Hierarchy.Node earlierButRaised = node(0, 0, 100, 100, 1);
    Hierarchy.Node later = node(0, 0, 100, 100, 0);
    Hierarchy.Node root = node(0, 0, 100, 100, 0);
    root.children.addAll(List.of(earlierButRaised, later));
    assertSame(earlierButRaised, Hierarchy.nodeAt(List.of(root), 50, 50));
  }

  private static Hierarchy.Node node(int l, int t, int r, int b, int rank) {
    Hierarchy.Node node = new Hierarchy.Node();
    node.bounds.set(l, t, r, b);
    node.drawRank = rank;
    return node;
  }
}

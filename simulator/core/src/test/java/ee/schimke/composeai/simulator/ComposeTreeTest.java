package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ComposeTreeTest {

  @Test
  public void namesACallFromItsSourceInformation() {
    assertArrayEquals(
        new String[] {"NiaApp", "NiaApp.kt", "5ik3pq"},
        ComposeTree.sourceCall("C(NiaApp)P(1,2)77@3456L9,80@3700L23:NiaApp.kt#5ik3pq"));
    // An inline call, and parameters whose types carry ':' and '#' of their own.
    assertArrayEquals(
        new String[] {"Text", "Text.kt", "uh7d8r"},
        ComposeTree.sourceCall(
            "CC(Text)P(14,9,0:c#ui.graphics.Color,2:c#ui.unit.TextUnit)121@5400L7:Text.kt#uh7d8r"));
    assertArrayEquals(
        new String[] {"remember", null, null}, ComposeTree.sourceCall("CC(remember)"));
  }

  @Test
  public void aLambdaIsNotACall() {
    assertNull(ComposeTree.sourceCall("C78@3456L9:NiaApp.kt#5ik3pq"));
    assertNull(ComposeTree.sourceCall("C:Scaffold.kt#jmzs0o"));
  }

  @Test
  public void readsWhatTheTracerIsTold() {
    assertArrayEquals(
        new String[] {"NiaApp", "NiaApp.kt", "com.example.ui", "77"},
        ComposeTree.traced("com.example.ui.NiaApp (NiaApp.kt:77)"));
    assertNull(
        ComposeTree.traced(
            "com.example.ComposableSingletons$NiaAppKt.lambda-1.<anonymous> (NiaApp.kt:80)"));
    assertNull(ComposeTree.traced(null));
  }

  @Test
  public void tellsALibraryFromTheApp() {
    assertTrue(ComposeTree.library("androidx.compose.material3"));
    assertTrue(ComposeTree.library("coil3.compose"));
    assertFalse(ComposeTree.library("com.google.samples.apps.nowinandroid"));
    assertFalse(ComposeTree.library("androidxyz"));
  }
}

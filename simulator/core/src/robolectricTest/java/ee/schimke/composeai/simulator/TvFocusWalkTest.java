package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.os.Bundle;
import android.os.Looper;
import android.view.Display;
import android.view.KeyEvent;
import android.widget.Button;
import android.widget.LinearLayout;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowViewRootImpl;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** On a TV the {@code focus} command walks with the remote's D-pad, as it has no Tab key. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = SimulatorShadowViewRootImpl.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TvFocusWalkTest {

  private final KeyboardFocus focus = new KeyboardFocus();
  private String previousFormFactor;

  @Before
  public void setUp() {
    previousFormFactor = System.getProperty(FormFactor.PROPERTY);
    System.setProperty(FormFactor.PROPERTY, "tv");
  }

  @After
  public void tearDown() {
    if (previousFormFactor == null) System.clearProperty(FormFactor.PROPERTY);
    else System.setProperty(FormFactor.PROPERTY, previousFormFactor);
  }

  /** Three rows of three buttons, "0,0" to "2,2" (row, column), that Tab can't move between. */
  public static class Grid extends Activity {
    /** The button that keeps the focus it gets, or null. */
    static String trap;

    String clicked;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
      super.onCreate(savedInstanceState);
      LinearLayout rows = new LinearLayout(this);
      rows.setOrientation(LinearLayout.VERTICAL);
      for (int row = 0; row < 3; row++) {
        LinearLayout columns = new LinearLayout(this);
        for (int column = 0; column < 3; column++) {
          Button button = new Button(this);
          String name = row + "," + column;
          button.setText(name);
          button.setOnClickListener(view -> clicked = name);
          button.setOnKeyListener(
              (view, keyCode, event) ->
                  name.equals(trap) && keyCode != KeyEvent.KEYCODE_DPAD_CENTER);
          columns.addView(button);
        }
        rows.addView(columns);
      }
      setContentView(rows);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
      return event.getKeyCode() == KeyEvent.KEYCODE_TAB || super.dispatchKeyEvent(event);
    }
  }

  /** A list of ten items that scrolls down in two views, each reused for the item after next. */
  public static class RecyclingList extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
      super.onCreate(savedInstanceState);
      LinearLayout list = new LinearLayout(this);
      list.setOrientation(LinearLayout.VERTICAL);
      Button[] views = {new Button(this), new Button(this)};
      for (int i = 0; i < 2; i++) {
        Button other = views[1 - i];
        views[i].setText("Item " + i);
        views[i].setAllCaps(false);
        views[i].setOnKeyListener(
            (view, keyCode, event) -> {
              int item = Integer.parseInt(((Button) view).getText().toString().substring(5));
              int next = item + (keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1);
              boolean vertical =
                  keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP;
              if (event.getAction() == KeyEvent.ACTION_DOWN && vertical && next >= 0 && next < 10) {
                other.setText("Item " + next);
                other.requestFocus();
              }
              return true;
            });
        list.addView(views[i]);
      }
      setContentView(list);
    }
  }

  @Test
  public void aListThatReusesItsViewsIsWalkedToItsEnd() throws Exception {
    Robolectric.buildActivity(RecyclingList.class).setup();
    shadowOf(Looper.getMainLooper()).idle();
    assertEquals(10, reached(command("{\"op\":\"audit\"}")).size());
    JSONObject moved = command("{\"op\":\"to\",\"label\":\"Item 7\"}");
    assertEquals("Item 7", moved.getJSONObject("focused").getString("text"));
  }

  private Grid launch(String trap) {
    Grid.trap = trap;
    Grid activity = Robolectric.buildActivity(Grid.class).setup().get();
    shadowOf(Looper.getMainLooper()).idle();
    return activity;
  }

  private JSONObject command(String json) throws JSONException {
    return focus.command(
        new JSONObject(json),
        Display.DEFAULT_DISPLAY,
        () -> shadowOf(Looper.getMainLooper()).idle(),
        () -> new Hierarchy().snapshot(Collections.emptySet(), Display.DEFAULT_DISPLAY));
  }

  @Test
  public void toGoesStraightToAControlOnTheScreenAndActivatePressesOk() throws Exception {
    Grid activity = launch(null);
    JSONObject moved = command("{\"op\":\"to\",\"label\":\"2,1\"}");
    assertEquals("2,1", moved.getJSONObject("focused").getString("text"));
    assertEquals(3, moved.getInt("steps"));
    assertEquals("DPAD_CENTER", command("{\"op\":\"activate\"}").getString("via"));
    assertEquals("2,1", activity.clicked);
  }

  @Test
  public void aControlThatIsNotThereIsUnreachable() throws Exception {
    launch(null);
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> command("{\"op\":\"to\",\"label\":\"9,9\"}"));
    assertTrue(e.getMessage(), e.getMessage().startsWith("\"9,9\" is unreachable by D-pad"));
  }

  @Test
  public void auditReachesEveryControl() throws Exception {
    launch(null);
    JSONObject audit = command("{\"op\":\"audit\"}");
    assertEquals(
        Set.of("0,0", "0,1", "0,2", "1,0", "1,1", "1,2", "2,0", "2,1", "2,2"), reached(audit));
    assertEquals(0, audit.getJSONArray("focusTraps").length());
  }

  @Test
  public void auditReportsAControlThatKeepsFocus() throws Exception {
    launch("0,1");
    JSONArray traps = command("{\"op\":\"audit\"}").getJSONArray("focusTraps");
    assertEquals(1, traps.length());
    assertEquals("0,1", traps.getJSONObject(0).getJSONObject("node").getString("text"));
  }

  private static Set<String> reached(JSONObject audit) throws JSONException {
    Set<String> names = new TreeSet<>();
    JSONArray nodes = audit.getJSONArray("nodes");
    for (int i = 0; i < nodes.length(); i++) names.add(nodes.getJSONObject(i).getString("text"));
    return names;
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.FindingScan.Hit;
import ee.schimke.composeai.simulator.FindingScan.Node;
import ee.schimke.composeai.simulator.FindingScan.Screen;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Test;

/** The rules that judge one screen, on hand-built trees. */
public class FindingScanTest {

  /** A 1080 x 2400 phone at 2.625x (411 x 914 dp). */
  private static Screen phone() {
    return new Screen(1080, 2400, 2.625f);
  }

  private static List<Hit> scan(Node window, Screen screen, String rule) {
    return FindingScan.scan(List.of(window), screen, rule::equals, null);
  }

  private static List<String> summaries(List<Hit> hits) {
    return hits.stream().map(h -> h.summary).collect(Collectors.toList());
  }

  @Test
  public void aSmallClickableIsUnder48dp() {
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(new Node("ImageButton", 100, 300, 153, 353).desc("Share").flag("clickable"))
            .add(new Node("Button", 100, 500, 400, 626).text("Order").flag("clickable"));
    List<Hit> hits = scan(root, phone(), "a11y.touch-target");
    assertEquals(List.of("\"Share\" is 20 dp x 20 dp, under 48 x 48 dp"), summaries(hits));
  }

  @Test
  public void aDisabledOrScrolledOffClickableIsLeftAlone() {
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(new Node("ImageButton", 100, 300, 153, 353).flag("clickable").flag("disabled"))
            // Cut by the bottom edge: a list row scrolling out of view.
            .add(new Node("Row", 0, 2390, 1080, 2400).text("Row 9").flag("clickable"));
    assertTrue(scan(root, phone(), "a11y.touch-target").isEmpty());
  }

  @Test
  public void aFullWidthClickableIsJudgedByTheHeightItHas() {
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            // Flush with both sides, wholly on screen: 24 dp tall is too short.
            .add(new Node("Row", 0, 300, 1080, 363).text("Wi-Fi").flag("clickable"))
            // Flush with the top, 20 dp of it showing: scrolling under the edge, its height
            // unknown.
            .add(new Node("Row", 0, 0, 1080, 53).text("Row 1").flag("clickable"));
    List<Hit> hits = scan(root, phone(), "a11y.touch-target");
    assertEquals(List.of("\"Wi-Fi\" is 411 dp x 24 dp, under 48 x 48 dp"), summaries(hits));
  }

  @Test
  public void aClickableWithNoLabelAnywhereInsideIsMissingOne() {
    Node labelledByChild =
        new Node("View", 0, 100, 500, 300)
            .flag("clickable")
            .add(new Node("Text", 10, 110, 490, 290).text("Pay"));
    Node unlabelled = new Node("ImageButton", 600, 100, 800, 300).flag("clickable");
    Node field = new Node("EditText", 0, 400, 1080, 600).flag("clickable").flag("editable");
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400).add(labelledByChild).add(unlabelled).add(field);
    List<Hit> hits = scan(root, phone(), "a11y.missing-label");
    assertEquals(1, hits.size());
    assertEquals("a clickable ImageButton has no text or content description", hits.get(0).summary);
  }

  @Test
  public void anUnlabelledSwitchIsNamedByItsTestTagAndTheFixIsSaid() {
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(new Node("Text", 40, 100, 300, 160).text("Wi-Fi"))
            .add(
                new Node("android.view.View", 400, 100, 560, 196)
                    .id("wifi")
                    .flag("clickable")
                    .flag("unchecked"));
    List<Hit> hits = scan(root, phone(), "a11y.missing-label");
    assertEquals(
        List.of(
            "a clickable View (wifi) has no text or content description: a toggle's label beside"
                + " it must be merged into it (toggleable on the row)"),
        summaries(hits));
    assertEquals("android.view.View|wifi", hits.get(0).subject);
  }

  @Test
  public void overlappingTextIsReportedButNestedTextIsNot() {
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(new Node("Text", 0, 100, 600, 200).text("Temperature"))
            .add(new Node("Text", 400, 120, 1000, 220).text("21 degrees"))
            .add(
                new Node("Button", 0, 500, 600, 700)
                    .text("Go")
                    .add(new Node("Text", 10, 510, 590, 690).text("Go now")));
    List<Hit> hits = scan(root, phone(), "text.overlap");
    assertEquals(List.of("\"Temperature\" and \"21 degrees\" overlap"), summaries(hits));
  }

  @Test
  public void overlappingViewsWhoseTextIsApartDoNotOverlap() {
    Node root =
        new Node("FrameLayout", 0, 0, 1080, 2400)
            // Both fill the screen; gravity draws one's text at the top, the other's at the bottom.
            .add(new Node("TextView", 0, 0, 1080, 2400).text("Top").textBox(0, 0, 200, 60))
            .add(new Node("TextView", 0, 0, 1080, 2400).text("Bottom").textBox(0, 2340, 300, 2400))
            // Two whose text does meet.
            .add(new Node("TextView", 0, 1000, 1080, 1100).text("Left").textBox(0, 1000, 600, 1060))
            .add(
                new Node("TextView", 0, 1000, 1080, 1100)
                    .text("Right")
                    .textBox(300, 1010, 900, 1070));
    assertEquals(
        List.of("\"Left\" and \"Right\" overlap"), summaries(scan(root, phone(), "text.overlap")));
  }

  @Test
  public void aWideLabelNearTheTopOfARoundScreenIsCutOff() {
    Screen watch = new Screen(454, 454, 2f);
    watch.round = true;
    Node root =
        new Node("DecorView", 0, 0, 454, 454)
            // Near the top, as wide as the middle of the screen: its ends are outside the circle.
            .add(new Node("Text", 30, 30, 424, 70).text("Notifications settings"))
            // In the middle, a pill button across most of the width: inside.
            .add(new Node("Button", 40, 200, 414, 260).text("Start").flag("clickable"))
            // Cut by the square's edge: scrolling, left alone.
            .add(new Node("Text", 30, 0, 424, 20).text("Scrolling past"));
    List<Hit> hits = scan(root, watch, "wear.round-clip");
    assertEquals(
        List.of("\"Notifications settings\" reaches outside the round screen and is cut off"),
        summaries(hits));
  }

  @Test
  public void textDrawnPastTheCircleOfAFullScreenTextViewIsCutOff() {
    Screen watch = new Screen(100, 100, 1f);
    watch.round = true;
    Node root = new Node("TextView", 0, 0, 100, 100).text("Tasks\nWater the plants");
    // Black, with a grey line of text across the bottom: its ends are outside the circle.
    int[] clipped = new int[100 * 100];
    Arrays.fill(clipped, 0xff000000);
    for (int y = 88; y < 94; y++) for (int x = 5; x < 95; x++) clipped[y * 100 + x] = 0xffaaaaaa;
    List<Hit> hits =
        FindingScan.scan(List.of(root), watch, "wear.round-clip"::equals, n -> clipped);
    assertEquals(1, hits.size());
    assertTrue(
        hits.get(0).summary, hits.get(0).summary.startsWith("text of \"Tasks...\" is drawn"));
    // The same line kept inside the circle is fine.
    int[] fits = new int[100 * 100];
    Arrays.fill(fits, 0xff000000);
    for (int y = 70; y < 76; y++) for (int x = 30; x < 70; x++) fits[y * 100 + x] = 0xffaaaaaa;
    assertTrue(
        FindingScan.scan(List.of(root), watch, "wear.round-clip"::equals, n -> fits).isEmpty());
  }

  @Test
  public void roundClipIsOnlyForRoundScreens() {
    Node root =
        new Node("DecorView", 0, 0, 454, 454).add(new Node("Text", 30, 30, 424, 70).text("Wide"));
    assertTrue(scan(root, new Screen(454, 454, 2f), "wear.round-clip").isEmpty());
  }

  @Test
  public void textUnderTheStatusOrNavigationBarIsHidden() {
    Screen screen = phone();
    screen.statusBar = 63;
    screen.navigationBar = 126;
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(new Node("Text", 40, 10, 600, 60).text("Inbox"))
            .add(new Node("Fab", 880, 2250, 1040, 2390).desc("Compose").flag("clickable"))
            .add(new Node("Text", 40, 63, 600, 160).text("Below the bar"))
            // Edge to edge, its text centred: its bounds meet both bars, its lines need not.
            .add(new Node("TextView", 0, 0, 1080, 2400).text("Welcome"));
    List<Hit> hits = scan(root, screen, "e2e.under-system-bar");
    assertEquals(
        List.of(
            "\"Inbox\" draws under the status bar", "\"Compose\" draws under the navigation bar"),
        summaries(hits));
  }

  @Test
  public void textOrAControlUnderTheCutoutIsReported() {
    Screen screen = phone();
    // A landscape notch at the left edge, where no bar covers it.
    screen.cutouts.add(new int[] {0, 414, 126, 666});
    Node root =
        new Node("DecorView", 0, 0, 2400, 1080)
            .add(new Node("Button", 20, 500, 300, 600).text("Menu").flag("clickable"))
            .add(new Node("Text", 126, 420, 600, 480).text("Beside it"))
            // Brushing the notch by a pixel is not under it.
            .add(new Node("Text", 0, 665, 600, 720).text("Grazing"))
            .add(new Node("Image", 0, 400, 300, 700));
    List<Hit> hits = scan(root, screen, "e2e.under-cutout");
    assertEquals(List.of("\"Menu\" is under the display cutout"), summaries(hits));
  }

  @Test
  public void aDialogIsJudgedByTheCutoutItReachesNotTheActivitys() {
    Screen screen = phone();
    // The activity reaches into the landscape notch; its dialog, kept clear of it, does not.
    screen.cutouts.add(new int[] {0, 414, 126, 666});
    screen.windowCutouts.put(1, List.of());
    Node activity =
        new Node("DecorView", 0, 0, 2400, 1080)
            .add(new Node("Button", 20, 420, 300, 480).text("Menu").flag("clickable"));
    Node dialog =
        new Node("DecorView", 0, 300, 2400, 780)
            .add(new Node("Button", 20, 600, 300, 660).text("Cancel").flag("clickable"));
    List<Hit> hits =
        FindingScan.scan(List.of(activity, dialog), screen, "e2e.under-cutout"::equals, null);
    assertEquals(List.of("\"Menu\" is under the display cutout"), summaries(hits));
  }

  @Test
  public void withoutACutoutNothingIsUnderOne() {
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(new Node("Text", 400, 0, 700, 100).text("Title"));
    assertTrue(scan(root, phone(), "e2e.under-cutout").isEmpty());
  }

  @Test
  public void theKeyboardCoveringTheFocusedFieldIsReported() {
    Screen screen = phone();
    screen.ime = 900;
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(
                new Node("EditText", 0, 2000, 1080, 2150)
                    .text("Message")
                    .flag("editable")
                    .flag("focused"));
    assertEquals(1, scan(root, screen, "e2e.ime-covers-field").size());
    screen.ime = 0;
    assertTrue(scan(root, screen, "e2e.ime-covers-field").isEmpty());
  }

  @Test
  public void aFullWidthButtonOnATabletIsStretched() {
    Screen tablet = new Screen(2560, 1600, 2f);
    Node root =
        new Node("DecorView", 0, 0, 2560, 1600)
            .add(
                new Node("android.widget.Button", 40, 1400, 2520, 1500)
                    .text("Continue")
                    .flag("clickable"))
            .add(
                new Node("android.widget.Button", 40, 1200, 400, 1300)
                    .text("Back")
                    .flag("clickable"));
    List<Hit> hits = scan(root, tablet, "adaptive.stretched");
    assertEquals(1, hits.size());
    assertTrue(
        hits.get(0).summary, hits.get(0).summary.startsWith("button \"Continue\" is 1240 dp"));
    // The same layout on a phone-sized window is fine.
    assertTrue(scan(root, new Screen(1080, 2400, 2.625f), "adaptive.stretched").isEmpty());
  }

  @Test
  public void contrastComesFromTheBackgroundAndTheTextColour() {
    int[] blackOnWhite = text(0xffffffff, 0xff000000);
    assertEquals(21.0, FindingScan.textContrast(blackOnWhite), 0.05);
    int[] greyOnWhite = text(0xffffffff, 0xffaaaaaa);
    assertEquals(2.32, FindingScan.textContrast(greyOnWhite), 0.05);
    int[] blank = new int[100];
    Arrays.fill(blank, 0xff123456);
    assertEquals(-1.0, FindingScan.textContrast(blank), 0.001);
    // A short word in a wide node: its pixels are a sliver of the area, and still judged.
    int[] wide = new int[20_000];
    Arrays.fill(wide, 0xffffffff);
    for (int i = 0; i < 150; i++) wide[i * 7] = 0xff000000;
    assertEquals(21.0, FindingScan.textContrast(wide), 0.05);
    // A button: its fill is the background, its label white, and its insets the window's grey.
    int[] button = new int[1000];
    Arrays.fill(button, 0xff6200ee);
    for (int b = 0; b < 200; b++) button[b] = 0xfffafafa;
    for (int b = 400; b < 430; b++) button[b] = 0xffffffff;
    assertTrue(FindingScan.textContrast(button) > 4.5);
  }

  @Test
  public void lowContrastTextIsReported() {
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(new Node("Text", 100, 100, 200, 140).text("Faint"))
            .add(new Node("Text", 100, 200, 200, 240).text("Bold"));
    FindingScan.Pixels pixels =
        n -> "Faint".equals(n.text) ? text(0xffffffff, 0xffbbbbbb) : text(0xffffffff, 0xff222222);
    List<Hit> hits = FindingScan.scan(List.of(root), phone(), "a11y.contrast"::equals, pixels);
    assertEquals(1, hits.size());
    assertTrue(
        hits.get(0).summary, hits.get(0).summary.startsWith("\"Faint\" has a contrast of 1.9"));
  }

  @Test
  public void aDialogIsJudgedButNotAsOverlappingWhatItCovers() {
    Node activity =
        new Node("DecorView", 0, 0, 1080, 2400)
            .add(new Node("Text", 100, 1000, 900, 1100).text("Faint behind the dialog"));
    Node dialog =
        new Node("DecorView", 90, 900, 990, 1300)
            .add(new Node("Text", 120, 1000, 960, 1100).text("Delete this note?"))
            .add(new Node("ImageButton", 120, 1150, 170, 1200).flag("clickable"));
    List<Node> windows = List.of(activity, dialog);
    // The dialog's own controls are judged, the dialog's text over the activity's is not an
    // overlap.
    List<Hit> hits =
        FindingScan.scan(
            windows, phone(), Set.of("text.overlap", "a11y.missing-label")::contains, null);
    assertEquals(
        List.of("a11y.missing-label"), hits.stream().map(h -> h.id).collect(Collectors.toList()));
    // Only the top window's pixels are judged: under it, the activity is dimmed.
    List<Hit> contrast =
        FindingScan.scan(
            windows, phone(), "a11y.contrast"::equals, n -> text(0xffffffff, 0xffeeeeee));
    assertEquals(
        List.of("Text|Delete this note?"),
        contrast.stream().map(h -> h.subject).collect(Collectors.toList()));
  }

  @Test
  public void onlyAKnownLargeTextSizeNeedsJust3To1() {
    // White on #888888 is 3.54:1: enough for large text, not for a button's 14 sp label.
    Screen screen = phone();
    float sp = screen.density;
    Node root =
        new Node("DecorView", 0, 0, 1080, 2400)
            // A 48 dp button: its height is its padding's, its label 14 sp.
            .add(new Node("Button", 100, 100, 600, 226).text("Save").textSize(14 * sp, false))
            .add(new Node("TextView", 100, 300, 900, 400).text("Welcome").textSize(24 * sp, false))
            .add(new Node("TextView", 100, 500, 900, 580).text("Step 2").textSize(19 * sp, true))
            // Compose's text: no size known, so 4.5:1.
            .add(new Node("View", 100, 700, 900, 800).text("Settings"));
    List<Hit> hits =
        FindingScan.scan(
            List.of(root), screen, "a11y.contrast"::equals, n -> text(0xff888888, 0xffffffff));
    assertEquals(
        List.of("Button|Save", "View|Settings"),
        hits.stream().map(h -> h.subject).collect(Collectors.toList()));
  }

  @Test
  public void anOutlinedButtonIsJudgedByItsLabelNotItsOutline() {
    Node button =
        new Node("Button", 100, 100, 600, 226)
            .text("Retry")
            .textSize(14 * phone().density, false)
            .textBox(280, 140, 420, 190);
    Node root = new Node("DecorView", 0, 0, 1080, 2400).add(button);
    // The whole button: a black outline that would read 21:1. Its text: grey on white, 2.32:1.
    FindingScan.Pixels pixels =
        n -> n.left == 100 ? text(0xffffffff, 0xff000000) : text(0xffffffff, 0xffaaaaaa);
    List<Hit> hits = FindingScan.scan(List.of(root), phone(), "a11y.contrast"::equals, pixels);
    assertEquals(1, hits.size());
    assertTrue(hits.get(0).summary, hits.get(0).summary.contains("2.3"));
  }

  /** 10 x 10 pixels of [background] with a 3-pixel-high bar of [foreground], as a line of text. */
  private static int[] text(int background, int foreground) {
    int[] pixels = new int[100];
    Arrays.fill(pixels, background);
    for (int i = 40; i < 70; i++) pixels[i] = foreground;
    return pixels;
  }
}

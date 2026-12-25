package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** {@link Handoffs} with a drawn share sheet: what it lists, and how each answer ends it. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class ShareSheetHandoffsTest {

  private Application app;
  private Navigator navigator;
  private Handoffs handoffs;
  private final List<JSONObject> events = new ArrayList<>();
  private final FakeSheet sheet = new FakeSheet();

  /** Records what it was asked to show, as the phone's {@code ShareSheet} would draw it. */
  private static final class FakeSheet implements Handoffs.Sheet {
    Handoffs.Share showing;
    int shown;

    @Override
    public void show(Handoffs.Share share) {
      showing = share;
      shown++;
    }

    @Override
    public Handoffs.Share showing() {
      return showing;
    }

    @Override
    public void closed(Handoffs.Share share) {
      if (share == showing) showing = null;
    }
  }

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    SystemApps.install(app);
    Protocol protocol = Protocol.create();
    protocol.addListener(events::add);
    navigator = new Navigator(app, protocol);
    handoffs = new Handoffs(app, protocol, navigator);
    handoffs.sheet(sheet);
  }

  private static Intent text(String text) {
    return new Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, text)
        .putExtra(Intent.EXTRA_TITLE, "A talk");
  }

  private void share(Intent intent) {
    app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    navigator.pump();
  }

  private List<JSONObject> events(String name) throws Exception {
    List<JSONObject> named = new ArrayList<>();
    for (JSONObject event : events) if (name.equals(event.getString("event"))) named.add(event);
    return named;
  }

  @Test
  public void aChooserOpensTheSheetWithMessagesAndEmail() throws Exception {
    share(Intent.createChooser(text("See you there\n\nhttps://example.com/s/1"), null));

    assertEquals(1, sheet.shown);
    Handoffs.Share share = sheet.showing;
    assertEquals("A talk", share.title);
    assertEquals("See you there\n\nhttps://example.com/s/1", share.text);
    List<String> labels = new ArrayList<>();
    for (Handoffs.Target t : share.targets) labels.add(t.label);
    assertEquals(List.of("Email", "Messages"), labels);
    assertTrue(share.targets.get(0).standIn);

    JSONObject handoff = events("handoff").get(0);
    assertTrue(handoff.getBoolean("sheet"));
    assertEquals(SystemApps.RESOLVER, handoff.getString("handler"));
    assertEquals(2, handoff.getJSONArray("targets").length());
    assertTrue(handoff.isNull("answer"));
  }

  @Test
  public void aBareSendIsTheSheetsToo() {
    share(text("hello"));

    assertEquals(1, sheet.shown);
    assertNull(sheet.showing.chooser);
  }

  @Test
  public void excludedComponentsAreLeftOut() {
    Intent chooser =
        Intent.createChooser(text("hello"), null)
            .putExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS,
                new ComponentName[] {
                  new ComponentName(
                      SystemApps.EMAIL, "com.android.email.activity.ComposeActivity")
                });
    share(chooser);

    assertEquals(1, sheet.showing.targets.size());
    assertEquals("Messages", sheet.showing.targets.get(0).label);
  }

  @Test
  public void copyPutsTheTextOnTheClipboard() throws Exception {
    share(Intent.createChooser(text("copied words"), null));

    JSONObject state = handoffs.command("share", new JSONObject().put("answer", "copy"));

    assertNull(sheet.showing);
    assertTrue(state.isNull("sheet"));
    ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
    assertEquals("copied words", clipboard.getPrimaryClip().getItemAt(0).getText().toString());
    JSONObject closed = events("share").get(0);
    assertEquals("copied", closed.getString("outcome"));
  }

  @Test
  public void copyOfSeveralFilesPutsTheFirstOnTheClipboard() throws Exception {
    ArrayList<Uri> photos = new ArrayList<>();
    photos.add(Uri.parse("content://ee.schimke.test.photos/1"));
    photos.add(Uri.parse("content://ee.schimke.test.photos/2"));
    share(
        Intent.createChooser(
            new Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType("image/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, photos),
            null));
    assertEquals(2, sheet.showing.fileCount());

    handoffs.command("share", new JSONObject().put("answer", "copy"));

    ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
    assertEquals(photos.get(0), clipboard.getPrimaryClip().getItemAt(0).getUri());
  }

  @Test
  public void pickingAStandInHandsOffToIt() throws Exception {
    share(Intent.createChooser(text("to a friend"), null));

    handoffs.command("share", new JSONObject().put("answer", "Messages"));

    JSONObject closed = events("share").get(0);
    assertEquals("chosen", closed.getString("outcome"));
    assertTrue(closed.getString("target").startsWith(SystemApps.MESSAGING + "/"));
    List<JSONObject> handoffs = events("handoff");
    assertEquals(2, handoffs.size());
    JSONObject picked = handoffs.get(1);
    assertEquals(SystemApps.MESSAGING, picked.getString("handler"));
    assertEquals("shareSheet", picked.getString("via"));
    assertEquals("to a friend", picked.getString("text"));
    assertEquals(Intent.ACTION_SEND, picked.getString("action"));
  }

  @Test
  public void dismissEndsItWithNothingMore() throws Exception {
    share(Intent.createChooser(text("never mind"), null));

    handoffs.command("share", new JSONObject().put("answer", "dismiss"));

    assertNull(sheet.showing);
    assertEquals("dismissed", events("share").get(0).getString("outcome"));
    assertEquals(1, events("handoff").size());
  }

  @Test
  public void anAnswerNeedsASheetAndAListedTarget() throws Exception {
    assertThrows(
        IllegalStateException.class,
        () -> handoffs.command("share", new JSONObject().put("answer", "dismiss")));
    share(Intent.createChooser(text("x"), null));
    assertThrows(
        IllegalArgumentException.class,
        () -> handoffs.command("share", new JSONObject().put("answer", "Nowhere")));
    assertNotNull(sheet.showing);
  }

  @Test
  public void theHandoffPolicyDrawsNothing() throws Exception {
    JSONObject state = handoffs.command("share", new JSONObject().put("policy", "handoff"));
    assertEquals("handoff", state.getString("policy"));

    share(Intent.createChooser(text("plain"), null));

    assertEquals(0, sheet.shown);
    JSONObject handoff = events("handoff").get(0);
    assertFalse(handoff.has("sheet"));
    assertEquals("plain", handoff.getString("text"));
  }
}

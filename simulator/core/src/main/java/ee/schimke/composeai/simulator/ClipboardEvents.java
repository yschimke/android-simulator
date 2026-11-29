package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;

/**
 * A {@code clipboard} event each time the app's primary clip changes, with its first item's text:
 * what a desktop shell ({@code android-simulator --desktop}) puts on the host's clipboard, as
 * copying in a desktop app does. Only text; a clip of a URI or an intent carries none.
 *
 * <p>The shell sets the device's clip with the {@code clipboard} command when its window gains
 * focus; that change comes back as an event too, which the shell recognises as its own.
 */
public final class ClipboardEvents {

  private ClipboardEvents() {}

  public static void attach(Application app, Protocol protocol) {
    ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
    if (clipboard == null) return;
    clipboard.addPrimaryClipChangedListener(
        () -> {
          ClipData clip = AppFocus.asSystem(clipboard::getPrimaryClip);
          CharSequence text =
              clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
          protocol.event(
              "clipboard",
              new Protocol.Json().put("text", text == null ? null : text.toString()).object());
        });
  }
}

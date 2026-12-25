package ee.schimke.composeai.simulator.apksim.play.gms;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import dev.apksim.plugin.ActivityResultHandler;
import java.util.HashMap;
import java.util.Map;

/** The activities of Play services that an app starts from a PendingIntent, each of which is what one answer needs. */
public final class Screens {
  /** What such an activity does once the app starts it. */
  public interface Screen {
    void show(Activity over, ActivityResultHandler.ResultCallback answer);
  }

  /** Our own, in the PendingIntents: an entry of WAITING. */
  private static final String CONTINUE = "ee.schimke.composeai.simulator.google.CONTINUE";
  private static final String TICKET = "ticket";

  private static final Map<Integer, Screen> WAITING = new HashMap<>();
  private static int tickets;

  private Screens() {}

  /** A PendingIntent that shows {@code screen} when the app starts it. */
  public static PendingIntent pending(Application app, Screen screen) {
    int ticket;
    synchronized (WAITING) {
      ticket = ++tickets;
      WAITING.put(ticket, screen);
    }
    return PendingIntent.getActivity(app, ticket,
        new Intent(CONTINUE).setPackage(GmsPackages.GMS).putExtra(TICKET, ticket), PendingIntent.FLAG_IMMUTABLE);
  }

  /** Shows the one that {@code intent} is of. False for another intent, or one from before a reset. */
  public static boolean start(Activity from, Intent intent, ActivityResultHandler.ResultCallback answer) {
    if (!CONTINUE.equals(intent.getAction()) || !GmsPackages.GMS.equals(intent.getPackage())) return false;
    Screen screen;
    synchronized (WAITING) {
      screen = WAITING.get(intent.getIntExtra(TICKET, 0));
    }
    if (screen == null) return false;
    screen.show(from, answer);
    return true;
  }

  public static void reset() {
    synchronized (WAITING) {
      WAITING.clear();
    }
  }
}

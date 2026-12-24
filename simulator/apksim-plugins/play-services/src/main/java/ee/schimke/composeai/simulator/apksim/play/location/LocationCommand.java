package ee.schimke.composeai.simulator.apksim.play.location;

import android.app.Application;
import android.location.Location;
import java.util.Arrays;
import java.util.Locale;

/** The {@code gms-location} control command: what the app asked of the location client, an activity and a geofence's crossing. */
final class LocationCommand {
  private static final String USAGE = "usage: gms-location | gms-location activity "
      + String.join("|", DetectedActivities.NAMES.keySet()) + "|auto [CONFIDENCE] | gms-location geofence ID enter|exit|dwell";

  private LocationCommand() {}

  static String run(Application app, String[] a) {
    if (a.length == 1) {
      Location last = FusedLocation.lastLocation(app);
      return "location=" + (last == null ? "none" : last.getLatitude() + "," + last.getLongitude()) + " updates=" + FusedLocation.UPDATES.size() + " " + FusedLocation.ACTIVITIES + " geofences="
          + FusedLocation.GEOFENCES;
    }
    String error;
    if (a[1].equals("activity") && (a.length == 3 || a.length == 4)) {
      error = activity(app, a[2].toLowerCase(Locale.ROOT), a.length == 4 ? a[3] : null);
    } else if (a[1].equals("geofence") && a.length >= 4) {
      // An id may have spaces.
      String id = String.join(" ", Arrays.copyOfRange(a, 2, a.length - 1));
      error = FusedLocation.GEOFENCES.cross(app, id, a[a.length - 1].toLowerCase(Locale.ROOT));
    } else {
      error = USAGE;
    }
    return error == null ? "ok" : error;
  }

  private static String activity(Application app, String name, String confidence) {
    if (name.equals("auto") && confidence == null) {
      FusedLocation.ACTIVITIES.set(app, null, 100);
      return null;
    }
    int percent;
    try {
      percent = confidence == null ? 100 : Integer.parseInt(confidence);
    } catch (NumberFormatException e) {
      return USAGE;
    }
    if (!DetectedActivities.NAMES.containsKey(name)) return USAGE;
    if (percent < 0 || percent > 100) return "error: the confidence is from 0 to 100";
    FusedLocation.ACTIVITIES.set(app, name, percent);
    return null;
  }
}

package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPendingIntent;

/**
 * This app's {@code PendingIntent}s as records the device's world holds ({@code
 * PendingIntentService} in {@code :simulator-world}), which outlive this process as a device's
 * {@code PendingIntentRecord}s outlive theirs ({@code docs/design/SIMULATOR_SYSUI_WORLD.md}).
 *
 * <p>The app records one when it hands it to the world (a notification's intents, {@link
 * WorldNotifications}), and cancels the record when it cancels the {@code PendingIntent}. When
 * anyone sends a record, the world asks the app to run it ({@code pendingIntentRun}): this process,
 * which sends its own {@code PendingIntent} if it still holds it, or a new process of the app, which
 * makes it again from the record. Either way it is sent as the app sends its own: the sender's
 * fill-in filled in unless it is immutable.
 */
public final class PendingIntentRecords {

  static final String RECORD = "pendingIntentRecord";
  static final String CANCEL = "pendingIntentCancel";
  static final String RUN = "pendingIntentRun";

  private static volatile Application app;

  /** The records of this process's PendingIntents, and the PendingIntents by record. */
  private static final Map<PendingIntent, Long> ids =
      Collections.synchronizedMap(new IdentityHashMap<>());

  private static final Map<Long, PendingIntent> byId = new ConcurrentHashMap<>();

  private PendingIntentRecords() {}

  /** Runs the world's sends of this app's records: on a device with a world ({@code --world}). */
  static void serve(Application application) {
    if (!WorldServices.enabled()) return;
    app = application;
    DeviceBus.on(RUN, (from, body, reply) -> run(from, body, reply));
  }

  /**
   * [pending], one of this app's own, as a {@code pendingIntentRecord} body: its kind, request
   * code, flags and intents in {@code android-values/1}. Read on the thread that holds it.
   */
  static JSONObject describe(PendingIntent pending) {
    ShadowPendingIntent shadow = Shadow.extract(pending);
    String kind =
        shadow.isActivity()
            ? "activity"
            : shadow.isBroadcast()
                ? "broadcast"
                : shadow.isForegroundService() ? "foregroundService" : "service";
    JSONArray intents = new JSONArray();
    Intent[] saved = shadow.getSavedIntents();
    if (saved != null) for (Intent intent : saved) intents.put(AndroidValues.intent(intent));
    return new Protocol.Json()
        .put("package", app != null ? app.getPackageName() : pending.getCreatorPackage())
        .put("kind", kind)
        .put("requestCode", shadow.getRequestCode())
        .put("flags", shadow.getFlags())
        .put("intents", intents)
        .object();
  }

  /**
   * Records [pending], whose description is [body] ({@link #describe}), with the world: the future
   * has its record's id.
   */
  static CompletableFuture<Long> record(PendingIntent pending, JSONObject body) {
    return DeviceBus.request(WorldServices.SYSTEM, RECORD, body, /* early= */ true)
        .thenApply(
            answer -> {
              String error = Protocol.string(answer, "busError");
              if (error != null) throw new IllegalStateException(error);
              long id = answer.optLong("id");
              ids.put(pending, id);
              byId.put(id, pending);
              return id;
            });
  }

  /**
   * Forgets this process's PendingIntents, as a new process of the app knows none: a record sent
   * now is made again from what the world holds. For tests.
   */
  static void forget() {
    ids.clear();
    byId.clear();
  }

  /** [pending] was cancelled here: its record is too, for every holder, as on a device. */
  public static void cancelled(PendingIntent pending) {
    Long id = ids.remove(pending);
    if (id == null) return;
    byId.remove(id);
    DeviceBus.request(
        WorldServices.SYSTEM, CANCEL, new Protocol.Json().put("id", id).object(), true);
  }

  /** The world sends one of this app's records: made again if it has to be, and sent. */
  private static void run(String from, JSONObject body, DeviceBus.Reply reply)
      throws JSONException {
    if (!WorldServices.SYSTEM.equals(from)) {
      reply.send(DeviceBus.error(from + " cannot run " + app.getPackageName() + "'s intents"));
      return;
    }
    JSONObject record = body.getJSONObject("record");
    long id = record.getLong("id");
    PendingIntent pending = byId.get(id);
    if (pending == null || ((ShadowPendingIntent) Shadow.extract(pending)).isCanceled()) {
      pending = remake(record);
      ids.put(pending, id);
      byId.put(id, pending);
    }
    JSONObject fillInJson = body.optJSONObject("fillIn");
    Intent fillIn = fillInJson == null ? null : AndroidValues.intent(fillInJson);
    int code = body.optInt("code");
    String permission = Protocol.string(body, "permission");
    ShadowPendingIntent shadow = Shadow.extract(pending);
    Navigator navigator = Navigator.current();
    JSONObject sent;
    if (shadow.isBroadcast() && permission != null) {
      Intent broadcast = new Intent(shadow.getSavedIntent());
      if (fillIn != null && !shadow.isImmutable()) broadcast.fillIn(fillIn, 0);
      app.sendBroadcast(broadcast, permission);
      sent = new Protocol.Json().put("kind", "broadcast").object();
    } else if (navigator != null) {
      sent = PendingIntents.send(pending, code, fillIn, navigator);
    } else {
      try {
        pending.send(app, code, fillIn);
      } catch (PendingIntent.CanceledException e) {
        reply.send(new Protocol.Json().put("canceled", true).object());
        return;
      }
      sent = new Protocol.Json().put("kind", record.getString("kind")).object();
    }
    Protocol.Json answer = new Protocol.Json();
    if (sent.has("kind")) answer.put("started", startedOf(sent.getString("kind")));
    reply.send(answer.object());
  }

  /** What [kind] of {@code PendingIntent} starts, as {@code notificationAct} answers it. */
  private static String startedOf(String kind) {
    return kind.equals("foregroundService") ? "service" : kind;
  }

  /**
   * The {@code PendingIntent} [record] describes, made again in this process as the app made it:
   * the same kind, request code and intents, as mutable as it was.
   */
  private static PendingIntent remake(JSONObject record) throws JSONException {
    JSONArray json = record.getJSONArray("intents");
    Intent[] intents = new Intent[json.length()];
    for (int i = 0; i < intents.length; i++) {
      intents[i] = AndroidValues.intent(json.getJSONObject(i));
    }
    int requestCode = record.optInt("requestCode");
    // The world consumed a one-shot record: this is its one send.
    int flags =
        record.optInt("flags") & (PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_MUTABLE);
    Intent last = intents[intents.length - 1];
    switch (record.getString("kind")) {
      case "activity":
        return intents.length > 1
            ? PendingIntent.getActivities(app, requestCode, intents, flags)
            : PendingIntent.getActivity(app, requestCode, last, flags);
      case "broadcast":
        return PendingIntent.getBroadcast(app, requestCode, last, flags);
      case "foregroundService":
        return PendingIntent.getForegroundService(app, requestCode, last, flags);
      default:
        return PendingIntent.getService(app, requestCode, last, flags);
    }
  }
}

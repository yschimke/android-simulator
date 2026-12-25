package ee.schimke.composeai.simulator.apksim.play.cast;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The player of a receiver app, by the messages of Cast's media namespace: what RemoteMediaClient sends and expects. It
 * plays in time, by the app's clock, and fetches nothing: what is loaded always plays, unless the command says not.
 */
final class CastPlayer {
  static final String NAMESPACE = "urn:x-cast:com.google.cast.media";
  /** For buffered media whose length the app does not say, which a real receiver finds out. */
  private static final double UNKNOWN_LENGTH = 600;
  private static final int LOADING_MS = 300;
  // Pause, seek, volume, mute, next and previous, shuffle, repeat all and one, tracks, playback rate.
  private static final int COMMANDS = 1 | 2 | 4 | 8 | 64 | 128 | 256 | 1024 | 2048 | 4096 | 8192;

  private static int sessions;

  private final CastReceiver receiver;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Runnable end = this::itemEnded;
  private final List<JSONObject> queue = new ArrayList<>();  // MediaQueueItems, each with an itemId
  private int items;  // the last id
  private int current;
  private int session;  // 0 for none
  private String state = "IDLE";
  private String idle;  // why, or null
  private double position;  // at since
  private long since;
  private double rate = 1;
  private double volume = 1;
  private boolean muted;
  private String repeat = "REPEAT_OFF";
  private boolean shuffled;
  private JSONArray tracks;
  private JSONObject textStyle;
  private JSONObject custom;
  private JSONObject queueData;
  private Load loading;
  private JSONObject last;  // what everyone was told

  private record Load(CastController by, int request, boolean play) {}

  /** What the client is told with INVALID_REQUEST. */
  private static final class Invalid extends Exception {
    Invalid(String reason) {
      super(reason);
    }
  }

  CastPlayer(CastReceiver receiver) {
    this.receiver = receiver;
  }

  void off() {
    main.removeCallbacksAndMessages(null);
    queue.clear();
    session = 0;
    loading = null;
    state = "IDLE";
    idle = null;
  }

  /** What the receiver says it does. */
  String says() {
    String title = title();
    if (session != 0 && title != null) return "Casting: " + title;
    return CastReceiver.DEFAULT_APP.equals(receiver.app()) ? "Default Media Receiver" : "Ready to cast";
  }

  private String title() {
    JSONObject media = media();
    JSONObject metadata = media == null ? null : media.optJSONObject("metadata");
    String title = metadata == null ? "" : metadata.optString("title");
    return title.isEmpty() ? null : title;
  }

  @Override
  public String toString() {
    if (session == 0) return idle == null ? "none" : "idle " + idle.toLowerCase(Locale.ROOT);
    double length = length();
    String at = String.format(Locale.ROOT, length > 0 ? "%s %.1f/%.1f" : "%s %.1f", state.toLowerCase(Locale.ROOT), now(), length);
    JSONObject media = media();
    return at + (queue.size() > 1 ? " item=" + (current + 1) + "/" + queue.size() : "") + (title() == null ? "" : " \"" + title() + "\"")
        + " " + media.optString("contentId", media.optString("contentUrl"));
  }

  // The item that plays.

  private JSONObject media() {
    return current < queue.size() ? queue.get(current).optJSONObject("media") : null;
  }

  /** In seconds, 0 for none: a live stream's. */
  private double length() {
    JSONObject media = media();
    return media == null ? 0 : Math.max(0, media.optDouble("duration", 0));
  }

  private boolean moves() {
    return state.equals("PLAYING");
  }

  private double now() {
    double at = moves() ? position + (SystemClock.elapsedRealtime() - since) / 1000.0 * rate : position;
    return length() > 0 ? Math.min(at, length()) : at;
  }

  private void at(double seconds, String then) {
    position = Math.max(0, length() > 0 ? Math.min(seconds, length()) : seconds);
    since = SystemClock.elapsedRealtime();
    state = then;
    main.removeCallbacks(end);
    if (moves() && length() > 0) main.postDelayed(end, (long) Math.ceil((length() - position) * 1000 / rate));
  }

  private void itemEnded() {
    int next = repeat.equals("REPEAT_SINGLE") ? current : current + 1;
    if (next == queue.size() && repeat.startsWith("REPEAT_ALL")) next = 0;
    if (next < queue.size()) {
      play(next, 0);
      status(null, 0);
    } else {
      stop("FINISHED");
    }
    changed();
  }

  /** What plays is another: the receiver app's status says so, and the route's description. */
  private void changed() {
    receiver.tell();
    Cast.changed();
  }

  private void play(int item, double from) {
    current = item;
    double start = queue.get(item).optDouble("startTime", 0);
    at(from > 0 ? from : start, queue.get(item).optBoolean("autoplay", true) ? "PLAYING" : "PAUSED");
  }

  /** Ends the media session, which everyone hears of. */
  private void stop(String why) {
    JSONObject last = media();
    main.removeCallbacksAndMessages(null);
    if (loading != null) answer(loading.by, "LOAD_CANCELLED", loading.request, null);
    loading = null;
    queue.clear();
    state = "IDLE";
    idle = why;
    position = 0;
    if (last == null) return;
    status(null, 0);
    session = 0;
  }

  // The messages.

  void receive(CastController from, String text) {
    int request = 0;
    try {
      JSONObject m = new JSONObject(text);
      request = m.optInt("requestId");
      handle(from, request, m);
      changed();
    } catch (JSONException e) {
      answer(from, "INVALID_REQUEST", request, "INVALID_PARAMS");
    } catch (Invalid e) {
      answer(from, "INVALID_REQUEST", request, e.getMessage());
    }
  }

  private void handle(CastController from, int request, JSONObject m) throws JSONException, Invalid {
    String type = m.getString("type");
    switch (type) {
      case "GET_STATUS" -> {
        status(from, request);
        return;
      }
      case "LOAD", "QUEUE_LOAD" -> {
        load(from, request, m);
        return;
      }
      default -> {}
    }
    if (session == 0 || m.optInt("mediaSessionId", session) != session) {
      answer(from, "INVALID_PLAYER_STATE", request, null);
      return;
    }
    switch (type) {
      case "PLAY" -> resume(true);
      case "PAUSE" -> resume(false);
      case "STOP" -> stop("CANCELLED");
      case "SEEK" -> {
        double to = m.has("relativeTime") ? now() + m.getDouble("relativeTime") : m.optDouble("currentTime", length());
        String then = m.optString("resumeState");
        at(to, then.equals("PLAYBACK_START") ? "PLAYING" : then.equals("PLAYBACK_PAUSE") ? "PAUSED" : state);
      }
      case "SET_VOLUME" -> {
        JSONObject v = m.getJSONObject("volume");
        volume = v.optDouble("level", volume);
        muted = v.optBoolean("muted", muted);
      }
      case "SET_PLAYBACK_RATE" -> {
        double at = now();
        double wanted = m.has("relativePlaybackRate") ? rate * m.getDouble("relativePlaybackRate") : m.getDouble("playbackRate");
        if (!(wanted > 0)) throw new Invalid("INVALID_PARAMS");
        rate = Math.max(0.5, Math.min(2, wanted));
        at(at, state);
      }
      case "EDIT_TRACKS_INFO" -> {
        if (m.has("activeTrackIds")) tracks = m.getJSONArray("activeTrackIds");
        if (m.has("textTrackStyle")) textStyle = m.getJSONObject("textTrackStyle");
      }
      case "SKIP_AD" -> {}
      case "QUEUE_UPDATE" -> update(m);
      case "QUEUE_INSERT" -> insert(m);
      case "QUEUE_REMOVE" -> remove(m);
      case "QUEUE_REORDER" -> reorder(m);
      case "QUEUE_GET_ITEM_IDS" -> {
        from.message(NAMESPACE, new JSONObject().put("type", "QUEUE_ITEM_IDS").put("requestId", request).put("itemIds", ids(queue)).toString());
        return;
      }
      case "QUEUE_GET_ITEMS", "QUEUE_GET_ITEM_RANGE" -> {
        from.message(NAMESPACE, new JSONObject().put("type", "QUEUE_ITEMS").put("requestId", request).put("items", new JSONArray(wanted(m))).toString());
        return;
      }
      default -> throw new Invalid("INVALID_COMMAND");
    }
    if (session != 0) {
      status(from, request);
    } else {
      from.message(NAMESPACE, last.put("requestId", request).toString());  // that it ended, not that there is none
    }
  }

  private void load(CastController from, int request, JSONObject m) throws JSONException, Invalid {
    JSONObject data = m.optJSONObject("queueData");
    JSONObject says = data == null ? m : data;
    List<JSONObject> given = objects(says.optJSONArray("items"));
    int start = says.optInt("startIndex", 0);
    if (given.isEmpty()) {
      JSONObject media = m.optJSONObject("media");
      if (media == null) throw new Invalid("INVALID_PARAMS");
      given.add(new JSONObject().put("media", media));
      start = 0;
    }
    if (start < 0 || start >= given.size()) throw new Invalid("INVALID_PARAMS");
    if (session != 0) stop("INTERRUPTED");
    if (Cast.loadFails()) {
      session = ++sessions;
      queue.add(item(given.get(start)));
      current = 0;
      idle = "ERROR";
      status(null, 0);
      off();
      idle = "ERROR";
      answer(from, "LOAD_FAILED", request, null);
      return;
    }
    session = ++sessions;
    for (JSONObject g : given) queue.add(item(g));
    current = start;
    idle = null;
    rate = Math.max(0.5, Math.min(2, m.optDouble("playbackRate", 1)));
    repeat = says.optString("repeatMode", "REPEAT_OFF");
    shuffled = says.optBoolean("shuffle", false);
    queueData = data == null ? null : without(data, "items");
    custom = m.optJSONObject("customData");
    tracks = m.has("activeTrackIds") ? m.optJSONArray("activeTrackIds") : queue.get(start).optJSONArray("activeTrackIds");
    textStyle = null;
    double from0 = m.optDouble("currentTime", says.optDouble("startTime", 0));
    at(from0 > 0 ? from0 : queue.get(start).optDouble("startTime", 0), "BUFFERING");
    loading = new Load(from, request, m.optBoolean("autoplay", queue.get(start).optBoolean("autoplay", true)));
    status(null, 0);
    main.postDelayed(this::loaded, LOADING_MS);
  }

  private void loaded() {
    Load l = loading;
    if (l == null) return;
    loading = null;
    at(position, l.play ? "PLAYING" : "PAUSED");
    status(l.by, l.request);
    changed();
  }

  /** Pauses or plays, also what is still loading. */
  private void resume(boolean play) {
    if (loading != null) {
      loading = new Load(loading.by, loading.request, play);
    } else {
      at(now(), play ? "PLAYING" : "PAUSED");
    }
  }

  /** A MediaQueueItem of the receiver's, with an id and a length. */
  private JSONObject item(JSONObject given) throws JSONException, Invalid {
    JSONObject item = new JSONObject(given.toString());
    JSONObject media = item.optJSONObject("media");
    if (media == null) throw new Invalid("INVALID_PARAMS");
    if (item.optInt("itemId") == 0) item.put("itemId", ++items);
    items = Math.max(items, item.getInt("itemId"));
    if (!media.optString("streamType").equals("LIVE") && !(media.optDouble("duration", 0) > 0)) media.put("duration", UNKNOWN_LENGTH);
    return item;
  }

  private int index(int id) {
    for (int i = 0; i < queue.size(); i++) {
      if (queue.get(i).optInt("itemId") == id) return i;
    }
    return -1;
  }

  /** The place for items to go before the one with id {@code before}, else at the end. */
  private int before(JSONObject m) {
    int i = index(m.optInt("insertBefore"));
    return i < 0 ? queue.size() : i;
  }

  private void update(JSONObject m) throws JSONException {
    JSONObject playing = queue.get(current);
    if (m.has("repeatMode")) repeat = m.getString("repeatMode");
    for (JSONObject changed : objects(m.optJSONArray("items"))) {
      int i = index(changed.optInt("itemId"));
      if (i < 0) continue;
      for (String key : keys(changed)) queue.get(i).put(key, changed.get(key));
    }
    if (m.has("shuffle")) {
      shuffled = m.getBoolean("shuffle");
      if (shuffled) {
        queue.remove(playing);
        java.util.Collections.shuffle(queue, new Random(1));  // the same every time
        queue.add(0, playing);
        current = 0;
        changed("UPDATE", queue, 0);
      }
    }
    int to = m.has("currentItemId") ? index(m.getInt("currentItemId")) : current;
    if (to < 0) to = current;
    if (m.has("jump")) {
      to += m.getInt("jump");
      if (repeat.startsWith("REPEAT_ALL")) to = Math.floorMod(to, queue.size());
      if (to >= queue.size()) {
        stop("FINISHED");
        return;
      }
      to = Math.max(0, to);
    }
    if (to != current || m.has("jump")) {
      play(to, m.optDouble("currentTime", 0));
    } else if (m.has("currentTime")) {
      at(m.getDouble("currentTime"), state);
    }
  }

  private void insert(JSONObject m) throws JSONException, Invalid {
    JSONObject playing = queue.get(current);
    List<JSONObject> added = new ArrayList<>();
    for (JSONObject g : objects(m.getJSONArray("items"))) added.add(item(without(g, "itemId")));
    queue.addAll(before(m), added);
    current = queue.indexOf(playing);
    changed("INSERT", added, m.optInt("insertBefore"));
    int to = m.has("currentItemIndex") ? queue.indexOf(added.get(Math.floorMod(m.getInt("currentItemIndex"), added.size()))) : index(m.optInt("currentItemId"));
    if (to >= 0 && to != current) play(to, m.optDouble("currentTime", 0));
  }

  private void remove(JSONObject m) throws JSONException {
    JSONObject playing = queue.get(current);
    List<JSONObject> gone = wanted(m);
    int after = current;
    for (int i = 0; i < current; i++) {
      if (gone.contains(queue.get(i))) after--;
    }
    if (gone.size() == queue.size()) {
      stop("CANCELLED");
      return;
    }
    if (after == queue.size() - gone.size()) {  // the one that plays goes, and none is behind it
      stop("FINISHED");
      return;
    }
    queue.removeAll(gone);
    changed("REMOVE", gone, 0);
    if (gone.contains(playing)) {
      play(after, m.optDouble("currentTime", 0));
    } else {
      current = after;
    }
  }

  private void reorder(JSONObject m) throws JSONException {
    JSONObject playing = queue.get(current);
    List<JSONObject> moved = wanted(m);
    queue.removeAll(moved);
    queue.addAll(before(m), moved);
    current = queue.indexOf(playing);
    changed("UPDATE", queue, 0);
  }

  /** The items a message names, in its order. */
  private List<JSONObject> wanted(JSONObject m) throws JSONException {
    List<JSONObject> found = new ArrayList<>();
    if (m.has("itemId")) {
      int at = index(m.getInt("itemId"));
      int first = Math.max(0, at - m.optInt("prevCount"));
      for (int i = first; at >= 0 && i < Math.min(queue.size(), at + m.optInt("nextCount") + 1); i++) found.add(queue.get(i));
      return found;
    }
    JSONArray ids = m.getJSONArray("itemIds");
    Set<Integer> seen = new HashSet<>();
    for (int i = 0; i < ids.length(); i++) {
      int at = index(ids.getInt(i));
      if (at >= 0 && seen.add(at)) found.add(queue.get(at));
    }
    return found;
  }

  /** Tells every client that its list of the queue is out of date. */
  private void changed(String how, List<JSONObject> which, int before) throws JSONException {
    JSONObject m = new JSONObject().put("type", "QUEUE_CHANGE").put("requestId", 0).put("changeType", how).put("itemIds", ids(which));
    if (before != 0) m.put("insertBefore", before);
    receiver.say(NAMESPACE, m.toString());
  }

  /** What a hand on the TV's remote control does. False when nothing is loaded. */
  boolean remote(String what, double seconds) {
    if (session == 0) return false;
    switch (what) {
      case "play" -> resume(true);
      case "pause" -> resume(false);
      case "seek", "seek _" -> at(seconds, state);
      case "next" -> {
        if (current + 1 < queue.size()) play(current + 1, 0);
        else itemEnded();
      }
      case "stop" -> stop("CANCELLED");
      case "error" -> stop("ERROR");
      default -> throw new IllegalArgumentException(what);
    }
    if (session != 0) status(null, 0);
    changed();
    return true;
  }

  // What it tells.

  private void answer(CastController to, String type, int request, String reason) {
    try {
      JSONObject m = new JSONObject().put("type", type).put("requestId", request);
      if (reason != null) m.put("reason", reason);
      to.message(NAMESPACE, m.toString());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The status, to everyone; {@code asked}, null for nobody, gets it as the answer to its request. */
  private void status(CastController asked, int request) {
    try {
      JSONArray all = new JSONArray();
      if (session != 0) all.put(status());
      JSONObject m = new JSONObject().put("type", "MEDIA_STATUS").put("status", all);
      if (asked == null) {
        last = m.put("requestId", 0);
        receiver.say(NAMESPACE, m.toString());
      } else {
        asked.message(NAMESPACE, m.put("requestId", request).toString());
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private JSONObject status() throws JSONException {
    JSONObject s = new JSONObject().put("mediaSessionId", session).put("playbackRate", rate).put("playerState", state)
        .put("currentTime", now()).put("supportedMediaCommands", COMMANDS)
        .put("volume", new JSONObject().put("level", volume).put("muted", muted)).put("repeatMode", repeat);
    if (idle != null) s.put("idleReason", idle);
    if (tracks != null) s.put("activeTrackIds", tracks);
    if (custom != null) s.put("customData", custom);
    if (queue.isEmpty()) return s;
    JSONObject item = queue.get(current);
    JSONObject media = new JSONObject(item.getJSONObject("media").toString());
    if (textStyle != null) media.put("textTrackStyle", textStyle);
    s.put("media", media).put("currentItemId", item.getInt("itemId")).put("items", new JSONArray(queue));
    JSONObject data = queueData == null ? new JSONObject() : new JSONObject(queueData.toString());
    return s.put("queueData", data.put("repeatMode", repeat).put("shuffle", shuffled).put("startIndex", current));
  }

  private static JSONArray ids(List<JSONObject> of) {
    JSONArray ids = new JSONArray();
    for (JSONObject item : of) ids.put(item.optInt("itemId"));
    return ids;
  }

  private static List<JSONObject> objects(JSONArray of) throws JSONException {
    List<JSONObject> all = new ArrayList<>();
    for (int i = 0; of != null && i < of.length(); i++) all.add(of.getJSONObject(i));
    return all;
  }

  private static JSONObject without(JSONObject from, String key) throws JSONException {
    JSONObject copy = new JSONObject(from.toString());
    copy.remove(key);
    return copy;
  }

  private static List<String> keys(JSONObject of) {
    List<String> keys = new ArrayList<>();
    of.keys().forEachRemaining(keys::add);
    return keys;
  }
}

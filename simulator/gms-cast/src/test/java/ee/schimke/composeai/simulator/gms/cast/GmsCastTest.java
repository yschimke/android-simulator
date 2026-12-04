package ee.schimke.composeai.simulator.gms.cast;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.android.gms.cast.CastDevice;
import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaMetadata;
import com.google.android.gms.cast.MediaSeekOptions;
import com.google.android.gms.cast.framework.CastContext;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.CastStateListener;
import com.google.android.gms.cast.framework.SessionManager;
import com.google.android.gms.cast.framework.SessionManagerListener;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.tasks.Task;
import ee.schimke.composeai.simulator.PlayServices;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GmsCastTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private GmsCast cast;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    cast = GmsCast.installForTest(queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    GmsCast.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void defaultReceiverAndSharedInstanceHonorPlayServicesState() throws Exception {
    assertEquals(GmsCast.CAST_STATE_NOT_CONNECTED, cast.getCastState());
    assertEquals(1, cast.devicesSnapshot().size());
    assertEquals("Living Room TV", cast.devicesSnapshot().get(0).friendlyName());

    Object ctx = cast.getSharedInstance(loader);
    assertTrue(ctx instanceof CastContext);
    assertTrue(PlayServices.isSimulatedApi(ctx));

    Object sm = cast.getSessionManager(loader);
    assertTrue(sm instanceof SessionManager);
    assertTrue(PlayServices.isSimulatedApi(sm));

    Task<?> asyncOk = (Task<?>) cast.getSharedInstanceAsync(loader);
    assertFalse(asyncOk.isComplete());
    drain();
    assertTrue(asyncOk.isSuccessful());
    assertTrue(asyncOk.getResult() instanceof CastContext);

    PlayServices.set(PlayServices.State.NONE);
    Task<?> asyncFail = (Task<?>) cast.getSharedInstanceAsync(loader);
    drain();
    assertFalse(asyncFail.isSuccessful());
    assertTrue(asyncFail.getException() instanceof ApiException);
  }

  @Test
  public void deviceDiscoveryTransitionsCastStateAndNotifiesListeners() throws Exception {
    List<Integer> states = new ArrayList<>();
    CastStateListener listener = states::add;
    cast.addCastStateListener(listener);

    cast.command(new JSONObject().put("action", "clearDevices"));
    drain();
    assertEquals(GmsCast.CAST_STATE_NO_DEVICES_AVAILABLE, cast.getCastState());
    assertTrue(cast.devicesSnapshot().isEmpty());
    assertEquals(Arrays.asList(GmsCast.CAST_STATE_NO_DEVICES_AVAILABLE), states);

    cast.command(
        new JSONObject()
            .put("action", "addDevice")
            .put("name", "Bedroom Speaker")
            .put("model", "Nest Audio"));
    drain();
    assertEquals(GmsCast.CAST_STATE_NOT_CONNECTED, cast.getCastState());
    assertEquals(1, cast.devicesSnapshot().size());
    assertEquals("Bedroom Speaker", cast.devicesSnapshot().get(0).friendlyName());
    assertEquals("Nest Audio", cast.devicesSnapshot().get(0).modelName());
    assertEquals(
        Arrays.asList(GmsCast.CAST_STATE_NO_DEVICES_AVAILABLE, GmsCast.CAST_STATE_NOT_CONNECTED),
        states);

    cast.command(new JSONObject().put("action", "removeDevice").put("name", "Bedroom Speaker"));
    drain();
    assertEquals(GmsCast.CAST_STATE_NO_DEVICES_AVAILABLE, cast.getCastState());

    cast.removeCastStateListener(listener);
    cast.command(new JSONObject().put("action", "clear"));
    drain();
    assertEquals(GmsCast.CAST_STATE_NOT_CONNECTED, cast.getCastState());
    assertEquals(1, cast.devicesSnapshot().size());
    assertEquals("Living Room TV", cast.devicesSnapshot().get(0).friendlyName());
    // Listener was removed before clear, so no extra notification.
    assertEquals(3, states.size());
  }

  @Test
  public void sessionLifecycleFiresAllCallbacksAndExposesDeviceAndVolume() throws Exception {
    List<Integer> castStates = new ArrayList<>();
    List<String> events = new ArrayList<>();

    cast.addCastStateListener((CastStateListener) castStates::add);
    SessionManagerListener<CastSession> sessionListener =
        new SessionManagerListener<CastSession>() {
          @Override
          public void onSessionStarting(CastSession session) {
            events.add("starting:" + (session != null));
          }

          @Override
          public void onSessionStarted(CastSession session, String sessionId) {
            events.add("started:" + sessionId);
          }

          @Override
          public void onSessionStartFailed(CastSession session, int error) {
            events.add("startFailed:" + error);
          }

          @Override
          public void onSessionEnding(CastSession session) {
            events.add("ending");
          }

          @Override
          public void onSessionEnded(CastSession session, int error) {
            events.add("ended:" + error);
          }

          @Override
          public void onSessionResuming(CastSession session, String sessionId) {
            events.add("resuming:" + sessionId);
          }

          @Override
          public void onSessionResumed(CastSession session, boolean wasSuspended) {
            events.add("resumed:" + wasSuspended);
          }

          @Override
          public void onSessionResumeFailed(CastSession session, int error) {
            events.add("resumeFailed:" + error);
          }

          @Override
          public void onSessionSuspended(CastSession session, int reason) {
            events.add("suspended:" + reason);
          }
        };
    cast.addSessionManagerListener(sessionListener, CastSession.class);

    assertNull(cast.getCurrentCastSession());
    assertNull(cast.getRemoteMediaClient(loader));

    cast.connect("Living Room TV", loader);
    drain();

    assertEquals(GmsCast.CAST_STATE_CONNECTED, cast.getCastState());
    assertTrue(cast.isConnected());
    assertNotNull(cast.getCurrentCastSession());
    assertTrue(cast.getCurrentCastSession() instanceof CastSession);
    String sid = cast.getSessionId();
    assertNotNull(sid);

    Object deviceObj = cast.getActiveCastDevice(loader);
    assertTrue(deviceObj instanceof CastDevice);
    assertEquals("Living Room TV", cast.deviceFor(deviceObj).friendlyName());
    assertEquals(GmsCast.DEFAULT_DEVICE_ID, cast.deviceFor(deviceObj).deviceId());
    assertEquals(GmsCast.DEFAULT_MODEL_NAME, cast.deviceFor(deviceObj).modelName());

    // Volume & mute clamping and commands
    cast.command(new JSONObject().put("action", "volume").put("volume", 1.5));
    assertEquals(1.0, cast.getVolume(), 0.0001);
    cast.command(new JSONObject().put("action", "volume").put("volume", 0.35));
    assertEquals(0.35, cast.getVolume(), 0.0001);
    cast.command(new JSONObject().put("action", "mute").put("mute", true));
    assertTrue(cast.isMute());

    // Suspend & resume
    cast.command(new JSONObject().put("action", "suspend").put("reason", 2));
    drain();
    assertTrue(cast.isSuspended());

    cast.command(new JSONObject().put("action", "resume"));
    drain();
    assertFalse(cast.isSuspended());

    // Disconnect
    cast.command(new JSONObject().put("action", "disconnect"));
    drain();
    assertFalse(cast.isConnected());
    assertNull(cast.getCurrentCastSession());
    assertEquals(GmsCast.CAST_STATE_NOT_CONNECTED, cast.getCastState());

    assertEquals(
        Arrays.asList(
            GmsCast.CAST_STATE_CONNECTING,
            GmsCast.CAST_STATE_CONNECTED,
            GmsCast.CAST_STATE_NOT_CONNECTED),
        castStates);
    assertEquals(
        Arrays.asList(
            "starting:true",
            "started:" + sid,
            "suspended:2",
            "resumed:true",
            "ending",
            "ended:0"),
        events);
  }

  @Test
  public void remoteMediaClientPlaybackControlsAndCallbacks() throws Exception {
    cast.connect("", loader);
    drain();

    Object rmc = cast.getRemoteMediaClient(loader);
    assertTrue(rmc instanceof RemoteMediaClient);

    List<String> cbEvents = new ArrayList<>();
    RemoteMediaClient.Callback cb =
        new RemoteMediaClient.Callback() {
          @Override
          public void onStatusUpdated() {
            cbEvents.add("status:" + cast.getPlayerState() + "@" + cast.getApproximateStreamPosition());
          }

          @Override
          public void onMetadataUpdated() {
            cbEvents.add("metadata");
          }
        };
    cast.registerMediaCallback(cb);

    List<String> progressEvents = new ArrayList<>();
    RemoteMediaClient.ProgressListener pl = (pos, dur) -> progressEvents.add(pos + "/" + dur);
    assertTrue(cast.addProgressListener(pl));

    MediaMetadata md = new MediaMetadata();
    md.putString(MediaMetadata.KEY_TITLE, "Big Buck Bunny");
    MediaInfo info = new MediaInfo("https://example.com/bbb.mp4", 600_000L, md);
    MediaLoadRequestData req = new MediaLoadRequestData(info, true, 15_000L);

    cast.loadMediaRequest(req, loader);
    drain();

    assertTrue(cast.isPlaying());
    assertFalse(cast.isPaused());
    assertEquals(GmsCast.PLAYER_STATE_PLAYING, cast.getPlayerState());
    assertEquals(15_000L, cast.getApproximateStreamPosition());
    assertEquals(600_000L, cast.getStreamDuration());
    assertEquals(info, cast.getMediaInfo());

    JSONObject state = cast.command(new JSONObject().put("action", "state"));
    assertEquals("PLAYING", state.getString("playerStateName"));
    assertEquals("Big Buck Bunny", state.getString("mediaTitle"));
    assertEquals("https://example.com/bbb.mp4", state.getString("contentId"));

    // Pause via command
    cast.command(new JSONObject().put("action", "pause"));
    drain();
    assertTrue(cast.isPaused());
    assertFalse(cast.isPlaying());

    // Seek via MediaSeekOptions with RESUME_STATE_PLAY
    cast.seekMediaWithOptions(
        new MediaSeekOptions(120_000L, MediaSeekOptions.RESUME_STATE_PLAY), loader);
    drain();
    assertTrue(cast.isPlaying());
    assertEquals(120_000L, cast.getApproximateStreamPosition());

    // Seek via command (clamped to duration)
    cast.command(new JSONObject().put("action", "seek").put("positionMs", 999_999L));
    drain();
    assertEquals(600_000L, cast.getApproximateStreamPosition());

    // Stop via command
    cast.command(new JSONObject().put("action", "stop"));
    drain();
    assertEquals(GmsCast.PLAYER_STATE_IDLE, cast.getPlayerState());
    assertEquals(0L, cast.getApproximateStreamPosition());

    assertTrue(cbEvents.contains("metadata"));
    assertTrue(cbEvents.contains("status:2@15000"));
    assertTrue(cbEvents.contains("status:3@15000"));
    assertTrue(cbEvents.contains("status:2@120000"));
    assertTrue(cbEvents.contains("status:1@0"));
    assertEquals(
        Arrays.asList("15000/600000", "120000/600000", "600000/600000", "0/600000"),
        progressEvents);
  }

  @Test
  public void castControlCommandSupportsMultipleDevicesAndDescribe() throws Exception {
    cast.command(
        new JSONObject()
            .put("action", "addDevice")
            .put("deviceId", "kitchen-hub")
            .put("friendlyName", "Kitchen Display")
            .put("modelName", "Nest Hub"));
    JSONObject connected =
        cast.command(new JSONObject().put("action", "connect").put("device", "Kitchen Display"));
    drain();

    assertTrue(connected.getBoolean("connected"));
    assertEquals("CONNECTED", connected.getString("castStateName"));
    assertEquals("Kitchen Display", connected.getJSONObject("activeDevice").getString("friendlyName"));
    assertEquals("kitchen-hub", connected.getJSONObject("activeDevice").getString("deviceId"));

    JSONArray devices = connected.getJSONArray("devices");
    assertEquals(2, devices.length());

    // Removing the connected device disconnects cleanly and falls back to NOT_CONNECTED
    JSONObject afterRemove =
        cast.command(new JSONObject().put("action", "removeDevice").put("deviceId", "kitchen-hub"));
    drain();
    assertFalse(afterRemove.getBoolean("connected"));
    assertEquals("NOT_CONNECTED", afterRemove.getString("castStateName"));
    assertEquals(1, afterRemove.getJSONArray("devices").length());
  }

  @Test
  public void progressListenerFiresPeriodicallyWhilePlayingAndStopsOnPauseStopEndAndRemoval()
      throws Exception {
    FakeScheduler fakeScheduler = new FakeScheduler();
    GmsCast timedCast = GmsCast.installForTest(fakeScheduler);
    timedCast.connect("", loader);
    fakeScheduler.drainPosted();

    List<String> updates = new ArrayList<>();
    RemoteMediaClient.ProgressListener listener = (pos, dur) -> updates.add(pos + "/" + dur);

    assertFalse(timedCast.addProgressListener(listener, 0L));
    assertFalse(timedCast.addProgressListener(listener, -500L));
    assertTrue(timedCast.addProgressListener(listener, 500L));

    MediaInfo info = new MediaInfo("https://example.com/clip.mp4", 3_000L, new MediaMetadata());
    timedCast.loadMedia(info, true, 1_000L, loader);
    fakeScheduler.drainPosted();
    assertEquals(Arrays.asList("1000/3000"), updates);

    // Advance while playing: position advances and periodic callbacks fire at 500ms intervals.
    fakeScheduler.advanceBy(500L);
    assertEquals(Arrays.asList("1000/3000", "1500/3000"), updates);
    assertEquals(1_500L, timedCast.getApproximateStreamPosition());

    fakeScheduler.advanceBy(500L);
    assertEquals(Arrays.asList("1000/3000", "1500/3000", "2000/3000"), updates);
    assertEquals(2_000L, timedCast.getApproximateStreamPosition());

    // Pausing stops periodic updates and freezes position.
    timedCast.pauseMedia(loader);
    fakeScheduler.drainPosted();
    fakeScheduler.advanceBy(2_000L);
    assertEquals(3, updates.size());
    assertEquals(2_000L, timedCast.getApproximateStreamPosition());

    // Resuming restarts periodic updates until playback reaches the end of the stream.
    timedCast.playMedia(loader);
    fakeScheduler.drainPosted();
    fakeScheduler.advanceBy(500L);
    assertEquals(4, updates.size());
    assertEquals("2500/3000", updates.get(3));

    fakeScheduler.advanceBy(500L);
    fakeScheduler.drainPosted();
    assertEquals(5, updates.size());
    assertEquals("3000/3000", updates.get(4));
    assertEquals(GmsCast.PLAYER_STATE_IDLE, timedCast.getPlayerState());
    assertEquals(GmsCast.IDLE_REASON_FINISHED, timedCast.getIdleReason());

    // No further updates after playback ends.
    fakeScheduler.advanceBy(2_000L);
    assertEquals(5, updates.size());

    // Removing the listener stops further updates while playing.
    updates.clear();
    timedCast.loadMedia(info, true, 0L, loader);
    fakeScheduler.drainPosted();
    assertEquals(GmsCast.IDLE_REASON_NONE, timedCast.getIdleReason());
    fakeScheduler.advanceBy(500L);
    assertEquals(Arrays.asList("0/3000", "500/3000"), updates);

    timedCast.removeProgressListener(listener);
    fakeScheduler.advanceBy(1_500L);
    assertEquals(2, updates.size());

    // Stopping playback stops further updates for a newly registered listener.
    updates.clear();
    assertTrue(timedCast.addProgressListener(listener, 500L));
    timedCast.stopMedia(loader);
    fakeScheduler.drainPosted();
    assertEquals(Arrays.asList("0/3000"), updates);
    assertEquals(GmsCast.IDLE_REASON_CANCELED, timedCast.getIdleReason());
    fakeScheduler.advanceBy(2_000L);
    assertEquals(1, updates.size());
  }

  @Test
  public void errorCommandLeavesThePlayerIdleWithAnErrorUntilTheNextLoad() throws Exception {
    cast.connect("", loader);
    drain();
    List<String> calls = new ArrayList<>();
    cast.registerMediaCallback(
        new RemoteMediaClient.Callback() {
          @Override
          public void onStatusUpdated() {
            calls.add("status");
          }
        });
    MediaInfo info = new MediaInfo("https://example.com/clip.mp4", 3_000L, new MediaMetadata());
    cast.loadMedia(info, true, 0L, loader);
    drain();
    calls.clear();

    JSONObject state = cast.command(new JSONObject().put("action", "error"));
    drain();
    assertEquals("IDLE", state.getString("playerStateName"));
    assertEquals("ERROR", state.getString("idleReason"));
    assertEquals(GmsCast.IDLE_REASON_ERROR, cast.getIdleReason());
    assertEquals(Arrays.asList("status"), calls);

    cast.loadMedia(info, true, 0L, loader);
    drain();
    assertEquals(GmsCast.PLAYER_STATE_PLAYING, cast.getPlayerState());
    assertEquals(GmsCast.IDLE_REASON_NONE, cast.getIdleReason());
  }

  @Test
  public void loadingUnknownDurationMediaResetsPreviousDurationAndDoesNotClampSeek()
      throws Exception {
    cast.connect("", loader);
    drain();

    List<String> progressEvents = new ArrayList<>();
    RemoteMediaClient.ProgressListener pl = (pos, dur) -> progressEvents.add(pos + "/" + dur);
    assertTrue(cast.addProgressListener(pl, 1_000L));

    // Load a finite-duration item first.
    MediaInfo finite = new MediaInfo("https://example.com/finite.mp4", 60_000L, new MediaMetadata());
    cast.loadMedia(finite, true, 0L, loader);
    drain();
    assertEquals(60_000L, cast.getStreamDuration());

    // Seeking past the finite duration clamps to 60_000L.
    cast.seekMedia(120_000L, GmsCast.RESUME_STATE_UNCHANGED, loader);
    drain();
    assertEquals(60_000L, cast.getApproximateStreamPosition());

    // Load a live / unknown-duration item (-1L): previous duration must not remain stale.
    MediaInfo unknownNeg =
        new MediaInfo("https://example.com/live-neg.m3u8", -1L, new MediaMetadata());
    cast.loadMedia(unknownNeg, true, 0L, loader);
    drain();
    assertEquals(0L, cast.getStreamDuration());

    // Seeking past the old 60_000L duration must not be clamped.
    cast.seekMedia(120_000L, GmsCast.RESUME_STATE_UNCHANGED, loader);
    drain();
    assertEquals(120_000L, cast.getApproximateStreamPosition());

    // Load another finite item, then a 0-duration item.
    cast.loadMedia(
        new MediaInfo("https://example.com/short.mp4", 30_000L, new MediaMetadata()),
        true,
        0L,
        loader);
    drain();
    assertEquals(30_000L, cast.getStreamDuration());

    cast.loadMedia(
        new MediaInfo("https://example.com/live-zero.m3u8", 0L, new MediaMetadata()),
        true,
        90_000L,
        loader);
    drain();
    assertEquals(0L, cast.getStreamDuration());
    assertEquals(90_000L, cast.getApproximateStreamPosition());

    assertEquals(
        Arrays.asList(
            "0/60000", "60000/60000", "0/0", "120000/0", "0/30000", "90000/0"),
        progressEvents);
  }

  private static final class FakeScheduler implements GmsCast.Scheduler {
    private static final class ScheduledTask implements Comparable<ScheduledTask> {
      final long runAtMs;
      final long seq;
      final Runnable task;
      boolean cancelled;

      ScheduledTask(long runAtMs, long seq, Runnable task) {
        this.runAtMs = runAtMs;
        this.seq = seq;
        this.task = task;
      }

      @Override
      public int compareTo(ScheduledTask other) {
        int cmp = Long.compare(this.runAtMs, other.runAtMs);
        return cmp != 0 ? cmp : Long.compare(this.seq, other.seq);
      }
    }

    private final Queue<Runnable> posted = new ArrayDeque<>();
    private final java.util.PriorityQueue<ScheduledTask> delayed = new java.util.PriorityQueue<>();
    private long nowMs = 0L;
    private long seq = 0L;

    @Override
    public void post(Runnable task) {
      posted.add(task);
    }

    @Override
    public GmsCast.Cancellable scheduleDelayed(Runnable task, long delayMs) {
      ScheduledTask entry = new ScheduledTask(nowMs + Math.max(0L, delayMs), ++seq, task);
      delayed.add(entry);
      return () -> entry.cancelled = true;
    }

    @Override
    public long nowMs() {
      return nowMs;
    }

    void drainPosted() {
      while (!posted.isEmpty()) {
        posted.poll().run();
      }
    }

    void advanceBy(long deltaMs) {
      long targetMs = nowMs + deltaMs;
      while (!delayed.isEmpty()) {
        ScheduledTask next = delayed.peek();
        if (next.cancelled) {
          delayed.poll();
          continue;
        }
        if (next.runAtMs > targetMs) {
          break;
        }
        delayed.poll();
        nowMs = next.runAtMs;
        next.task.run();
      }
      nowMs = targetMs;
    }
  }
}

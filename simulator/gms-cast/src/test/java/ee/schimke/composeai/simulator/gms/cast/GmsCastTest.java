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
}

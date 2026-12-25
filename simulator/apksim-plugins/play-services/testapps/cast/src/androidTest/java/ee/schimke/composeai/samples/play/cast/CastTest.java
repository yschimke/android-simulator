package ee.schimke.composeai.samples.play.cast;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import androidx.mediarouter.media.MediaRouter;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaQueueItem;
import com.google.android.gms.cast.MediaSeekOptions;
import com.google.android.gms.cast.MediaStatus;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.CastState;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class CastTest {
  private static final Instrumentation IN = InstrumentationRegistry.getInstrumentation();
  private MainActivity app;

  @Before
  public void launch() throws Exception {
    app = (MainActivity) IN.startActivitySync(
        new Intent(IN.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    until("a receiver", () -> app.cast.getCastState() == CastState.NOT_CONNECTED);
  }

  private void until(String what, BooleanSupplier so) throws Exception {
    CountDownLatch never = new CountDownLatch(1);
    boolean[] is = new boolean[1];
    for (int i = 0; i < 1500; i++) {
      IN.runOnMainSync(() -> is[0] = so.getAsBoolean());
      if (is[0]) return;
      never.await(10, TimeUnit.MILLISECONDS);
    }
    throw new AssertionError("no " + what + "; heard " + app.heard + "; " + cast(""));
  }

  private void heard(String what) throws Exception {
    until(what, () -> app.heard.contains(what));
  }

  private void on(Runnable action) {
    IN.runOnMainSync(action);
  }

  private static String cast(String command) throws Exception {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(IN.getUiAutomation().executeShellCommand(("apksim cast " + command).trim()))) {
      return new String(in.readAllBytes()).trim();
    }
  }

  private void start() throws Exception {
    assertEquals("ok", cast("connect"));
    heard("started true");
  }

  private CastSession session() {
    return app.cast.getSessionManager().getCurrentCastSession();
  }

  private MediaStatus status() {
    return app.player().getMediaStatus();
  }

  private void untilState(int state) throws Exception {
    until("player state " + state, () -> status() != null && status().getPlayerState() == state);
  }

  private void loadQueue(String... titles) throws Exception {
    MediaQueueItem[] items = new MediaQueueItem[titles.length];
    for (int i = 0; i < titles.length; i++) items[i] = MainActivity.item(titles[i], 60_000);
    on(() -> app.player().queueLoad(items, 0, MediaStatus.REPEAT_MODE_REPEAT_OFF, null));
    untilState(MediaStatus.PLAYER_STATE_PLAYING);
  }

  private String title() {
    MediaInfo m = app.player().getMediaInfo();
    return m == null ? null : m.getMetadata().getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE);
  }

  /** What the route list says of the receiver, and what the session knows of its app. */
  private String described() {
    return MediaRouter.getInstance(app).getSelectedRoute().getDescription() + " " + session().getApplicationStatus();
  }

  @Test
  public void routeStartsAndEndsTheSession() throws Exception {
    on(() -> {
      MediaRouter router = MediaRouter.getInstance(app);
      MediaRouter.RouteInfo tv = null;
      for (MediaRouter.RouteInfo r : router.getRoutes()) {
        if (r.matchesSelector(app.cast.getMergedSelector())) tv = r;
      }
      assertEquals("Living Room TV", tv.getName());
      assertEquals("Chromecast", tv.getDescription());
      tv.select();
    });
    heard("starting Living Room TV");
    heard("started true");
    heard("state " + CastState.CONNECTED);
    on(() -> {
      assertTrue(session().isConnected());
      assertNotNull(session().getSessionId());
      assertEquals("Default Media Receiver", session().getApplicationMetadata().getName());
      assertEquals(MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED, MediaRouter.getInstance(app).getSelectedRoute().getConnectionState());
      MediaRouter.getInstance(app).unselect(MediaRouter.UNSELECT_REASON_STOPPED);
    });
    heard("ended 0");
    on(() -> assertNull(session()));
    until("free receiver", () -> app.cast.getCastState() == CastState.NOT_CONNECTED);
  }

  @Test
  public void appEndsTheSession() throws Exception {
    start();
    on(() -> app.cast.getSessionManager().endCurrentSession(true));
    heard("ending");
    heard("ended 0");
    until("default route", () -> MediaRouter.getInstance(app).getSelectedRoute().isDefault());
    until("stopped receiver", () -> {
      try {
        return cast("").contains("session=none");
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    });
    app.heard.clear();
    start();  // and again
  }

  @Test
  public void refusedStart() throws Exception {
    cast("launch 2004");
    cast("connect");
    heard("start failed 2004");
    on(() -> assertNull(session()));
    until("default route", () -> MediaRouter.getInstance(app).getSelectedRoute().isDefault());
  }

  @Test
  public void receiverUnplugged() throws Exception {
    start();
    cast("remove Living Room TV");
    heard("ended 7");
    until("no receivers", () -> app.cast.getCastState() == CastState.NO_DEVICES_AVAILABLE);
    cast("add Kitchen");
    until("a receiver", () -> app.cast.getCastState() == CastState.NOT_CONNECTED);
    cast("connect Kitchen");
    heard("starting Kitchen");
  }

  @Test
  public void anotherReceiver() throws Exception {
    start();
    cast("add Kitchen");
    until("Kitchen", () -> {
      try {
        return cast("connect Kitchen").equals("ok");
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    });
    until("the change", () -> session() != null && session().isConnected() && session().getCastDevice().getFriendlyName().equals("Kitchen"));
    assertTrue("" + app.heard, app.heard.indexOf("ended 0") < app.heard.indexOf("starting Kitchen"));
  }

  @Test
  public void networkGoesAndComes() throws Exception {
    start();
    on(() -> app.load(MainActivity.movie("One", 60_000)));
    heard("load 0");
    cast("suspend");
    until("suspension", () -> app.heard.stream().anyMatch(h -> h.startsWith("suspended")));
    on(() -> assertFalse(session().isConnected()));
    cast("resume");
    heard("resumed true");
    untilState(MediaStatus.PLAYER_STATE_PLAYING);
  }

  @Test
  public void playsPausesAndSeeks() throws Exception {
    start();
    on(() -> app.load(MainActivity.movie("One", 60_000)));
    heard("load 0");
    untilState(MediaStatus.PLAYER_STATE_PLAYING);
    on(() -> assertEquals("One", title()));
    until("the title at the receiver", () -> described().contains("One"));
    until("progress", () -> app.player().getApproximateStreamPosition() > 200);
    on(() -> app.player().pause());
    untilState(MediaStatus.PLAYER_STATE_PAUSED);
    on(() -> app.player().seek(new MediaSeekOptions.Builder().setPosition(58_000).build()));
    until("the place", () -> app.player().getApproximateStreamPosition() == 58_000);
    on(() -> app.player().play());
    untilState(MediaStatus.PLAYER_STATE_IDLE);
    on(() -> assertEquals(MediaStatus.IDLE_REASON_FINISHED, app.player().getIdleReason()));
    until("no title at the receiver", () -> !described().contains("One"));
  }

  @Test
  public void loadsPausedAtAPlace() throws Exception {
    start();
    on(() -> app.player().load(new MediaLoadRequestData.Builder().setMediaInfo(MainActivity.movie("One", 0))
        .setAutoplay(false).setCurrentTime(5_000).setPlaybackRate(1.5).build()));
    untilState(MediaStatus.PLAYER_STATE_PAUSED);
    on(() -> {
      assertEquals(5_000, app.player().getApproximateStreamPosition());
      assertEquals(600_000, app.player().getStreamDuration());
      assertEquals(1.5, status().getPlaybackRate(), 0);
    });
  }

  @Test
  public void failedLoad() throws Exception {
    start();
    cast("load fail");
    on(() -> app.load(MainActivity.movie("One", 60_000)));
    heard("load 2100");
  }

  @Test
  public void queue() throws Exception {
    start();
    loadQueue("One", "Two");
    on(() -> assertEquals(2, status().getQueueItemCount()));
    on(() -> app.player().queueNext(null));
    until("the next", () -> "Two".equals(title()));
    on(() -> app.player().queueAppendItem(MainActivity.item("Three", 60_000), null));
    until("three", () -> status().getQueueItemCount() == 3);
    until("the list of ids", () -> app.player().getMediaQueue().getItemCount() == 3);
    on(() -> app.player().queueRemoveItem(app.player().getCurrentItem().getItemId(), null));
    until("the one after", () -> "Three".equals(title()) && status().getQueueItemCount() == 2);
    on(() -> app.player().queueSetRepeatMode(MediaStatus.REPEAT_MODE_REPEAT_ALL, null));
    until("repeat", () -> status().getQueueRepeatMode() == MediaStatus.REPEAT_MODE_REPEAT_ALL);
    on(() -> app.player().queueNext(null));
    until("the first", () -> "One".equals(title()));
    until("the list of ids", () -> app.player().getMediaQueue().getItemCount() == 2);
  }

  @Test
  public void waitsBeforeTheNextItem() throws Exception {
    start();
    MediaQueueItem[] items = {
      MainActivity.item("One", 60_000), new MediaQueueItem.Builder(MainActivity.movie("Two", 60_000)).setAutoplay(false).build()
    };
    on(() -> app.player().queueLoad(items, 0, MediaStatus.REPEAT_MODE_REPEAT_OFF, null));
    untilState(MediaStatus.PLAYER_STATE_PLAYING);
    on(() -> app.player().seek(new MediaSeekOptions.Builder().setPosition(59_500).build()));
    until("the next, paused", () -> "Two".equals(title()) && status().getPlayerState() == MediaStatus.PLAYER_STATE_PAUSED);
    on(() -> app.player().queueRemoveItem(app.player().getCurrentItem().getItemId(), null));
    untilState(MediaStatus.PLAYER_STATE_IDLE);
    assertTrue(cast(""), cast("").contains("media=idle finished"));
  }

  @Test
  public void stopsAndSaysWhy() throws Exception {
    start();
    loadQueue("One");
    on(() -> app.player().stop());
    untilState(MediaStatus.PLAYER_STATE_IDLE);
    on(() -> assertEquals(MediaStatus.IDLE_REASON_CANCELED, app.player().getIdleReason()));
    loadQueue("Two");
    cast("error");
    untilState(MediaStatus.PLAYER_STATE_IDLE);
    on(() -> assertEquals(MediaStatus.IDLE_REASON_ERROR, app.player().getIdleReason()));
  }

  @Test
  public void volumeAndMessages() throws Exception {
    start();
    cast("volume 80");
    until("the volume", () -> Math.abs(session().getVolume() - 0.8) < 0.001);
    on(() -> {
      try {
        session().setVolume(0.25);
        session().setMute(true);
      } catch (java.io.IOException e) {
        throw new AssertionError(e);
      }
    });
    until("mute", () -> session().isMute() && Math.abs(session().getVolume() - 0.25) < 0.001);
    until("message", () -> {
      try {
        return cast("message " + MainActivity.NAMESPACE + " hello there").equals("ok");
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    });
    heard("message hello there");
    int[] sent = {-1};
    on(() -> session().sendMessage(MainActivity.NAMESPACE, "{\"a\":1}").setResultCallback(s -> sent[0] = s.getStatusCode()));
    until("an answer", () -> sent[0] == 0);
    assertTrue(cast(""), cast("").endsWith("messages=[" + MainActivity.NAMESPACE + " {\"a\":1}]"));
    assertTrue(cast("volume 101").startsWith("usage"));
    assertEquals(List.of("ok"), List.of(cast("launch ok")));
  }
}

package ee.schimke.composeai.samples.play.cast;

import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.mediarouter.app.MediaRouteButton;
import com.google.android.gms.cast.CastDevice;
import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaMetadata;
import com.google.android.gms.cast.MediaQueueItem;
import com.google.android.gms.cast.MediaStatus;
import com.google.android.gms.cast.framework.CastButtonFactory;
import com.google.android.gms.cast.framework.CastContext;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.CastStateListener;
import com.google.android.gms.cast.framework.SessionManagerListener;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;
import java.util.ArrayList;
import java.util.List;

/** The usual Cast sender: a Cast button, a session listener and what the receiver plays. */
public final class MainActivity extends AppCompatActivity implements SessionManagerListener<CastSession>, CastStateListener {
  static final String NAMESPACE = "urn:x-cast:ee.schimke.composeai.samples.play.cast";

  /** What was heard, in order. */
  final List<String> heard = new ArrayList<>();
  CastContext cast;
  MediaRouteButton button;
  private TextView shown;
  private TextView playing;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final RemoteMediaClient.Callback media = new RemoteMediaClient.Callback() {
    @Override
    public void onStatusUpdated() {
      showMedia();
    }
  };

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    try {
      cast = CastContext.getSharedInstance(this);
    } catch (RuntimeException e) {  // no Play services
      TextView sorry = new TextView(this);
      sorry.setFitsSystemWindows(true);
      sorry.setText("no Cast here");
      setContentView(sorry);
      return;
    }
    LinearLayout all = new LinearLayout(this);
    all.setOrientation(LinearLayout.VERTICAL);
    all.setFitsSystemWindows(true);
    button = new MediaRouteButton(this);
    CastButtonFactory.setUpMediaRouteButton(this, button);
    all.addView(button);
    add(all, "Load", () -> load(movie("One", 60_000)));
    add(all, "Pause", () -> player().togglePlayback());
    add(all, "End session", () -> cast.getSessionManager().endCurrentSession(true));
    shown = new TextView(this);
    all.addView(shown);
    playing = new TextView(this);
    all.addView(playing);
    setContentView(all);
  }

  private void add(LinearLayout to, String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setOnClickListener(v -> action.run());
    to.addView(b);
  }

  @Override
  protected void onStart() {
    super.onStart();
    if (cast == null) return;
    cast.addCastStateListener(this);
    cast.getSessionManager().addSessionManagerListener(this, CastSession.class);
    tick();
  }

  @Override
  protected void onStop() {
    super.onStop();
    if (cast == null) return;
    main.removeCallbacksAndMessages(null);
    cast.removeCastStateListener(this);
    cast.getSessionManager().removeSessionManagerListener(this, CastSession.class);
  }

  private void tick() {
    showMedia();
    main.postDelayed(this::tick, 250);
  }

  RemoteMediaClient player() {
    CastSession s = cast.getSessionManager().getCurrentCastSession();
    return s == null ? null : s.getRemoteMediaClient();
  }

  static MediaInfo movie(String title, long length) {
    MediaMetadata about = new MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE);
    about.putString(MediaMetadata.KEY_TITLE, title);
    MediaInfo.Builder b = new MediaInfo.Builder("https://example.com/" + title + ".mp4")
        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED).setContentType("video/mp4").setMetadata(about);
    if (length > 0) b.setStreamDuration(length);
    return b.build();
  }

  static MediaQueueItem item(String title, long length) {
    return new MediaQueueItem.Builder(movie(title, length)).build();
  }

  void load(MediaInfo what) {
    player().load(new MediaLoadRequestData.Builder().setMediaInfo(what).build())
        .setResultCallback(r -> say("load " + r.getStatus().getStatusCode()));
  }

  void say(String what) {
    heard.add(what);
    shown.setText(String.join("\n", heard.subList(Math.max(0, heard.size() - 12), heard.size())));
  }

  private void showMedia() {
    RemoteMediaClient p = player();
    MediaStatus s = p == null ? null : p.getMediaStatus();
    if (s == null || s.getMediaInfo() == null) {
      playing.setText("nothing loaded");
      return;
    }
    String state = switch (s.getPlayerState()) {
      case MediaStatus.PLAYER_STATE_PLAYING -> "playing";
      case MediaStatus.PLAYER_STATE_PAUSED -> "paused";
      case MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> "loading";
      default -> "idle";
    };
    playing.setText(state + " " + s.getMediaInfo().getMetadata().getString(MediaMetadata.KEY_TITLE)
        + " " + p.getApproximateStreamPosition() / 1000 + "/" + p.getStreamDuration() / 1000);
  }

  @Override
  public void onCastStateChanged(int state) {
    say("state " + state);
  }

  private void begun(CastSession s) {
    s.getRemoteMediaClient().registerCallback(media);
    try {
      s.setMessageReceivedCallbacks(NAMESPACE, (CastDevice d, String namespace, String text) -> say("message " + text));
    } catch (java.io.IOException e) {
      say(e.toString());
    }
  }

  @Override
  public void onSessionStarting(CastSession s) {
    say("starting " + s.getCastDevice().getFriendlyName());
  }

  @Override
  public void onSessionStarted(CastSession s, String id) {
    begun(s);
    say("started " + s.isConnected());
  }

  @Override
  public void onSessionStartFailed(CastSession s, int error) {
    say("start failed " + error);
  }

  @Override
  public void onSessionEnding(CastSession s) {
    say("ending");
  }

  @Override
  public void onSessionEnded(CastSession s, int error) {
    say("ended " + error);
  }

  @Override
  public void onSessionResuming(CastSession s, String id) {
    say("resuming");
  }

  @Override
  public void onSessionResumed(CastSession s, boolean wasSuspended) {
    say("resumed " + wasSuspended);
  }

  @Override
  public void onSessionResumeFailed(CastSession s, int error) {
    say("resume failed " + error);
  }

  @Override
  public void onSessionSuspended(CastSession s, int reason) {
    say("suspended " + reason);
  }
}

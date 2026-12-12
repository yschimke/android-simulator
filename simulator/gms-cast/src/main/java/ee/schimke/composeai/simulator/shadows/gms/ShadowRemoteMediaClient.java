package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.cast.GmsCast;
import org.json.JSONObject;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.cast.framework.media.RemoteMediaClient} routing media
 * loading, playback controls, stream state, and callbacks to {@link GmsCast}.
 */
@Implements(className = ShadowRemoteMediaClient.REMOTE_MEDIA_CLIENT, isInAndroidSdk = false)
public class ShadowRemoteMediaClient {

  public static final String REMOTE_MEDIA_CLIENT =
      "com.google.android.gms.cast.framework.media.RemoteMediaClient";
  private static final String PENDING_RESULT = "com.google.android.gms.common.api.PendingResult";
  private static final String MEDIA_LOAD_REQUEST_DATA =
      "com.google.android.gms.cast.MediaLoadRequestData";
  private static final String MEDIA_INFO = "com.google.android.gms.cast.MediaInfo";
  private static final String MEDIA_LOAD_OPTIONS = "com.google.android.gms.cast.MediaLoadOptions";
  private static final String MEDIA_SEEK_OPTIONS = "com.google.android.gms.cast.MediaSeekOptions";
  private static final String CALLBACK =
      "com.google.android.gms.cast.framework.media.RemoteMediaClient$Callback";
  private static final String LISTENER =
      "com.google.android.gms.cast.framework.media.RemoteMediaClient$Listener";
  private static final String PROGRESS_LISTENER =
      "com.google.android.gms.cast.framework.media.RemoteMediaClient$ProgressListener";

  @RealObject private Object realClient;

  private ClassLoader loader() {
    return realClient != null
        ? realClient.getClass().getClassLoader()
        : ShadowRemoteMediaClient.class.getClassLoader();
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object load(
      @ClassName(MEDIA_LOAD_REQUEST_DATA) Object request) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().loadMediaRequest(request, loader());
  }

  @Implementation(methodName = "load")
  protected @ClassName(PENDING_RESULT) Object loadMediaInfo(
      @ClassName(MEDIA_INFO) Object mediaInfo) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().loadMedia(mediaInfo, true, 0L, loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object load(
      @ClassName(MEDIA_INFO) Object mediaInfo, boolean autoplay) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().loadMedia(mediaInfo, autoplay, 0L, loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object load(
      @ClassName(MEDIA_INFO) Object mediaInfo, boolean autoplay, long playPosition) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().loadMedia(mediaInfo, autoplay, playPosition, loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object load(
      @ClassName(MEDIA_INFO) Object mediaInfo, @ClassName(MEDIA_LOAD_OPTIONS) Object options) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().loadMediaWithOptions(mediaInfo, options, loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object play() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().playMedia(loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object play(JSONObject customData) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().playMedia(loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object pause() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().pauseMedia(loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object pause(JSONObject customData) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().pauseMedia(loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object stop() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().stopMedia(loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object stop(JSONObject customData) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().stopMedia(loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object seek(long position) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().seekMedia(position, GmsCast.RESUME_STATE_UNCHANGED, loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object seek(long position, int resumeState) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().seekMedia(position, resumeState, loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object seek(
      long position, int resumeState, JSONObject customData) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().seekMedia(position, resumeState, loader());
  }

  @Implementation
  protected @ClassName(PENDING_RESULT) Object seek(@ClassName(MEDIA_SEEK_OPTIONS) Object options) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().seekMediaWithOptions(options, loader());
  }

  @Implementation
  protected void togglePlayback() {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().togglePlayback(loader());
  }

  @Implementation
  protected long getApproximateStreamPosition() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getApproximateStreamPosition();
  }

  @Implementation
  protected long getStreamDuration() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getStreamDuration();
  }

  @Implementation
  protected boolean isPlaying() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().isPlaying();
  }

  @Implementation
  protected boolean isPaused() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().isPaused();
  }

  @Implementation
  protected boolean isBuffering() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().isBuffering();
  }

  @Implementation
  protected boolean hasMediaSession() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().hasMediaSession();
  }

  @Implementation
  protected int getPlayerState() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getPlayerState();
  }

  @Implementation
  protected int getIdleReason() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getIdleReason();
  }

  @Implementation
  protected @ClassName(MEDIA_INFO) Object getMediaInfo() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getMediaInfo();
  }

  @Implementation
  protected void registerCallback(@ClassName(CALLBACK) Object callback) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().registerMediaCallback(callback);
  }

  @Implementation
  protected void unregisterCallback(@ClassName(CALLBACK) Object callback) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().unregisterMediaCallback(callback);
  }

  @Implementation
  protected void addListener(@ClassName(LISTENER) Object listener) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().registerMediaCallback(listener);
  }

  @Implementation
  protected void removeListener(@ClassName(LISTENER) Object listener) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().unregisterMediaCallback(listener);
  }

  @Implementation
  protected boolean addProgressListener(
      @ClassName(PROGRESS_LISTENER) Object listener, long intervalMs) {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().addProgressListener(listener, intervalMs);
  }

  @Implementation
  protected void removeProgressListener(@ClassName(PROGRESS_LISTENER) Object listener) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().removeProgressListener(listener);
  }
}

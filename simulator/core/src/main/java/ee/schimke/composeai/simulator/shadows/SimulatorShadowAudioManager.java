package ee.schimke.composeai.simulator.shadows;

import android.app.Application;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.os.Build;
import ee.schimke.composeai.simulator.errors.ErrorReport;
import ee.schimke.composeai.simulator.media.HostAudio;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowAudioManager;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code AudioManager} shadow wired to {@link HostAudio}:
 *
 * <ul>
 *   <li>{@code STREAM_MUSIC} volume and mute changes immediately adjust {@link HostAudio}'s output
 *       gain and broadcast {@code android.media.VOLUME_CHANGED_ACTION}, so AndroidX {@code
 *       MediaRouter} and volume controllers (Horologist's {@code SystemAudioRepository}) stay in
 *       sync;
 *   <li>{@code isMusicActive()} reflects active {@link HostAudio} playback;
 *   <li>{@code isOffloadedPlaybackSupported} / {@code getPlaybackOffloadSupport} report no hardware
 *       offload so ExoPlayer / Media3 decodes compressed audio to PCM and plays through {@code
 *       AudioTrack}.
 *   <li>{@code getProperty} answers the output's sample rate and frames per buffer as a device's
 *       low-latency path does; the platform asks AudioSystem, which has no output here and leaves
 *       them null, and a native mixer that sizes its stream from them (Wwise) then opens none.
 * </ul>
 *
 * <p>Added to the shadow map by name by {@link SimulatorSandbox} unless {@code --audio none}.
 */
@Implements(AudioManager.class)
public class SimulatorShadowAudioManager extends ShadowAudioManager {

  /** Hidden platform broadcast that AndroidX MediaRouter and VolumeRepository listen to. */
  public static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
  public static final String EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";
  public static final String EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE";
  public static final String EXTRA_PREV_VOLUME_STREAM_VALUE =
      "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE";

  @RealObject private AudioManager realAudioManager;

  @Implementation
  @Override
  protected void setStreamVolume(int streamType, int index, int flags) {
    int prev = getStreamVolume(streamType);
    super.setStreamVolume(streamType, index, flags);
    int now = getStreamVolume(streamType);
    onStreamChanged(streamType, prev, now);
  }

  @Implementation
  @Override
  protected void adjustStreamVolume(int streamType, int direction, int flags) {
    int prev = getStreamVolume(streamType);
    super.adjustStreamVolume(streamType, direction, flags);
    int now = getStreamVolume(streamType);
    onStreamChanged(streamType, prev, now);
  }

  @Implementation
  protected void adjustVolume(int direction, int flags) {
    adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, flags);
  }

  @Implementation
  @Override
  public void setIsStreamMute(int streamType, boolean isMuted) {
    super.setIsStreamMute(streamType, isMuted);
    syncMusicGain();
  }

  @Implementation
  @Override
  protected boolean isMusicActive() {
    return HostAudio.get().isAnyPlaying() || super.isMusicActive();
  }

  @Implementation
  @Override
  protected int requestAudioFocus(
      AudioManager.OnAudioFocusChangeListener l, int streamType, int durationHint) {
    if (denyBackgroundAudioFocus(streamType == AudioManager.STREAM_ALARM)) {
      return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
    }
    return super.requestAudioFocus(l, streamType, durationHint);
  }

  @Implementation(minSdk = Build.VERSION_CODES.O)
  @Override
  protected int requestAudioFocus(android.media.AudioFocusRequest audioFocusRequest) {
    boolean isAlarm =
        audioFocusRequest != null
            && audioFocusRequest.getAudioAttributes() != null
            && audioFocusRequest.getAudioAttributes().getUsage() == AudioAttributes.USAGE_ALARM;
    if (denyBackgroundAudioFocus(isAlarm)) {
      return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
    }
    return super.requestAudioFocus(audioFocusRequest);
  }

  /**
   * Android 15 (API 35+, targetSdk 35+): apps in the background without an active foreground
   * service cannot acquire audio focus. Android 17 (API 37+) preserves an explicit exception for
   * alarm audio when exact alarms are permitted.
   */
  private static boolean denyBackgroundAudioFocus(boolean isAlarm) {
    if (Build.VERSION.SDK_INT < 35) return false;
    Application app = RuntimeEnvironment.getApplication();
    if (app == null || ee.schimke.composeai.simulator.Permissions.targetSdk(app) < 35) return false;
    if (ee.schimke.composeai.simulator.AppFocus.isForeground()) return false;
    if (SimulatorShadowService.hasActiveForegroundService()) return false;
    if (isAlarm && Build.VERSION.SDK_INT >= 37) {
      android.app.AlarmManager am = app.getSystemService(android.app.AlarmManager.class);
      if (am != null && am.canScheduleExactAlarms()) return false;
    }
    return true;
  }

  @Implementation(minSdk = Build.VERSION_CODES.Q)
  protected static boolean isOffloadedPlaybackSupported(
      AudioFormat format, AudioAttributes attributes) {
    return false;
  }

  @Implementation(minSdk = Build.VERSION_CODES.S)
  protected static int getPlaybackOffloadSupport(AudioFormat format, AudioAttributes attributes) {
    return AudioManager.PLAYBACK_OFFLOAD_NOT_SUPPORTED;
  }

  /** The output's rate, as {@code AudioTrack.getNativeOutputSampleRate} answers it. */
  static final String OUTPUT_SAMPLE_RATE = "48000";

  /** A burst of the low-latency path: 4 ms at 48 kHz, as AAudio's stand-in uses. */
  static final String OUTPUT_FRAMES_PER_BUFFER = "192";

  @Implementation
  protected String getProperty(String key) {
    if (AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE.equals(key)) return OUTPUT_SAMPLE_RATE;
    if (AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER.equals(key)) return OUTPUT_FRAMES_PER_BUFFER;
    String value =
        Shadow.directlyOn(
            realAudioManager,
            AudioManager.class,
            "getProperty",
            ClassParameter.from(String.class, key));
    if (value == null) {
      ErrorReport.simulator("AudioManager", "getProperty(" + key + ") has no value here");
    }
    return value;
  }

  private void onStreamChanged(int streamType, int prev, int now) {
    if (streamType == AudioManager.STREAM_MUSIC) {
      syncMusicGain();
    }
    if (prev != now) {
      Application app = RuntimeEnvironment.getApplication();
      if (app != null) {
        Intent intent =
            new Intent(ACTION_VOLUME_CHANGED)
                .putExtra(EXTRA_VOLUME_STREAM_TYPE, streamType)
                .putExtra(EXTRA_VOLUME_STREAM_VALUE, now)
                .putExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, prev);
        try {
          app.sendBroadcast(intent);
        } catch (RuntimeException ignored) {
        }
      }
    }
  }

  /** Syncs {@link HostAudio}'s media stream gain with {@code AudioManager.STREAM_MUSIC}. */
  public void syncMusicGain() {
    int max = getStreamMaxVolume(AudioManager.STREAM_MUSIC);
    int vol = getStreamVolume(AudioManager.STREAM_MUSIC);
    boolean streamMuted = isStreamMute(AudioManager.STREAM_MUSIC);
    float gain = streamMuted || max <= 0 ? 0f : Math.max(0f, Math.min(1f, vol / (float) max));
    HostAudio.get().setStreamVolumeGain(gain);
  }
}

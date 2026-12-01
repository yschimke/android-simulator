package ee.schimke.composeai.simulator;

import android.app.Application;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import ee.schimke.composeai.simulator.media.HostAudio;
import ee.schimke.composeai.simulator.media.HostCodecs;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The control channel's {@code audio} command: inspects playback state, signal levels (RMS/peak
 * dBFS, frames written/played, active tracks and output devices), toggles mute, adjusts media
 * volume, starts or stops WAV recording, and serves incremental PCM pulls for remote/web viewers.
 */
public final class AudioControl {

  private AudioControl() {}

  public static JSONObject command(Application app, JSONObject c) throws JSONException {
    HostAudio host = HostAudio.get();
    if (c.optBoolean("pull", false)) {
      long sinceSeq = c.optLong("sinceSeq", -1L);
      boolean wantPcm = c.optBoolean("pcm", false);
      int maxBytes = Math.max(4096, Math.min(262_144, c.optInt("maxBytes", 65_536)));
      HostAudio.StreamPull pull = host.pullStream(sinceSeq, wantPcm, maxBytes);
      Protocol.Json out =
          new Protocol.Json()
              .put("playing", pull.playing())
              .put("level", Math.round(pull.level() * 1000.0) / 1000.0)
              .put("seq", pull.seq())
              .put("sampleRate", pull.sampleRate())
              .put("channels", pull.channels());
      if (pull.pcm16().length > 0) {
        out.put("pcmBase64", Base64.getEncoder().encodeToString(pull.pcm16()));
      }
      return out.object();
    }

    AudioManager audio = app.getSystemService(AudioManager.class);

    if (c.has("mute")) {
      host.setMuted(c.getBoolean("mute"));
    }
    if (c.has("volume") && audio != null) {
      int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
      int target = Math.max(0, Math.min(max, c.getInt("volume")));
      audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
    }
    HostAudio.RecordingResult stoppedRecording = null;
    if (c.has("record")) {
      Object rec = c.get("record");
      try {
        if (rec == JSONObject.NULL || Boolean.FALSE.equals(rec) || "".equals(rec)) {
          stoppedRecording = host.stopRecording();
        } else {
          host.startRecording(Path.of(rec.toString()));
        }
      } catch (IOException e) {
        throw new IllegalStateException("audio record failed: " + e.getMessage(), e);
      }
    }

    HostAudio.StatusSnapshot snap = host.status();
    Protocol.Json out =
        new Protocol.Json()
            .put("mode", snap.mode())
            .put("muted", snap.muted())
            .put("hostOutput", snap.hostOutput())
            .put("hostUnavailableReason", snap.hostUnavailableReason())
            .put("ffmpeg", HostCodecs.ffmpegPath())
            .put("playing", snap.playing())
            .put("streamGain", snap.streamVolumeGain())
            .put("totalFramesWritten", snap.totalFramesWritten())
            .put("totalFramesPlayed", snap.totalFramesPlayed())
            .put("nonSilentFrames", snap.totalNonSilentFrames())
            .put("rmsDb", snap.rmsDb())
            .put("peakDb", snap.peakDb())
            .put("recording", snap.recording() == null ? null : snap.recording().toString());
    if (audio != null) {
      out.put("volume", audio.getStreamVolume(AudioManager.STREAM_MUSIC));
      out.put("maxVolume", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
      out.put("outputs", describeOutputs(audio));
    }
    if (stoppedRecording != null) {
      out.put(
          "recorded",
          new Protocol.Json()
              .put("path", stoppedRecording.path().toString())
              .put("sampleRate", stoppedRecording.sampleRate())
              .put("channels", stoppedRecording.channels())
              .put("dataBytes", stoppedRecording.dataBytes())
              .object());
    }
    JSONArray active = new JSONArray();
    for (HostAudio.TrackSnapshot t : snap.activeTracks()) active.put(toJson(t.toMap()));
    out.put("activeTracks", active);
    JSONArray recent = new JSONArray();
    for (HostAudio.TrackSnapshot t : snap.recentTracks()) recent.put(toJson(t.toMap()));
    out.put("recentTracks", recent);
    return out.object();
  }

  private static JSONObject toJson(Map<String, Object> map) throws JSONException {
    JSONObject obj = new JSONObject();
    for (Map.Entry<String, Object> e : map.entrySet()) {
      obj.put(e.getKey(), e.getValue());
    }
    return obj;
  }

  private static JSONArray describeOutputs(AudioManager audio) throws JSONException {
    JSONArray arr = new JSONArray();
    AudioDeviceInfo[] devices = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
    if (devices == null) return arr;
    for (AudioDeviceInfo d : devices) {
      if (d == null) continue;
      arr.put(
          new Protocol.Json()
              .put("id", d.getId())
              .put("type", deviceTypeName(d.getType()))
              .put("typeCode", d.getType())
              .put("name", d.getProductName() == null ? null : d.getProductName().toString())
              .object());
    }
    return arr;
  }

  private static String deviceTypeName(int type) {
    return switch (type) {
      case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "builtin_speaker";
      case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "builtin_earpiece";
      case AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset";
      case AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones";
      case AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth_sco";
      case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth_a2dp";
      case AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset";
      case AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset";
      default -> "type_" + type;
    };
  }
}

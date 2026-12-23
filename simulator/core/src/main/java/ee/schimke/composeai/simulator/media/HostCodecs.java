package ee.schimke.composeai.simulator.media;

import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaFormat;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowMediaCodecList;

/**
 * Audio codecs the simulator serves from the host's {@code ffmpeg}, as {@code MediaCodec}s an app
 * finds through {@code MediaCodecList}: decoders for MP3, AAC, FLAC, Opus and Vorbis (for Media3 /
 * ExoPlayer playback and transcoding) plus an AAC encoder (for Media3 {@code Transformer}).
 *
 * <p>{@code ffmpeg} comes from {@value #FFMPEG_PROPERTY} (or {@code COMPOSE_PREVIEW_FFMPEG}), else
 * {@code PATH}; {@code none} turns the codecs off. Without one, nothing is registered and media
 * apps see Robolectric's codec list, as before.
 */
public final class HostCodecs {

  static final String FFMPEG_PROPERTY = "composeai.simulator.ffmpeg";

  public enum Kind {
    MP3_DECODER("c2.simulator.mp3.decoder", MediaFormat.MIMETYPE_AUDIO_MPEG, false, "mp3"),
    AAC_DECODER("c2.simulator.aac.decoder", MediaFormat.MIMETYPE_AUDIO_AAC, false, "aac"),
    FLAC_DECODER("c2.simulator.flac.decoder", MediaFormat.MIMETYPE_AUDIO_FLAC, false, "flac"),
    OPUS_DECODER("c2.simulator.opus.decoder", MediaFormat.MIMETYPE_AUDIO_OPUS, false, "ogg"),
    VORBIS_DECODER("c2.simulator.vorbis.decoder", MediaFormat.MIMETYPE_AUDIO_VORBIS, false, "ogg"),
    AAC_ENCODER("c2.simulator.aac.encoder", MediaFormat.MIMETYPE_AUDIO_AAC, true, null),

    /** Only by {@link #videoEncoder}: an app that lists codecs finds Robolectric's. */
    AVC_ENCODER("c2.simulator.avc.encoder", MediaFormat.MIMETYPE_VIDEO_AVC, true, "flv");

    public final String name;
    public final String mime;
    public final boolean encoder;
    public final String ffmpegFormat;

    Kind(String name, String mime, boolean encoder, String ffmpegFormat) {
      this.name = name;
      this.mime = mime;
      this.encoder = encoder;
      this.ffmpegFormat = ffmpegFormat;
    }
  }

  private static volatile String ffmpeg;
  private static volatile boolean installed;

  /** Registers the codecs, once, when the host has {@code ffmpeg}. Before the app's code runs. */
  public static synchronized void install() {
    if (installed) return;
    installed = true;
    ffmpeg = locate();
    if (ffmpeg == null) return;
    for (Kind kind : Kind.values()) {
      if (kind != Kind.AVC_ENCODER) ShadowMediaCodecList.addCodec(info(kind));
    }
  }

  /** Path to the host's {@code ffmpeg} executable, or null when unavailable or disabled. */
  public static String ffmpegPath() {
    String prop = System.getProperty(FFMPEG_PROPERTY);
    if ("none".equalsIgnoreCase(prop)) return null;
    if (!installed) {
      String found = ffmpeg;
      if (found != null) return found;
      return locate();
    }
    return ffmpeg;
  }

  /** The codec [name] (or, by type, the first for [mime] and direction) names, or null. */
  public static Kind kindFor(String nameOrType, boolean nameIsType, boolean encoder) {
    if (ffmpeg == null || nameOrType == null) return null;
    for (Kind kind : Kind.values()) {
      if (kind == Kind.AVC_ENCODER) continue;
      if (nameIsType
          ? kind.mime.equalsIgnoreCase(nameOrType) && kind.encoder == encoder
          : kind.name.equals(nameOrType)) {
        return kind;
      }
    }
    return null;
  }

  public static HostCodec create(Kind kind) {
    return new HostCodec(kind, ffmpeg);
  }

  /**
   * An H.264 encoder that takes its frames from a surface; null when the host has no {@code ffmpeg}
   * with {@code libx264}.
   */
  public static HostVideoEncoder videoEncoder() {
    String found = ffmpegPath();
    return found != null && encodesH264(found)
        ? new HostVideoEncoder(Kind.AVC_ENCODER, found)
        : null;
  }

  private static final Map<String, Boolean> ENCODES_H264 = new ConcurrentHashMap<>();

  private static boolean encodesH264(String ffmpeg) {
    return ENCODES_H264.computeIfAbsent(
        ffmpeg,
        path -> {
          try {
            ProcessBuilder builder =
                new ProcessBuilder(path, "-hide_banner", "-encoders").redirectErrorStream(true);
            builder.environment().remove("LD_LIBRARY_PATH");
            builder.environment().remove("DYLD_LIBRARY_PATH");
            Process process = builder.start();
            process.getOutputStream().close();
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .contains("libx264");
          } catch (IOException e) {
            return false;
          }
        });
  }

  /** What {@link #videoEncoder} can do, as {@code MediaCodec.getCodecInfo} tells it. */
  public static MediaCodecInfo videoEncoderInfo() {
    MediaFormat format = new MediaFormat();
    format.setString(MediaFormat.KEY_MIME, Kind.AVC_ENCODER.mime);
    format.setString("size-range", "2x2-4096x4096");
    format.setString("alignment", "2x2");
    format.setString("block-size", "16x16");
    format.setString("block-count-range", "1-65536");
    format.setString("blocks-per-second-range", "1-1966080");
    format.setString("bitrate-range", "1-100000000");
    CodecProfileLevel high = new CodecProfileLevel();
    high.profile = CodecProfileLevel.AVCProfileHigh;
    high.level = CodecProfileLevel.AVCLevel51;
    return MediaCodecInfoBuilder.newBuilder()
        .setName(Kind.AVC_ENCODER.name)
        .setIsEncoder(true)
        .setIsSoftwareOnly(true)
        .setCapabilities(
            MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(format)
                .setIsEncoder(true)
                .setProfileLevels(new CodecProfileLevel[] {high})
                .setColorFormats(new int[] {CodecCapabilities.COLOR_FormatSurface})
                .build())
        .build();
  }

  private static MediaCodecInfo info(Kind kind) {
    MediaFormat format = new MediaFormat();
    format.setString(MediaFormat.KEY_MIME, kind.mime);
    // Read by MediaCodecInfo.AudioCapabilities, as a device's codec list declares them.
    format.setString(
        "sample-rate-ranges",
        "8000,11025,12000,16000,22050,24000,32000,44100,48000,88200,96000");
    format.setString("bitrate-range", "8000-510000");
    format.setString("max-channel-count", kind == Kind.MP3_DECODER ? "2" : "8");
    MediaCodecInfoBuilder.CodecCapabilitiesBuilder capabilities =
        MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(format)
            .setIsEncoder(kind.encoder);
    if (kind == Kind.AAC_ENCODER) {
      capabilities.setProfileLevels(new CodecProfileLevel[] {profile(CodecProfileLevel.AACObjectLC)});
    } else if (kind == Kind.AAC_DECODER) {
      capabilities.setProfileLevels(
          new CodecProfileLevel[] {
            profile(CodecProfileLevel.AACObjectLC),
            profile(CodecProfileLevel.AACObjectHE),
            profile(CodecProfileLevel.AACObjectHE_PS),
            profile(CodecProfileLevel.AACObjectELD),
            profile(CodecProfileLevel.AACObjectMain),
          });
    }
    return MediaCodecInfoBuilder.newBuilder()
        .setName(kind.name)
        .setIsEncoder(kind.encoder)
        .setIsSoftwareOnly(true)
        .setCapabilities(capabilities.build())
        .build();
  }

  private static CodecProfileLevel profile(int profile) {
    CodecProfileLevel pl = new CodecProfileLevel();
    pl.profile = profile;
    pl.level = 0;
    return pl;
  }

  /** An AAC-LC AudioSpecificConfig for [sampleRate] and [channels], the encoder's {@code csd-0}. */
  static byte[] aacLcConfig(int sampleRate, int channels) {
    int index = aacFrequencyIndex(sampleRate);
    int config = (2 << 11) | (index << 7) | ((channels & 0xf) << 3);
    return new byte[] {(byte) (config >>> 8), (byte) config};
  }

  static int aacFrequencyIndex(int sampleRate) {
    int[] rates = {
      96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
    };
    for (int i = 0; i < rates.length; i++) if (rates[i] == sampleRate) return i;
    return 4; // 44100 Hz
  }

  private static String locate() {
    String configured = System.getProperty(FFMPEG_PROPERTY);
    if (configured == null || configured.isEmpty()) configured = System.getenv("COMPOSE_PREVIEW_FFMPEG");
    if (configured != null && !configured.isEmpty()) {
      if (configured.equals("none")) return null;
      return new File(configured).canExecute() ? configured : null;
    }
    String path = System.getenv("PATH");
    if (path != null) {
      for (String dir : path.split(File.pathSeparator)) {
        File candidate = new File(dir, "ffmpeg");
        if (candidate.canExecute()) return candidate.getAbsolutePath();
      }
    }
    for (String dir : new String[] {"/opt/homebrew/bin", "/usr/local/bin", "/usr/bin"}) {
      File candidate = new File(dir, "ffmpeg");
      if (candidate.canExecute()) return candidate.getAbsolutePath();
    }
    return null;
  }

  private HostCodecs() {}
}

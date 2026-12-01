package ee.schimke.composeai.simulator;

import java.awt.GraphicsEnvironment;

/**
 * {@code --audio}: {@code host} plays the app's audio ({@code AudioTrack}, {@code MediaPlayer},
 * {@code SoundPool}) to the host's speakers (falling back to silent real-time pacing when the host
 * has no audio device); {@code mute} paces and captures audio without opening host speakers; {@code
 * none} keeps Robolectric's no-op audio shadows.
 *
 * <p>When unset, windowed launches default to {@code host} and headless launches ({@code --control
 * stdio}, CI) default to {@code mute} so automated runs do not emit sound unexpectedly.
 * Android-free, for the sandbox to read before Android's classes load.
 */
public final class AudioMode {

  /** The system property {@code --audio} sets. */
  public static final String PROPERTY = "composeai.simulator.audio";

  /** Optional WAV path to record the simulator's rendered audio ({@code --audio-record}). */
  public static final String RECORD_PROPERTY = "composeai.simulator.audioRecord";

  public static final String HOST = "host";
  public static final String MUTE = "mute";
  public static final String NONE = "none";

  private AudioMode() {}

  /** Whether the simulator's audio shadows are installed. */
  public static boolean enabled() {
    return enabled(System.getProperty(PROPERTY));
  }

  /** Whether {@code --audio [mode]} enables the simulator's audio shadows. */
  public static boolean enabled(String mode) {
    return mode == null || !(NONE.equalsIgnoreCase(mode) || "robolectric".equalsIgnoreCase(mode));
  }

  /** Whether host speaker output starts muted for this JVM. */
  public static boolean mutedByDefault() {
    return mutedByDefault(System.getProperty(PROPERTY), GraphicsEnvironment.isHeadless());
  }

  /** Pure helper for tests: whether host speaker output starts muted for [mode] and [headless]. */
  public static boolean mutedByDefault(String mode, boolean headless) {
    if (mode == null || mode.isEmpty()) return headless;
    if (HOST.equalsIgnoreCase(mode)) return false;
    return true;
  }

  /** The configured mode name, for status reporting. */
  public static String current() {
    String mode = System.getProperty(PROPERTY);
    if (mode == null || mode.isEmpty()) return GraphicsEnvironment.isHeadless() ? MUTE : HOST;
    if ("robolectric".equalsIgnoreCase(mode)) return NONE;
    return mode.toLowerCase(java.util.Locale.ROOT);
  }
}

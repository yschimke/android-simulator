package ee.schimke.composeai.simulator;

import java.nio.ByteBuffer;
import java.util.Set;

/** The Remote Compose operations a watch's renderer has, and a widget's document is read with. */
final class WidgetOperations {

  /**
   * The operations renderer 1.6.5.46, the Play Store's in December 2026, lists on Wear OS 7.1 beside
   * Glance Wear's fallback set, by their {@code Operations} codes: 144 with it. Among them are
   * {@code MODIFIER_GRAPHICS_LAYER} (224), {@code CORE_TEXT} (239) and {@code MODIFIER_SCROLL} (226).
   */
  static final Set<Integer> LATEST_ADDS =
      Set.of(
          4, 38, 45, 48, 49, 53, 63, 65, 93, 103, 132, 157, 161, 163, 167, 175, 190, 193, 196, 197,
          198, 224, 226, 230, 233, 235, 239);

  /** Of Remote Compose's {@code Header}, whose magic number is its major version's top half. */
  private static final int HEADER_MAGIC = 0x048C;

  private static final int DOC_PROFILES = 14;

  /** Of {@code RcProfiles}. */
  private static final int PROFILE_ANDROIDX = 512;

  private static final int PROFILE_WEAR_WIDGETS = 2048;

  /**
   * [document] with AndroidX's profile beside the Wear Widgets one in its header. The player reads a
   * document with the operations of the profiles it names, and its Wear Widgets profile lacks some
   * the watch's renderer draws, {@code CORE_TEXT} among them. Any other header is left as it is.
   */
  static byte[] playable(byte[] document) {
    ByteBuffer in = ByteBuffer.wrap(document);
    // Header's operation code, then its magic number and version, and its properties' count.
    if (document.length < 17 || in.get() != 0 || in.getInt() >>> 16 != HEADER_MAGIC) return document;
    int count = in.getInt(13);
    in.position(17);
    for (int i = 0; i < count && in.remaining() >= 4; i++) {
      int tag = in.getShort() & 0xFFFF;
      int length = in.getShort() & 0xFFFF;
      if (length > in.remaining()) return document;
      // A tag's low ten bits are its key; the ones above, zero here, say the value is an int.
      if (tag == DOC_PROFILES && length == 4) {
        int profiles = in.getInt(in.position());
        if ((profiles & PROFILE_WEAR_WIDGETS) == 0) return document;
        byte[] copy = document.clone();
        ByteBuffer.wrap(copy).putInt(in.position(), profiles | PROFILE_ANDROIDX);
        return copy;
      }
      in.position(in.position() + length);
    }
    return document;
  }

  private WidgetOperations() {}
}

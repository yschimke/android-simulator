package ee.schimke.composeai.simulator;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * A font file's name in a display list: the URL-safe, unpadded Base64 of its SHA-256. Apart from
 * {@link DisplayLists} so the host-side {@link GoogleFontsCache} can name a file without the
 * Android graphics classes.
 */
final class FontDigest {
  private FontDigest() {}

  static String of(byte[] bytes) {
    try {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}

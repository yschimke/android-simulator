package ee.schimke.composeai.simulator.apksim.play.home;

import java.math.BigInteger;

/**
 * What a Matter device's code says, from the QR code's text ({@code MT:...}) or the digits below it: the vendor and
 * product, 0 in the short form of the digits, and the passcode (Matter Core Specification 5.1).
 */
record MatterCode(int vendor, int product, int passcode) {
  private static final String BASE38 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-.";

  /** Null for no such code. */
  static MatterCode of(String payload) {
    if (payload == null) return null;
    String digits = payload.replaceAll("[- ]", "");
    if (digits.matches("[0-9]{11}|[0-9]{21}")) return manual(digits);
    // A few devices in one code are split by a *.
    return payload.startsWith("MT:") ? qr(payload.substring(3).split("\\*")[0]) : null;
  }

  private static MatterCode manual(String d) {
    int low = Integer.parseInt(d.substring(1, 6)) & 0x3FFF;
    int passcode = Integer.parseInt(d.substring(6, 10)) << 14 | low;
    return d.length() == 11 ? new MatterCode(0, 0, passcode)
        : new MatterCode(Integer.parseInt(d.substring(10, 15)) & 0xFFFF, Integer.parseInt(d.substring(15, 20)) & 0xFFFF, passcode);
  }

  /** Five characters are three bytes, four are two and two are one, each lowest first. */
  private static MatterCode qr(String text) {
    BigInteger bits = BigInteger.ZERO;
    int at = 0;
    for (int i = 0; i < text.length(); i += 5) {
      String chunk = text.substring(i, Math.min(text.length(), i + 5));
      long value = 0;
      for (int c = chunk.length() - 1; c >= 0; c--) {
        int digit = BASE38.indexOf(chunk.charAt(c));
        if (digit < 0) return null;
        value = value * BASE38.length() + digit;
      }
      bits = bits.or(BigInteger.valueOf(value).shiftLeft(at));
      at += chunk.length() == 5 ? 24 : chunk.length() == 4 ? 16 : 8;
    }
    if (at < 88) return null;
    // 3 bits of version, the vendor, the product, 2 of the flow, 8 of the radios, 12 of the discriminator, the passcode.
    return new MatterCode(field(bits, 3, 16), field(bits, 19, 16), field(bits, 57, 27));
  }

  private static int field(BigInteger bits, int from, int length) {
    return bits.shiftRight(from).intValue() & (1 << length) - 1;
  }
}

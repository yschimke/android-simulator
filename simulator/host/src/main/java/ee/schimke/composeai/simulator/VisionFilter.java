package ee.schimke.composeai.simulator;

import java.util.Locale;

/**
 * How the screen looks to someone with a colour-vision deficiency or blurred vision, as Chrome
 * DevTools' Rendering → "Emulate vision deficiencies" shows a page: the {@code screenshot}
 * command's {@code vision}. Nothing on the device changes; only the image returned is filtered.
 *
 * <p>The dichromacies use Machado, Oliveira and Fernandes' 2009 model at full severity, applied in
 * linear RGB (the same matrices Chromium uses): {@code protanopia} (no red cones), {@code
 * deuteranopia} (no green cones, the commonest), {@code tritanopia} (no blue cones). {@code
 * achromatopsia} keeps luminance only (Rec. 709 weights). {@code blurred} is a box blur three
 * passes deep, close to a Gaussian, with a radius of a device-independent 2 dp at the screen's
 * density unless {@code radius} says otherwise.
 */
final class VisionFilter {

  private VisionFilter() {}

  static final String[] KINDS = {
    "protanopia", "deuteranopia", "tritanopia", "achromatopsia", "blurred"
  };

  private static final double[][] PROTANOPIA = {
    {0.152286, 1.052583, -0.204868},
    {0.114503, 0.786281, 0.099216},
    {-0.003882, -0.048116, 1.051998},
  };
  private static final double[][] DEUTERANOPIA = {
    {0.367322, 0.860646, -0.227968},
    {0.280085, 0.672501, 0.047413},
    {-0.011820, 0.042940, 0.968881},
  };
  private static final double[][] TRITANOPIA = {
    {1.255528, -0.076749, -0.178779},
    {-0.078411, 0.930809, 0.147602},
    {0.004733, 0.691367, 0.303900},
  };
  private static final double[][] ACHROMATOPSIA = {
    {0.2126, 0.7152, 0.0722},
    {0.2126, 0.7152, 0.0722},
    {0.2126, 0.7152, 0.0722},
  };

  /** {@code kind}, checked; throws naming the kinds there are. */
  static String kind(String kind) {
    String k = kind.toLowerCase(Locale.ROOT);
    for (String known : KINDS) {
      if (known.equals(k)) return known;
    }
    throw new IllegalArgumentException(
        "vision must be one of " + String.join(", ", KINDS) + ", not " + kind);
  }

  /**
   * Filters ARGB {@code pixels} ({@code width} × {@code height}) in place as {@code kind}; {@code
   * blurRadius} is the blur's radius in pixels (for {@code blurred} only).
   */
  static void apply(int[] pixels, int width, int height, String kind, int blurRadius) {
    switch (kind(kind)) {
      case "protanopia" -> matrix(pixels, PROTANOPIA);
      case "deuteranopia" -> matrix(pixels, DEUTERANOPIA);
      case "tritanopia" -> matrix(pixels, TRITANOPIA);
      case "achromatopsia" -> matrix(pixels, ACHROMATOPSIA);
      case "blurred" -> blur(pixels, width, height, Math.max(1, blurRadius));
      default -> throw new IllegalStateException(kind);
    }
  }

  // sRGB <-> linear, through a table each way: 256 entries in, 4096 out.
  private static final double[] TO_LINEAR = new double[256];
  private static final int[] TO_SRGB = new int[4096];

  static {
    for (int i = 0; i < 256; i++) {
      double c = i / 255.0;
      TO_LINEAR[i] = c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }
    for (int i = 0; i < TO_SRGB.length; i++) {
      double l = i / (double) (TO_SRGB.length - 1);
      double c = l <= 0.0031308 ? l * 12.92 : 1.055 * Math.pow(l, 1 / 2.4) - 0.055;
      TO_SRGB[i] = (int) Math.round(Math.max(0, Math.min(1, c)) * 255);
    }
  }

  private static int srgb(double linear) {
    int i = (int) Math.round(Math.max(0, Math.min(1, linear)) * (TO_SRGB.length - 1));
    return TO_SRGB[i];
  }

  private static void matrix(int[] pixels, double[][] m) {
    for (int i = 0; i < pixels.length; i++) {
      int p = pixels[i];
      double r = TO_LINEAR[(p >> 16) & 0xFF];
      double g = TO_LINEAR[(p >> 8) & 0xFF];
      double b = TO_LINEAR[p & 0xFF];
      int nr = srgb(m[0][0] * r + m[0][1] * g + m[0][2] * b);
      int ng = srgb(m[1][0] * r + m[1][1] * g + m[1][2] * b);
      int nb = srgb(m[2][0] * r + m[2][1] * g + m[2][2] * b);
      pixels[i] = (p & 0xFF000000) | (nr << 16) | (ng << 8) | nb;
    }
  }

  /** Three box-blur passes each way, alpha included, edges clamped. */
  private static void blur(int[] pixels, int width, int height, int radius) {
    int[] scratch = new int[pixels.length];
    for (int pass = 0; pass < 3; pass++) {
      boxHorizontal(pixels, scratch, width, height, radius);
      boxVertical(scratch, pixels, width, height, radius);
    }
  }

  private static void boxHorizontal(int[] in, int[] out, int w, int h, int r) {
    int span = 2 * r + 1;
    for (int y = 0; y < h; y++) {
      int row = y * w;
      long a = 0, rr = 0, g = 0, b = 0;
      for (int k = -r; k <= r; k++) {
        int p = in[row + Math.max(0, Math.min(w - 1, k))];
        a += p >>> 24;
        rr += (p >> 16) & 0xFF;
        g += (p >> 8) & 0xFF;
        b += p & 0xFF;
      }
      for (int x = 0; x < w; x++) {
        out[row + x] = pack(a / span, rr / span, g / span, b / span);
        int leaving = in[row + Math.max(0, x - r)];
        int entering = in[row + Math.min(w - 1, x + r + 1)];
        a += (entering >>> 24) - (leaving >>> 24);
        rr += ((entering >> 16) & 0xFF) - ((leaving >> 16) & 0xFF);
        g += ((entering >> 8) & 0xFF) - ((leaving >> 8) & 0xFF);
        b += (entering & 0xFF) - (leaving & 0xFF);
      }
    }
  }

  private static void boxVertical(int[] in, int[] out, int w, int h, int r) {
    int span = 2 * r + 1;
    for (int x = 0; x < w; x++) {
      long a = 0, rr = 0, g = 0, b = 0;
      for (int k = -r; k <= r; k++) {
        int p = in[Math.max(0, Math.min(h - 1, k)) * w + x];
        a += p >>> 24;
        rr += (p >> 16) & 0xFF;
        g += (p >> 8) & 0xFF;
        b += p & 0xFF;
      }
      for (int y = 0; y < h; y++) {
        out[y * w + x] = pack(a / span, rr / span, g / span, b / span);
        int leaving = in[Math.max(0, y - r) * w + x];
        int entering = in[Math.min(h - 1, y + r + 1) * w + x];
        a += (entering >>> 24) - (leaving >>> 24);
        rr += ((entering >> 16) & 0xFF) - ((leaving >> 16) & 0xFF);
        g += ((entering >> 8) & 0xFF) - ((leaving >> 8) & 0xFF);
        b += (entering & 0xFF) - (leaving & 0xFF);
      }
    }
  }

  private static int pack(long a, long r, long g, long b) {
    return (int) ((a << 24) | (r << 16) | (g << 8) | b);
  }
}

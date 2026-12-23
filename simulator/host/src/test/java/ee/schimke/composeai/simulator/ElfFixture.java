package ee.schimke.composeai.simulator;

/** The Java side of libelffixture.so (src/test/elf-fixture), for {@link ElfLibrariesTest}. */
final class ElfFixture {
  private ElfFixture() {}

  // Bound by name.
  static native int add(int a, int b);

  static native int size(String s);

  static native int size(int[] a);

  static native int twice(int value);

  static native boolean constructed();

  static native String callBack();

  static native int errnoOfFullPipe();

  static native long writeAndStat(String path);

  static native String format();

  static native int thread();

  static native String open(String library, boolean ownThread);

  // libelfborrows.so's.
  static native String goSlot();

  // libelfcxx.so's.
  static native String exceptions();

  static native String otherUnwinders();

  // libelflibc.so's.
  static native String stopsAThread();

  static native String waitsForSignals();

  static native String takesWhatIsSent();

  static native String waitsAreInterrupted();

  static native String jumpsOutOfAHandler();

  static native String waitsForATimer();

  static native String masksInAHandler();

  static native String unwinds();

  static native String globs();

  // Registered by JNI_OnLoad.
  static native String many(
      int a, long b, int c, long d, int e, long f, int g, byte h, short i, boolean j, int k,
      long l, float m, double n, String o);

  static native int onLoadCalls();

  // Called by the library.
  static String join(
      int a, long b, float c, double d, boolean e, byte f, short g, char h, String i, int j,
      long k, double l, int m) {
    return a + " " + b + " " + c + " " + d + " " + e + " " + f + " " + g + " " + h + " " + i + " "
        + j + " " + k + " " + l + " " + m;
  }

  static int fromThread(int value) {
    return Thread.currentThread().getName().isEmpty() ? -3 : value * 10;
  }
}

/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim.trace;

/** Native code's {@code ATrace_*} sections: tracing is always off, so they go nowhere. */
public final class PerfettoTracer {
  public static final boolean enabled = false;

  private PerfettoTracer() {}

  public static void beginSection(String category, String name) {}

  public static void endSection(String category) {}

  public static void beginAsyncSection(
      String trackName, String category, String name, int cookie) {}

  public static void endAsyncSection(String trackName, String category, String name, int cookie) {}

  public static void counter(String category, String name, long value) {}
}

package ee.schimke.composeai.simulator;

/** apksim's stand-in: no instrumentation run drives an apksim peer's protocol. */
final class InstrumentationRun {
  private InstrumentationRun() {}

  static boolean enabled() {
    return false;
  }
}

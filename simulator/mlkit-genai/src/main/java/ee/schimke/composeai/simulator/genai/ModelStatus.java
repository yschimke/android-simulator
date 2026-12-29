package ee.schimke.composeai.simulator.genai;

/** {@code FeatureStatus}'s values by name, each at its own place. */
final class ModelStatus {
  static final String[] NAMES = {"unavailable", "downloadable", "downloading", "available"};

  private ModelStatus() {}
}

package ee.schimke.composeai.simulator.shadows.genai;

import ee.schimke.composeai.simulator.genai.GenAiClient;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for ML Kit GenAI's {@code Generation}: every client is a {@code GenerativeModel} answered
 * by the simulator instead of by AICore. {@code getClient()} calls the overload here.
 */
@Implements(className = ShadowGeneration.GENERATION, isInAndroidSdk = false)
public class ShadowGeneration {

  public static final String GENERATION = "com.google.mlkit.genai.prompt.Generation";

  @Implementation
  protected @ClassName("com.google.mlkit.genai.prompt.GenerativeModel") Object getClient(
      @ClassName("com.google.mlkit.genai.prompt.GenerationConfig") Object config) {
    return GenAiClient.create(config.getClass().getClassLoader());
  }
}

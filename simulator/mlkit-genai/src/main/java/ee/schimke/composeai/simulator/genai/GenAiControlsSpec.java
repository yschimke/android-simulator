package ee.schimke.composeai.simulator.genai;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The on-device model control panel's controls, each named for the {@code genai} command field it
 * sets. The endpoint is not among them: a viewer must not choose where prompts are sent. No Android
 * here: the panel previews describe it from this.
 */
public final class GenAiControlsSpec {
  static final String[] STATUSES = {"unavailable", "downloadable", "downloading", "available"};

  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "mlkit-genai",
          "On-device model",
          67,
          Arrays.asList(
              ControlSpec.choice("status", "Gemini Nano", STATUSES),
              ControlSpec.integer("tokensPerSecond", "Tokens per second (0: at once)", 0, 200),
              ControlSpec.status("answeredBy", "Answered by"),
              ControlSpec.status("pendingCount", "Waiting prompts"),
              ControlSpec.status("requestCount", "Prompts"),
              ControlSpec.status("lastPrompt", "Last prompt"),
              ControlSpec.action("clear", "Reset")));

  private GenAiControlsSpec() {}
}

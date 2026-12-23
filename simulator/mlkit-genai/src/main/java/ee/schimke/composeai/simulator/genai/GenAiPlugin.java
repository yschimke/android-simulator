package ee.schimke.composeai.simulator.genai;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.PluginStartupContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.Set;
import org.json.JSONObject;

/**
 * Simulator plugin for ML Kit's GenAI Prompt API (Gemini Nano through AICore), and so for the Agent
 * API built on it, whose own loop and tool calls run unchanged.
 */
public final class GenAiPlugin implements SimulatorPlugin {
  private OnDeviceModel engine;

  @Override
  public String id() {
    return "mlkit-genai";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox.addShadow(
        "com.google.mlkit.genai.prompt.Generation",
        "ee.schimke.composeai.simulator.shadows.genai.ShadowGeneration");
  }

  @Override
  public void onBeforeProviders(PluginStartupContext context) {
    // Apps ask whether the model is there as they start: the launch state must be in place first.
    engine = OnDeviceModel.install();
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    if (engine == null) engine = OnDeviceModel.install();
    engine.setListener(body -> context.emitEvent("genai", body));
    context.addControlPanel(new GenAiControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("genai");
  }

  @Override
  public String commandUsage(String commandName) {
    return "{op?: state|requests|request|respond|clear, status?, endpoint?, model?, replies?,"
        + " promptId?, text?, functionCalls?, error?} the on-device model (Gemini Nano): its state, the"
        + " prompts waiting for an answer, and your answer to one";
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    return engine.command(payload);
  }

  @Override
  public void onShutdown() {
    if (engine != null) engine.shutdown();
  }
}

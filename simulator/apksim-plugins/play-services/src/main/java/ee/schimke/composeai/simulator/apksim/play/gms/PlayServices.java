package ee.schimke.composeai.simulator.apksim.play.gms;

import dev.apksim.plugin.PluginContext;

/** What apksim gives the plugin, for those of its classes that are not handed it. */
public final class PlayServices {
  private static volatile PluginContext context;

  private PlayServices() {}

  /** Called for each Application, which a test run has many of. */
  public static void install(PluginContext context) {
    PlayServices.context = context;
  }

  public static PluginContext context() {
    return context;
  }
}

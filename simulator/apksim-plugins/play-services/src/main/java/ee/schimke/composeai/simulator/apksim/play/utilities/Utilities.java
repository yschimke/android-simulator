package ee.schimke.composeai.simulator.apksim.play.utilities;

import android.app.Application;
import android.content.ComponentName;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import java.util.function.Supplier;

/**
 * Google's smaller services: the advertising id and the app set id ({@link DeviceIds}), SMS codes ({@link SmsCodes}), the
 * code scanner and optional modules ({@link CodeScanner}), Block Store ({@link BlockStore}), the install referrer
 * ({@link InstallReferrer}) and the security provider. Nothing reaches Google.
 */
public final class Utilities {
  private static volatile DeviceIds ids;
  private static volatile SmsCodes sms;
  private static volatile CodeScanner scanner;
  private static volatile BlockStore blocks;
  private static volatile InstallReferrer referrer;

  private Utilities() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    if (sms != null) sms.stop();
    ids = new DeviceIds(app);
    sms = new SmsCodes(app);
    scanner = new CodeScanner();
    blocks = new BlockStore(app);
    referrer = new InstallReferrer(app);
    service(app, "adid", GmsPackages.GMS, "com.google.android.gms.ads.identifier.service.AdvertisingIdService",
        "com.google.android.gms.ads.identifier.service.START", DeviceIds.Advertising::new);
    service(app, "adid", GmsPackages.GMS, "com.google.android.gms.appset.service.AppSetService",
        "com.google.android.gms.appset.service.START", DeviceIds.AppSet::new);
    service(app, "sms", GmsPackages.GMS, "com.google.android.gms.auth.api.phone.service.SmsRetrieverApiService",
        "com.google.android.gms.auth.api.phone.service.SmsRetrieverApiService.START", SmsCodes.Service::new);
    service(app, "modules", GmsPackages.GMS, "com.google.android.gms.chimera.container.moduleinstall.ModuleInstallService",
        "com.google.android.gms.chimera.container.moduleinstall.ModuleInstallService.START", CodeScanner.Modules::new);
    service(app, "blockstore", GmsPackages.GMS, "com.google.android.gms.auth.blockstore.service.BlockstoreService",
        "com.google.android.gms.auth.blockstore.service.START", BlockStore.Service::new);
    service(app, "referrer", GmsPackages.PLAY_STORE, "com.google.android.finsky.externalreferrer.GetInstallReferrerService",
        "com.google.android.finsky.BIND_GET_INSTALL_REFERRER_SERVICE", InstallReferrer.Service::new);
    GmsPackages.installActivity(app, "com.google.android.gms.mlkit.barcode.ui.PlatformBarcodeScanningActivityProxy", CodeScanner.SCAN);
    GmsPackages.installActivity(app, SmsCodes.CONSENT_SCREEN, SmsCodes.CONSENT);
    GmsPackages.grant(app, SmsCodes.PERMISSION);
    context.addActivityResultHandler((from, intent, answer) -> sms.start(from, intent, answer)
        || scanner.start(from, intent, answer));
    PlayServices.command("adid", args -> ids.command(args));
    PlayServices.command("sms", args -> sms.command(args));
    PlayServices.command("scan", args -> scanner.command(args));
    PlayServices.command("blockstore", args -> blocks.command(args));
    PlayServices.command("referrer", args -> referrer.command(args));
  }

  private static void service(Application app, String part, String owner, String name, String action, Supplier<GmsBinder> answers) {
    ComponentName service = new ComponentName(owner, name);
    GmsPackages.install(app, service, action);
    PlayServices.serve(part, service, i -> i != null && action.equals(i.getAction()), i -> answers.get());
  }

  /** The words of a command from {@code from} on. */
  static String rest(String[] a, int from) {
    return String.join(" ", java.util.Arrays.asList(a).subList(from, a.length));
  }

  // Of the app as it is: a client keeps its binder from one test to the next.

  static DeviceIds ids() {
    return ids;
  }

  static SmsCodes sms() {
    return sms;
  }

  static BlockStore blocks() {
    return blocks;
  }

  static InstallReferrer referrer() {
    return referrer;
  }
}

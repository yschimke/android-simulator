package ee.schimke.composeai.simulator.apksim.play.gms;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.os.Parcel;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Play services' loader of modules (IDynamiteLoader, its second version), which has those offered here and no
 * other. They are newer than any in an app, and their classes are those of Play services' package.
 */
public class ModuleLoader extends ModuleBinder {
  private static final int NEWEST = 999_999_999;
  private static final Set<String> OFFERED = ConcurrentHashMap.newKeySet();

  protected ModuleLoader() {
    super("com.google.android.gms.dynamite.IDynamiteLoader");
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 2, 4 -> {  // the module's context
        Context context = (Context) unwrap(data.readStrongBinder());
        answer(reply, wrap(has(data.readString()) ? module(context) : null));
      }
      case 3, 5 -> {  // the module's version
        data.readStrongBinder();
        answer(reply, has(data.readString()) ? NEWEST : 0);
      }
      case 6 -> answer(reply, 2);  // the loader's
      default -> {
        return false;
      }
    }
    return true;
  }

  private static boolean has(String module) {
    return module != null && OFFERED.contains(module);
  }

  /** Has clients load {@code module} from Play services, which is installed here, and makes its provider of modules known. */
  public static void offer(Application app, String module) {
    OFFERED.add(module);
    ProviderInfo modules = new ProviderInfo();
    modules.packageName = GmsPackages.GMS;
    modules.name = com.google.android.gms.chimera.container.GmsModuleProvider.class.getName();
    modules.authority = "com.google.android.gms.chimera";
    modules.exported = true;
    modules.enabled = true;
    // Not the system's: the client then loads its modules through DynamiteLoaderImpl, and not from files.
    modules.applicationInfo = new ApplicationInfo();
    modules.applicationInfo.packageName = GmsPackages.GMS;
    modules.applicationInfo.enabled = true;
    modules.applicationInfo.flags = ApplicationInfo.FLAG_INSTALLED;
    GmsPackages.installProvider(app, modules);
  }

  private static Context module(Context context) {
    try {
      return context.createPackageContext(GmsPackages.GMS, Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
    } catch (PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }
}

package ee.schimke.composeai.simulator;

import dalvik.system.BaseDexClassLoader;
import java.io.File;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The app's class loader where the app's code casts it to {@link BaseDexClassLoader}, as ART's
 * always is. Here it is the simulator's own loader, which no Android class can be; {@link
 * ApkClassConverter} rewrites the app's {@code checkcast} to that type into a call to {@link
 * #asBaseDex}.
 *
 * <p>Unity 6's GameActivity (the Android Game Development Kit's, 4.x) finds its native library that
 * way: {@code ((BaseDexClassLoader) getClassLoader()).findLibrary("main")}, and threw a {@code
 * ClassCastException} from {@code onCreate}.
 */
public final class AppClassLoaders {

  private AppClassLoaders() {}

  private static final Map<ClassLoader, BaseDexClassLoader> STAND_INS =
      Collections.synchronizedMap(new WeakHashMap<>());

  /**
   * [loader] itself if it is a {@link BaseDexClassLoader}; for another class loader, one that loads
   * through it and finds native libraries as ART's does for the app; otherwise the {@code
   * ClassCastException} the cast would have thrown.
   */
  public static BaseDexClassLoader asBaseDex(Object loader) {
    if (loader == null || loader instanceof BaseDexClassLoader) return (BaseDexClassLoader) loader;
    if (!(loader instanceof ClassLoader)) {
      throw new ClassCastException(
          loader.getClass().getName() + " cannot be cast to " + BaseDexClassLoader.class.getName());
    }
    return STAND_INS.computeIfAbsent((ClassLoader) loader, AppLoader::new);
  }

  /** The app's native library [libname] in [dir], as {@code DexPathList.findLibrary} looks. */
  static String libraryIn(String dir, String libname) {
    if (dir == null || dir.isEmpty()) return null;
    File file = new File(dir, System.mapLibraryName(libname));
    return file.isFile() ? file.getAbsolutePath() : null;
  }

  /** Loads through the app's own loader; native libraries from the app's library directory. */
  private static final class AppLoader extends BaseDexClassLoader {
    private final ClassLoader app;

    AppLoader(ClassLoader app) {
      super("", null, null, app);
      this.app = app;
    }

    @Override
    public String findLibrary(String libname) {
      String found = null;
      android.app.Application application = org.robolectric.RuntimeEnvironment.getApplication();
      if (application != null) {
        found = libraryIn(application.getApplicationInfo().nativeLibraryDir, libname);
      }
      if (found != null) return found;
      for (String dir : System.getProperty("java.library.path", "").split(File.pathSeparator)) {
        found = libraryIn(dir, libname);
        if (found != null) return found;
      }
      return null;
    }

    @Override
    public String toString() {
      return "dalvik.system.PathClassLoader[" + app + "]";
    }
  }
}

package ee.schimke.composeai.simulator;

import java.util.Map;

/**
 * {@code Class.forName} as the app's own code calls it: a class ART's core library has and the
 * JDK's lacks, looked up by name, is answered with the simulator's stand-in.
 *
 * <p>Apps reach into ART's core library by reflection where it has an API Android does not
 * publish: Material Files opens a {@link java.nio.channels.FileChannel} for its own file
 * descriptors with {@code java.nio.NioUtils.newFileChannel}, and wrote every archive empty when the
 * class was missing. The JVM will not define a class in a {@code java.*} package outside its own
 * modules, so the name is mapped at the call ({@link ApkClassConverter} rewrites the APK's calls
 * to {@code Class.forName} here).
 */
public final class AppClasses {

  private AppClasses() {}

  private static final Map<String, String> STAND_INS =
      Map.of("java.nio.NioUtils", AndroidNioUtils.class.getName());

  private static final StackWalker WALKER =
      StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

  /** The name the class has here: its stand-in's for one of ART's, else [name]. */
  static String hostName(String name) {
    return name == null ? null : STAND_INS.getOrDefault(name, name);
  }

  /** {@code Class.forName(name)}, through the calling class's loader, as the JDK's does. */
  public static Class<?> forName(String name) throws ClassNotFoundException {
    ClassLoader loader = WALKER.getCallerClass().getClassLoader();
    return Class.forName(hostName(name), true, loader);
  }

  public static Class<?> forName(String name, boolean initialize, ClassLoader loader)
      throws ClassNotFoundException {
    return Class.forName(hostName(name), initialize, loader);
  }
}

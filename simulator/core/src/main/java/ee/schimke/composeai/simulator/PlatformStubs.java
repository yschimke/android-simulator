package ee.schimke.composeai.simulator;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * A stand-in for a platform class nothing provides: not the APK, not the simulated SDK, and not
 * the {@code android.jar} of any platform installed.
 *
 * <p>Apps reference platform classes newer than the device behind {@code SDK_INT} checks. ART
 * leaves such a reference unresolved until the guarded code runs; the JVM's verifier resolves some
 * of them when it links the referencing class, and a class it cannot find fails that whole class
 * with {@code NoClassDefFoundError}, guard or no guard. The {@code android.jar} stub answers the
 * verifier when a platform new enough is installed. This answers it when none is: an app built
 * against API 37 on a machine with only {@code android-36}.
 *
 * <p>The verifier asks two things of a class it loads, and the name is all there is to answer
 * from:
 *
 * <ul>
 *   <li>a {@code catch} type must be a {@code Throwable}, so a name ending {@code Exception} or
 *       {@code Error} is a class extending {@code RuntimeException} or {@code Error}. An unchecked
 *       exception is assignable wherever an {@code Exception} or {@code Throwable} is expected,
 *       which a guess of {@code Exception} would not be for {@code RuntimeException};
 *   <li>a value assigned to the type must be a subclass of it, unless the type is an interface,
 *       which the verifier accepts anything for. So every other name is an interface.
 * </ul>
 *
 * <p>The stand-in has no members: guarded code that did run fails with {@code NoSuchMethodError}
 * or {@code IncompatibleClassChangeError} at the call, as it would have failed with {@code
 * NoClassDefFoundError} without it.
 */
public final class PlatformStubs {

  private PlatformStubs() {}

  /**
   * Namespaces under {@code android/} that libraries own, not the platform. An app without them
   * does not have them, and code probing for one by name must still be told so.
   */
  private static final String[] LIBRARY_NAMESPACES = {
    "android/support/", "android/arch/", "android/databinding/",
  };

  /** Whether a class named [internalName] that nothing provides gets a stand-in. */
  public static boolean covers(String internalName) {
    if (!internalName.startsWith("android/")) return false;
    for (String library : LIBRARY_NAMESPACES) {
      if (internalName.startsWith(library)) return false;
    }
    return true;
  }

  /**
   * The superclass of the stand-in for [internalName], or null when it is an interface or gets no
   * stand-in at all.
   */
  public static String superclass(String internalName) {
    if (!covers(internalName)) return null;
    if (internalName.endsWith("Exception")) return "java/lang/RuntimeException";
    if (internalName.endsWith("Error")) return "java/lang/Error";
    return null;
  }

  /** The stand-in's class file, or null when [internalName] gets none. */
  public static byte[] synthesize(String internalName) {
    if (!covers(internalName)) return null;
    String superclass = superclass(internalName);
    ClassWriter writer = new ClassWriter(0);
    if (superclass != null) {
      writer.visit(
          Opcodes.V1_8,
          Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
          internalName,
          null,
          superclass,
          null);
    } else {
      writer.visit(
          Opcodes.V1_8,
          Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
          internalName,
          null,
          "java/lang/Object",
          null);
    }
    writer.visitEnd();
    return writer.toByteArray();
  }
}

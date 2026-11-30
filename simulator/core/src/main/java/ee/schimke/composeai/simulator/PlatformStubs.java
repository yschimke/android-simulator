package ee.schimke.composeai.simulator;

import java.nio.charset.StandardCharsets;
import java.util.Set;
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
 * <p>Only a class the app's own code names gets one ({@link #collectReferences}). A name that is
 * merely asked for must stay missing: {@code LayoutInflater} finds {@code <ViewStub>} by trying
 * {@code android.widget.ViewStub} first and taking the {@code ClassNotFoundException}.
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

  private static final byte[] PREFIX = "android/".getBytes(StandardCharsets.US_ASCII);

  /**
   * Adds to [out] each {@code android/…} class the class file [bytes] names: as a class constant
   * (a {@code catch} type, an owner, a cast) or inside a descriptor (a parameter's type). Those
   * are what linking it can ask a class loader for; a name the code only holds as a string, to
   * probe with {@code Class.forName}, is dotted and is not one of them.
   */
  public static void collectReferences(byte[] bytes, Set<String> out) {
    try {
      if (bytes.length < 10) return;
      int count = u2(bytes, 8);
      int at = 10;
      for (int i = 1; i < count; i++) {
        switch (bytes[at]) {
          case 1: // Utf8
            int length = u2(bytes, at + 1);
            collectNames(bytes, at + 3, length, out);
            at += 3 + length;
            break;
          case 5: // Long
          case 6: // Double
            at += 9;
            i++;
            break;
          case 7: // Class
          case 8: // String
          case 16: // MethodType
          case 19: // Module
          case 20: // Package
            at += 3;
            break;
          case 15: // MethodHandle
            at += 4;
            break;
          default: // Integer, Float, the member refs, NameAndType, Dynamic, InvokeDynamic
            at += 5;
        }
      }
    } catch (ArrayIndexOutOfBoundsException e) {
      // Not a class file this understands: it names nothing.
    }
  }

  private static int u2(byte[] bytes, int at) {
    return ((bytes[at] & 0xff) << 8) | (bytes[at + 1] & 0xff);
  }

  /** The class names in one constant: the whole of it, or each {@code L…;} of a descriptor. */
  private static void collectNames(byte[] bytes, int start, int length, Set<String> out) {
    int end = start + length;
    if (startsWithPrefix(bytes, start, end) && isName(bytes, start, end)) {
      out.add(new String(bytes, start, length, StandardCharsets.UTF_8));
      return;
    }
    for (int at = start; at < end; at++) {
      if (bytes[at] != 'L' || !startsWithPrefix(bytes, at + 1, end)) continue;
      int semicolon = at + 1;
      while (semicolon < end && bytes[semicolon] != ';') semicolon++;
      if (semicolon == end) return;
      if (isName(bytes, at + 1, semicolon)) {
        out.add(new String(bytes, at + 1, semicolon - at - 1, StandardCharsets.UTF_8));
      }
      at = semicolon;
    }
  }

  private static boolean startsWithPrefix(byte[] bytes, int start, int end) {
    if (end - start <= PREFIX.length) return false;
    for (int i = 0; i < PREFIX.length; i++) {
      if (bytes[start + i] != PREFIX[i]) return false;
    }
    return true;
  }

  /** Whether the bytes could be an internal name: nothing a descriptor or a sentence has. */
  private static boolean isName(byte[] bytes, int start, int end) {
    for (int at = start; at < end; at++) {
      byte b = bytes[at];
      if (b == ';' || b == '(' || b == ')' || b == '[' || b == '.' || b == ' ' || b == '<') {
        return false;
      }
    }
    return true;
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

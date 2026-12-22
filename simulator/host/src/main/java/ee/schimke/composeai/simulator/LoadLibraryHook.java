package ee.schimke.composeai.simulator;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Sends the app's own {@code System} and {@code Runtime} library calls to {@link ElfLibraries}, in
 * a launch that has the ELF loader ({@link ElfLibraries#PROPERTY}). The JVM's own load ends in the
 * host's dynamic linker, which on a Mac can never take an Android library, and offers nothing to
 * hook there. Any other launch reads the app's classes as they are.
 *
 * <p>Runs in the sandbox's class loader, outside the sandbox. A call by reflection or a method
 * reference is not seen.
 */
public final class LoadLibraryHook {

  private static final String TARGET = "ee/schimke/composeai/simulator/ElfLibraries";

  /** Constant-pool text that a class making one of the calls has: a cheap no for the rest. */
  private static final byte[][] NAMES = {
    utf8("loadLibrary"), utf8("mapLibraryName"), utf8("load"),
  };

  private LoadLibraryHook() {}

  /** Whether this launch has the ELF loader. */
  public static boolean active() {
    return ElfLibraries.active();
  }

  /** [bytes] with its library calls redirected, or [bytes] itself when it makes none. */
  public static byte[] rewrite(byte[] bytes) {
    boolean may = false;
    for (byte[] name : NAMES) may |= contains(bytes, name);
    if (!may) return bytes;
    ClassReader reader = new ClassReader(bytes);
    // Each call becomes a static one taking what it took, so the stack and frames stay as they are.
    ClassWriter writer = new ClassWriter(reader, 0);
    boolean[] changed = {false};
    reader.accept(
        new ClassVisitor(Opcodes.ASM9, writer) {
          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            return new MethodVisitor(
                Opcodes.ASM9,
                super.visitMethod(access, name, descriptor, signature, exceptions)) {
              @Override
              public void visitMethodInsn(
                  int opcode, String owner, String method, String type, boolean isInterface) {
                String redirected = redirect(owner, method, type);
                if (redirected == null) {
                  super.visitMethodInsn(opcode, owner, method, type, isInterface);
                  return;
                }
                changed[0] = true;
                super.visitMethodInsn(Opcodes.INVOKESTATIC, TARGET, method, redirected, false);
              }
            };
          }
        },
        0);
    return changed[0] ? writer.toByteArray() : bytes;
  }

  /** The descriptor of {@link ElfLibraries}' method for a call, or null for one it leaves alone. */
  private static String redirect(String owner, String method, String type) {
    if (owner.equals("java/lang/System")) {
      boolean load = method.equals("loadLibrary") || method.equals("load");
      if (load && type.equals("(Ljava/lang/String;)V")) return type;
      if (method.equals("mapLibraryName") && type.equals("(Ljava/lang/String;)Ljava/lang/String;")) {
        return type;
      }
    }
    if (owner.equals("java/lang/Runtime")
        && (method.equals("loadLibrary") || method.equals("load"))
        && type.equals("(Ljava/lang/String;)V")) {
      return "(Ljava/lang/Runtime;Ljava/lang/String;)V";
    }
    return null;
  }

  /** A CONSTANT_Utf8 entry holding [text]. */
  private static byte[] utf8(String text) {
    byte[] entry = new byte[text.length() + 3];
    entry[0] = 1;
    entry[2] = (byte) text.length();
    for (int i = 0; i < text.length(); i++) entry[i + 3] = (byte) text.charAt(i);
    return entry;
  }

  private static boolean contains(byte[] bytes, byte[] sought) {
    outer:
    for (int i = 0; i <= bytes.length - sought.length; i++) {
      for (int j = 0; j < sought.length; j++) {
        if (bytes[i + j] != sought[j]) continue outer;
      }
      return true;
    }
    return false;
  }
}

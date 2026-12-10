package ee.schimke.composeai.simulator.net;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Class-load hook on Room's {@code androidx.room.InvalidationTracker}: each constructor, as it
 * returns, hands the new tracker to {@link
 * ee.schimke.composeai.simulator.inspect.RoomTrackers#track}, so the {@code db} command can make
 * Room's observed queries re-run after it writes. Nothing else changes; a class that cannot be
 * rewritten is left as it is, and an app without Room (or whose R8 renamed the class) never loads
 * one.
 */
public final class RoomHook {

  public static final String INVALIDATION_TRACKER = "androidx/room/InvalidationTracker";
  private static final String REGISTRY = "ee/schimke/composeai/simulator/inspect/RoomTrackers";

  private RoomHook() {}

  public static boolean wants(String classResName) {
    return classResName.equals(INVALIDATION_TRACKER + ".class");
  }

  public static byte[] rewrite(byte[] bytes) {
    try {
      ClassReader reader = new ClassReader(bytes);
      ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
      reader.accept(
          new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
              MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
              if (!"<init>".equals(name)) return mv;
              return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public void visitInsn(int opcode) {
                  if (opcode == Opcodes.RETURN) {
                    super.visitVarInsn(Opcodes.ALOAD, 0);
                    super.visitMethodInsn(
                        Opcodes.INVOKESTATIC, REGISTRY, "track", "(Ljava/lang/Object;)V", false);
                  }
                  super.visitInsn(opcode);
                }
              };
            }
          },
          0);
      return writer.toByteArray();
    } catch (RuntimeException e) {
      return bytes;
    }
  }
}

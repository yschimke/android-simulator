package ee.schimke.composeai.simulator.net;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Class-load ASM hook on {@code androidx.datastore.core.DataStoreFactory} that captures each
 * created {@code DataStore}, its {@code Serializer}, and its {@code produceFile} lambda into {@link
 * ee.schimke.composeai.simulator.inspect.DataStoreRegistry}.
 *
 * <p>Zero overhead for apps without Jetpack DataStore; never modifies return values or control
 * flow.
 */
public final class DataStoreHook {

  public static final String DATASTORE_FACTORY = "androidx/datastore/core/DataStoreFactory";
  private static final String SERIALIZER_DESC = "Landroidx/datastore/core/Serializer;";
  private static final String FUNCTION0_DESC = "Lkotlin/jvm/functions/Function0;";
  private static final String REGISTRY =
      "ee/schimke/composeai/simulator/inspect/DataStoreRegistry";
  private static final String ON_CREATE_DESC =
      "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V";

  private DataStoreHook() {}

  public static boolean wants(String classResName) {
    return classResName.equals(DATASTORE_FACTORY + ".class");
  }

  public static byte[] rewrite(byte[] bytes) {
    try {
      ClassReader reader = new ClassReader(bytes);
      ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
      boolean[] modified = new boolean[1];
      reader.accept(
          new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
              MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
              if (!"create".equals(name)) return mv;
              Type[] args = Type.getArgumentTypes(descriptor);
              boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
              int serializerSlot = -1;
              int produceFileSlot = -1;
              int slot = isStatic ? 0 : 1;
              for (Type arg : args) {
                if (SERIALIZER_DESC.equals(arg.getDescriptor())) serializerSlot = slot;
                if (FUNCTION0_DESC.equals(arg.getDescriptor())) produceFileSlot = slot;
                slot += arg.getSize();
              }
              if (serializerSlot < 0 || produceFileSlot < 0) return mv;
              modified[0] = true;
              final int sSlot = serializerSlot;
              final int pSlot = produceFileSlot;
              return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public void visitInsn(int opcode) {
                  if (opcode == Opcodes.ARETURN) {
                    // Stack: [DataStore] -> dup, push serializer & produceFile, call registry
                    super.visitInsn(Opcodes.DUP);
                    super.visitVarInsn(Opcodes.ALOAD, sSlot);
                    super.visitVarInsn(Opcodes.ALOAD, pSlot);
                    super.visitMethodInsn(
                        Opcodes.INVOKESTATIC, REGISTRY, "onFactoryCreate", ON_CREATE_DESC, false);
                  }
                  super.visitInsn(opcode);
                }
              };
            }
          },
          0);
      return modified[0] ? writer.toByteArray() : bytes;
    } catch (RuntimeException e) {
      return bytes;
    }
  }
}

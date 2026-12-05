package ee.schimke.composeai.simulator.net;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Class-load ASM hook that neutralizes OkHttp's {@code CertificatePinner.check(...)} when {@link
 * HttpMitmProxy} is active, allowing pinned OkHttp clients to connect through the simulator's
 * ephemeral MITM CA.
 *
 * <p>No-op unless MITM is running or {@value HttpMitmProxy#ENABLED_PROPERTY} is {@code true}.
 */
public final class CertificatePinnerHook {

  public static final String CERTIFICATE_PINNER = "okhttp3/CertificatePinner";

  private CertificatePinnerHook() {}

  public static boolean wants(String classResName) {
    if (!classResName.equals(CERTIFICATE_PINNER + ".class")) return false;
    return HttpMitmProxy.isRunning() || Boolean.getBoolean(HttpMitmProxy.ENABLED_PROPERTY);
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
              if ((name.equals("check") || name.equals("check$okhttp"))
                  && descriptor.endsWith(")V")) {
                return new MethodVisitor(Opcodes.ASM9, mv) {
                  @Override
                  public void visitCode() {
                    super.visitCode();
                    super.visitInsn(Opcodes.RETURN);
                  }
                };
              }
              return mv;
            }
          },
          0);
      return writer.toByteArray();
    } catch (RuntimeException e) {
      return bytes;
    }
  }
}

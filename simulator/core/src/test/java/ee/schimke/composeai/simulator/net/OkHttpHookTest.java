package ee.schimke.composeai.simulator.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import org.junit.After;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public class OkHttpHookTest {

  @After
  public void clearStatus() {
    System.clearProperty(OkHttpHook.STATUS_PROPERTY);
    System.clearProperty(OkHttpHook.ENABLED_PROPERTY);
  }

  static byte[] classBytes(String internalName) throws IOException {
    try (InputStream in =
        OkHttpHookTest.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
      return in.readAllBytes();
    }
  }

  @Test
  public void readsOkHttp5sVersionFromItsStaticInitialiser() throws IOException {
    String version = OkHttpHook.version(classBytes(OkHttpHook.OKHTTP_VERSION_CLASS));
    assertEquals(version, 5, OkHttpHook.major(version));
  }

  @Test
  public void rewritesOkHttp5sOneNetworkInterceptorsRead() throws IOException {
    byte[] realCall = classBytes(OkHttpHook.REAL_CALL);
    byte[] rewritten = OkHttpHook.rewrite(realCall, classBytes(OkHttpHook.OKHTTP_VERSION_CLASS));
    assertNotSame(realCall, rewritten);
    assertTrue(
        System.getProperty(OkHttpHook.STATUS_PROPERTY),
        System.getProperty(OkHttpHook.STATUS_PROPERTY).startsWith("hooked 5."));
    assertEquals(0, inspectorCalls(realCall));
    assertEquals(1, inspectorCalls(rewritten));
  }

  @Test
  public void leavesOkHttp4Alone() throws IOException {
    byte[] realCall = classBytes(OkHttpHook.REAL_CALL);
    assertSame(realCall, OkHttpHook.rewrite(realCall, versionClass("4.12.0")));
    assertEquals(
        "skipped: OkHttp 4.12.0 (the inspector needs 5)",
        System.getProperty(OkHttpHook.STATUS_PROPERTY));
  }

  @Test
  public void leavesAnOkHttpWithNoVersionAlone() throws IOException {
    byte[] realCall = classBytes(OkHttpHook.REAL_CALL);
    assertSame(realCall, OkHttpHook.rewrite(realCall, null));
    assertTrue(System.getProperty(OkHttpHook.STATUS_PROPERTY).startsWith("skipped: no okhttp3"));
  }

  @Test
  public void leavesAnUnexpectedChainAlone() {
    byte[] other = versionClass("ignored"); // no chain method at all
    assertSame(other, OkHttpHook.rewrite(other, versionClass("5.0.0")));
    assertEquals(
        "skipped: OkHttp 5.0.0: 0 networkInterceptors() reads in "
            + "getResponseWithInterceptorChain$okhttp",
        System.getProperty(OkHttpHook.STATUS_PROPERTY));
  }

  @Test
  public void offersOnlyRealCallAndCanBeTurnedOff() {
    assertTrue(OkHttpHook.wants("okhttp3/internal/connection/RealCall.class"));
    assertTrue(!OkHttpHook.wants("okhttp3/OkHttpClient.class"));
    System.setProperty(OkHttpHook.ENABLED_PROPERTY, "false");
    assertTrue(!OkHttpHook.wants("okhttp3/internal/connection/RealCall.class"));
  }

  @Test
  public void majorVersions() {
    assertEquals(5, OkHttpHook.major("5.0.0-alpha.14"));
    assertEquals(12, OkHttpHook.major("12.1"));
    assertEquals(-1, OkHttpHook.major("x"));
    assertNull(OkHttpHook.version(new byte[] {1, 2, 3}));
  }

  /** {@code okhttp3/OkHttp} as Kotlin compiles it: {@code VERSION} stored by {@code <clinit>}. */
  static byte[] versionClass(String version) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(
        Opcodes.V1_8,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
        "okhttp3/OkHttp",
        null,
        "java/lang/Object",
        null);
    cw.visitField(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
            "VERSION",
            "Ljava/lang/String;",
            null,
            null)
        .visitEnd();
    MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
    clinit.visitCode();
    clinit.visitLdcInsn(version);
    clinit.visitFieldInsn(Opcodes.PUTSTATIC, "okhttp3/OkHttp", "VERSION", "Ljava/lang/String;");
    clinit.visitInsn(Opcodes.RETURN);
    clinit.visitMaxs(0, 0);
    clinit.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static int inspectorCalls(byte[] bytes) {
    int[] count = new int[1];
    new ClassReader(bytes)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                return new MethodVisitor(Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int op, String owner, String name, String desc, boolean itf) {
                    if (op == Opcodes.INVOKESTATIC && OkHttpHook.INSPECTOR.equals(owner))
                      count[0]++;
                  }
                };
              }
            },
            0);
    return count[0];
  }
}

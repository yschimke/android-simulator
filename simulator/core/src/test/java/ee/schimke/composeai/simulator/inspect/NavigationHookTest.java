package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public class NavigationHookTest {

  @After
  public void clearProperties() {
    System.clearProperty(NavigationHook.STATUS_PROPERTY);
    System.clearProperty(NavigationHook.ENABLED_PROPERTY);
  }

  @Test
  public void rewritesNavControllerContextConstructor() {
    byte[] original = navControllerClass(true);
    byte[] rewritten = NavigationHook.rewrite(original);
    assertNotSame(original, rewritten);
    assertEquals("hooked", System.getProperty(NavigationHook.STATUS_PROPERTY));
    assertEquals(0, registerCalls(original));
    assertEquals(1, registerCalls(rewritten));
  }

  @Test
  public void skipsWhenExpectedConstructorMissing() {
    byte[] original = navControllerClass(false);
    assertSame(original, NavigationHook.rewrite(original));
    assertTrue(
        System.getProperty(NavigationHook.STATUS_PROPERTY),
        System.getProperty(NavigationHook.STATUS_PROPERTY).startsWith("skipped: no <init>"));
  }

  @Test
  public void skipsInvalidBytecodeWithoutThrowing() {
    byte[] broken = new byte[] {1, 2, 3};
    assertSame(broken, NavigationHook.rewrite(broken));
    assertTrue(System.getProperty(NavigationHook.STATUS_PROPERTY).startsWith("skipped:"));
  }

  @Test
  public void wantsOnlyNavControllerAndRespectsDisableProperty() {
    assertTrue(NavigationHook.wants("androidx/navigation/NavController.class"));
    assertFalse(NavigationHook.wants("androidx/navigation/NavGraph.class"));
    System.setProperty(NavigationHook.ENABLED_PROPERTY, "false");
    assertFalse(NavigationHook.wants("androidx/navigation/NavController.class"));
  }

  private static byte[] navControllerClass(boolean withContextCtor) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(
        Opcodes.V1_8,
        Opcodes.ACC_PUBLIC,
        NavigationHook.NAV_CONTROLLER,
        null,
        "java/lang/Object",
        null);
    String desc = withContextCtor ? "(Landroid/content/Context;)V" : "()V";
    MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", desc, null, null);
    mv.visitCode();
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    mv.visitInsn(Opcodes.RETURN);
    mv.visitMaxs(1, withContextCtor ? 2 : 1);
    mv.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static int registerCalls(byte[] bytecode) {
    int[] count = new int[1];
    new ClassReader(bytecode)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String desc, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int op, String owner, String mName, String mDesc, boolean itf) {
                    if (op == Opcodes.INVOKESTATIC
                        && NavigationHook.INSPECTOR.equals(owner)
                        && NavigationHook.REGISTER_METHOD.equals(mName)
                        && NavigationHook.REGISTER_DESC.equals(mDesc)) {
                      count[0]++;
                    }
                  }
                };
              }
            },
            0);
    return count[0];
  }
}

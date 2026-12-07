package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public class HeadlessUiTest {

  @After
  public void clearProperties() {
    System.clearProperty(HeadlessUi.STATUS_PROPERTY);
    System.clearProperty(HeadlessUi.ENABLED_PROPERTY);
  }

  @Test
  public void robolectricsSimulatorStoresWhatHeadlessUiAnswers() throws IOException {
    byte[] original = simulatorClass();
    byte[] rewritten = HeadlessUi.rewrite(original);
    assertNotSame(original, rewritten);
    assertEquals("hooked", System.getProperty(HeadlessUi.STATUS_PROPERTY));
    assertEquals(List.of(), helperCalls(original));
    // The listener goes through the helper, is cast back, and is stored over itself.
    assertEquals(
        List.of(
            "INVOKESTATIC " + HeadlessUi.HELPER + "." + HeadlessUi.HELPER_METHOD,
            "CHECKCAST " + HeadlessUi.SWING_FRAME_LISTENER,
            "ASTORE"),
        helperCalls(rewritten));
  }

  @Test
  public void headlessDropsTheListenerAndAWindowKeepsIt() {
    Object listener = new Object();
    assertNull(HeadlessUi.frameListener(listener, true));
    assertSame(listener, HeadlessUi.frameListener(listener, false));
  }

  @Test
  public void leavesBytecodeItCannotReadAlone() {
    byte[] broken = {1, 2, 3};
    assertSame(broken, HeadlessUi.rewrite(broken));
    assertTrue(System.getProperty(HeadlessUi.STATUS_PROPERTY).startsWith("skipped:"));
  }

  @Test
  public void wantsOnlyTheSimulatorUnlessTurnedOff() {
    assertTrue(HeadlessUi.wants("org/robolectric/simulator/Simulator.class"));
    assertFalse(HeadlessUi.wants("org/robolectric/simulator/SwingFrameListener.class"));
    System.setProperty(HeadlessUi.ENABLED_PROPERTY, "false");
    assertFalse(HeadlessUi.wants("org/robolectric/simulator/Simulator.class"));
  }

  private static byte[] simulatorClass() throws IOException {
    try (InputStream in =
        HeadlessUiTest.class.getClassLoader().getResourceAsStream(HeadlessUi.SIMULATOR + ".class")) {
      return in.readAllBytes();
    }
  }

  /** In startUi, the helper's call and the two instructions after it. */
  private static List<String> helperCalls(byte[] bytecode) {
    List<String> seen = new ArrayList<>();
    new ClassReader(bytecode)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String desc, String signature, String[] exceptions) {
                if (!HeadlessUi.START_UI.equals(name)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                  int after = -1;

                  @Override
                  public void visitMethodInsn(
                      int opcode, String owner, String name, String desc, boolean isInterface) {
                    if (owner.equals(HeadlessUi.HELPER)) {
                      seen.add("INVOKESTATIC " + owner + "." + name);
                      after = 2;
                    }
                  }

                  @Override
                  public void visitTypeInsn(int opcode, String type) {
                    if (after-- > 0) seen.add("CHECKCAST " + type);
                  }

                  @Override
                  public void visitVarInsn(int opcode, int slot) {
                    if (after-- > 0 && opcode == Opcodes.ASTORE) seen.add("ASTORE");
                  }
                };
              }
            },
            0);
    return seen;
  }
}

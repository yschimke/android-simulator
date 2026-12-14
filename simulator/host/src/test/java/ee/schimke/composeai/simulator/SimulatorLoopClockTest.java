package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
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

public class SimulatorLoopClockTest {

  @After
  public void clearProperties() {
    System.clearProperty(SimulatorLoopClock.STATUS_PROPERTY);
  }

  @Test
  public void robolectricsLoopReadsTheHostsClock() throws IOException {
    byte[] original = simulatorClass();
    List<String> before = clockCalls(original);
    assertFalse(before.isEmpty());
    assertTrue(before.stream().allMatch("java/lang/System.nanoTime"::equals));

    byte[] rewritten = SimulatorLoopClock.rewrite(original);

    assertNotSame(original, rewritten);
    assertTrue(SimulatorLoopClock.hooked());
    List<String> after = clockCalls(rewritten);
    assertEquals(before.size(), after.size());
    assertTrue(after.stream().allMatch((SimulatorLoopClock.HOST_CLOCK + ".nanos")::equals));
  }

  @Test
  public void bothRewritesApplyTogether() throws IOException {
    byte[] both = SimulatorLoopClock.rewrite(HeadlessUi.rewrite(simulatorClass()));
    assertEquals("hooked", System.getProperty(HeadlessUi.STATUS_PROPERTY));
    assertTrue(SimulatorLoopClock.hooked());
    assertFalse(clockCalls(both).contains("java/lang/System.nanoTime"));
    System.clearProperty(HeadlessUi.STATUS_PROPERTY);
  }

  @Test
  public void leavesBytecodeItCannotReadAlone() {
    byte[] broken = {1, 2, 3};
    assertSame(broken, SimulatorLoopClock.rewrite(broken));
    assertFalse(SimulatorLoopClock.hooked());
    assertTrue(System.getProperty(SimulatorLoopClock.STATUS_PROPERTY).startsWith("skipped:"));
  }

  @Test
  public void wantsOnlyTheSimulator() {
    assertTrue(SimulatorLoopClock.wants("org/robolectric/simulator/Simulator.class"));
    assertFalse(SimulatorLoopClock.wants("org/robolectric/simulator/SwingFrameListener.class"));
  }

  private static byte[] simulatorClass() throws IOException {
    try (InputStream in =
        SimulatorLoopClockTest.class
            .getClassLoader()
            .getResourceAsStream(SimulatorLoopClock.SIMULATOR + ".class")) {
      return in.readAllBytes();
    }
  }

  /** The clock reads in {@code loop}, as {@code owner.name}. */
  private static List<String> clockCalls(byte[] bytecode) {
    List<String> seen = new ArrayList<>();
    new ClassReader(bytecode)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String desc, String signature, String[] exceptions) {
                if (!SimulatorLoopClock.LOOP.equals(name)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int opcode, String owner, String name, String desc, boolean isInterface) {
                    if (name.equals("nanoTime") || name.equals("nanos")) {
                      seen.add(owner + "." + name);
                    }
                  }
                };
              }
            },
            0);
    return seen;
  }
}

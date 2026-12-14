package ee.schimke.composeai.simulator;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Times Robolectric's simulator loop by the host's clock. {@code Simulator.loop} moves the
 * simulated clock by the real time each turn takes, measured with {@code System.nanoTime()}; but
 * {@code Simulator} runs inside the sandbox, whose class loader turns that call into the simulated
 * clock. So the loop never moved the clock by itself, and moved it again by whatever had moved it
 * during a turn: {@link SimulatorControl}'s catch-up, a main-thread {@code SystemClock.sleep}. Each
 * catch-up counted twice, and the first composition of a new screen (0.9 s) left the main looper's
 * clock 0.9 s ahead of real time, so an app's {@code withTimeout} on the main dispatcher expired
 * before real I/O it raced, as it would not on a device.
 *
 * <p>The rewrite calls {@code HostClock.nanos()} where {@code loop} called {@code
 * System.nanoTime()}: {@code HostClock}'s package is outside the sandbox, so it reads the host's
 * clock. What it did is published as {@link #STATUS_PROPERTY}; {@link SimulatorControl} keeps its
 * own catch-up only when the loop is not hooked.
 */
public final class SimulatorLoopClock {

  static final String SIMULATOR = "org/robolectric/simulator/Simulator";
  static final String LOOP = "loop";
  static final String HOST_CLOCK = "ee/schimke/composeai/simulator/net/HostClock";

  /** {@code hooked}, or {@code skipped: <why>}; absent before {@code Simulator} loads. */
  public static final String STATUS_PROPERTY = "composeai.simulator.loopClock";

  private SimulatorLoopClock() {}

  /** Whether the class loader should offer [classResName] to {@link #rewrite}. */
  public static boolean wants(String classResName) {
    return classResName.equals(SIMULATOR + ".class");
  }

  /** Whether the loop has been hooked, so it keeps the simulated clock to real time itself. */
  static boolean hooked() {
    return "hooked".equals(System.getProperty(STATUS_PROPERTY));
  }

  /**
   * [simulator] with {@code loop}'s {@code System.nanoTime()} calls made to {@code
   * HostClock.nanos()}, or [simulator] itself when it has none. Never throws.
   */
  public static byte[] rewrite(byte[] simulator) {
    if (simulator == null || simulator.length == 0) return skip(simulator, "empty class bytes");
    try {
      int[] sites = new int[1];
      ClassReader reader = new ClassReader(simulator);
      // One invokestatic for another of the same shape: the stack and its frames are unchanged.
      ClassWriter writer = new ClassWriter(reader, 0);
      reader.accept(
          new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                int access, String name, String desc, String signature, String[] exceptions) {
              MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
              if (!LOOP.equals(name) || !"()V".equals(desc)) return mv;
              return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public void visitMethodInsn(
                    int opcode, String owner, String name, String desc, boolean isInterface) {
                  if (opcode == Opcodes.INVOKESTATIC
                      && "java/lang/System".equals(owner)
                      && "nanoTime".equals(name)
                      && "()J".equals(desc)) {
                    sites[0]++;
                    super.visitMethodInsn(opcode, HOST_CLOCK, "nanos", "()J", false);
                    return;
                  }
                  super.visitMethodInsn(opcode, owner, name, desc, isInterface);
                }
              };
            }
          },
          0);
      if (sites[0] == 0) return skip(simulator, "no System.nanoTime() in Simulator.loop");
      System.setProperty(STATUS_PROPERTY, "hooked");
      return writer.toByteArray();
    } catch (RuntimeException e) {
      return skip(simulator, String.valueOf(e));
    }
  }

  private static byte[] skip(byte[] bytes, String why) {
    System.setProperty(STATUS_PROPERTY, "skipped: " + why);
    return bytes;
  }
}

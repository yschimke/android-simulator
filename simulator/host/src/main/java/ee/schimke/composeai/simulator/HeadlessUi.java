package ee.schimke.composeai.simulator;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Keeps a headless simulator off Swing. Robolectric's {@code Simulator.startUi} always adds its
 * {@code SwingFrameListener}, headless or not: the listener builds a {@code SimulatorPanel} on the
 * AWT event thread (Swing's start-up, at launch), and Robolectric's {@code ScreenUpdateHandler}
 * then takes a screenshot after every draw and copies it into that panel, which no window shows.
 *
 * <p>The rewrite drops the listener when the simulator is headless: {@code startUi} stores {@link
 * #frameListener}'s answer over the listener it just built. With no other listener Robolectric
 * makes no {@code ScreenUpdateHandler} at all, so nothing is captured per draw. A desktop launch
 * ({@code android-simulator --desktop}) records video into {@code FrameStream}, whose listener
 * stays, so its frames keep coming. A launch with a window ({@code --window}) is not headless and
 * keeps Robolectric's window as it was.
 *
 * <p>Runs in the sandbox's class loader, outside the sandbox (excluded from acquisition in {@code
 * SimulatorSandbox}): one copy, which the rewritten {@code Simulator} inside calls. What it decided
 * is published as {@link #STATUS_PROPERTY}.
 */
public final class HeadlessUi {

  /** The class whose {@code startUi} is rewritten. */
  static final String SIMULATOR = "org/robolectric/simulator/Simulator";

  static final String SWING_FRAME_LISTENER = "org/robolectric/simulator/SwingFrameListener";
  static final String START_UI = "startUi";
  static final String START_UI_DESC = "(III)V";
  static final String HELPER = "ee/schimke/composeai/simulator/HeadlessUi";
  static final String HELPER_METHOD = "frameListener";
  static final String HELPER_DESC = "(Ljava/lang/Object;Z)Ljava/lang/Object;";

  /** {@code hooked}, or {@code skipped: <why>}; absent before {@code Simulator} loads. */
  public static final String STATUS_PROPERTY = "composeai.simulator.headlessUi";

  /** {@code false} keeps Robolectric's Swing listener when headless too. */
  public static final String ENABLED_PROPERTY = "composeai.simulator.headlessUi.enabled";

  private HeadlessUi() {}

  /** Whether the class loader should offer [classResName] to {@link #rewrite}. */
  public static boolean wants(String classResName) {
    return classResName.equals(SIMULATOR + ".class")
        && !"false".equals(System.getProperty(ENABLED_PROPERTY));
  }

  /**
   * Called by the rewritten {@code Simulator.startUi}: the Swing listener it built, or null when
   * the simulator is headless, which Robolectric's {@code ScreenUpdateHandler.create} leaves out.
   */
  public static Object frameListener(Object swingListener, boolean headless) {
    return headless ? null : swingListener;
  }

  /**
   * [simulator] with {@code startUi} passing its Swing listener through {@link #frameListener}, or
   * [simulator] itself when the bytecode is not the shape expected. Never throws.
   */
  public static byte[] rewrite(byte[] simulator) {
    if (simulator == null || simulator.length == 0) return skip(simulator, "empty class bytes");
    try {
      int[] sites = new int[1];
      ClassReader reader = new ClassReader(simulator);
      // Straight-line code after the listener's store, no branch: the stack map frames stay valid
      // (the local keeps its SwingFrameListener type; null passes the checkcast).
      ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
      reader.accept(new Rewriter(writer, sites), 0);
      if (sites[0] != 1) {
        return skip(simulator, sites[0] + " SwingFrameListener stores in startUi, not 1");
      }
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

  private static final class Rewriter extends ClassVisitor {
    private final int[] sites;

    Rewriter(ClassVisitor delegate, int[] sites) {
      super(Opcodes.ASM9, delegate);
      this.sites = sites;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String desc, String signature, String[] exceptions) {
      MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
      if (!START_UI.equals(name) || !START_UI_DESC.equals(desc)) return mv;
      return new MethodVisitor(Opcodes.ASM9, mv) {
        /** Set between the listener's constructor call and the store that follows it. */
        private boolean built;

        @Override
        public void visitMethodInsn(
            int opcode, String owner, String name, String desc, boolean isInterface) {
          super.visitMethodInsn(opcode, owner, name, desc, isInterface);
          built =
              opcode == Opcodes.INVOKESPECIAL
                  && SWING_FRAME_LISTENER.equals(owner)
                  && "<init>".equals(name);
        }

        @Override
        public void visitVarInsn(int opcode, int slot) {
          super.visitVarInsn(opcode, slot);
          if (!built || opcode != Opcodes.ASTORE) {
            built = false;
            return;
          }
          built = false;
          super.visitVarInsn(Opcodes.ALOAD, slot);
          super.visitVarInsn(Opcodes.ALOAD, 0);
          super.visitFieldInsn(Opcodes.GETFIELD, SIMULATOR, "headless", "Z");
          super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, HELPER_METHOD, HELPER_DESC, false);
          super.visitTypeInsn(Opcodes.CHECKCAST, SWING_FRAME_LISTENER);
          super.visitVarInsn(Opcodes.ASTORE, slot);
          sites[0]++;
        }

        @Override
        public void visitInsn(int opcode) {
          built = false;
          super.visitInsn(opcode);
        }
      };
    }
  }
}

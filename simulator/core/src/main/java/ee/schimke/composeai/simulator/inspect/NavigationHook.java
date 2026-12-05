package ee.schimke.composeai.simulator.inspect;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The navigation inspector's one rewrite of the app's Jetpack Navigation: {@code
 * NavController.<init>(Context)} notifies {@link #INSPECTOR}'s {@code registerController(Object)}
 * before returning, so both Navigation Compose ({@code rememberNavController()}, which attaches no
 * view tag) and View/Fragment {@code NavHostFragment}s are visible to the {@code navigation}
 * command and {@code navigation} events.
 *
 * <p>A build without Jetpack Navigation, or whose R8 renamed or inlined {@code NavController}, is
 * left byte for byte as it is; the inspector then falls back to view tags, {@code
 * FragmentManager}, and the activity stack.
 *
 * <p>Runs in the sandbox's class loader, outside the sandbox (excluded from acquisition in {@code
 * SimulatorSandbox}), so what it decided is published as the {@link #STATUS_PROPERTY} system
 * property for the inspector inside to report.
 */
public final class NavigationHook {

  /** The class whose constructor is rewritten. */
  public static final String NAV_CONTROLLER = "androidx/navigation/NavController";

  static final String INIT_NAME = "<init>";
  static final String INIT_DESC = "(Landroid/content/Context;)V";

  /** The in-sandbox side, whose static {@code registerController(Object)} the hook calls. */
  public static final String INSPECTOR =
      "ee/schimke/composeai/simulator/inspect/NavigationInspector";

  static final String REGISTER_METHOD = "registerController";
  static final String REGISTER_DESC = "(Ljava/lang/Object;)V";

  /** {@code hooked}, or {@code skipped: <why>}; absent before {@code NavController} loads. */
  public static final String STATUS_PROPERTY = "composeai.simulator.navigationHook";

  /** {@code false} turns the rewrite off. */
  public static final String ENABLED_PROPERTY = "composeai.simulator.navigationHook.enabled";

  private NavigationHook() {}

  /** Whether the class loader should offer [classResName] to {@link #rewrite}. */
  public static boolean wants(String classResName) {
    return classResName.equals(NAV_CONTROLLER + ".class")
        && !"false".equals(System.getProperty(ENABLED_PROPERTY));
  }

  /**
   * [navController] with its {@code (Context)} constructor registering {@code this} with {@link
   * NavigationInspector}, or [navController] itself when the bytecode is not the shape expected.
   * Never throws: a failure leaves the class alone.
   */
  public static byte[] rewrite(byte[] navController) {
    if (navController == null || navController.length == 0) {
      return skip(navController, "empty class bytes");
    }
    try {
      int[] sites = new int[1];
      ClassReader reader = new ClassReader(navController);
      // One ALOAD 0 + INVOKESTATIC before RETURN: no branch targets or frame changes; COMPUTE_MAXS
      // ensures maxStack >= 1 without needing a class hierarchy.
      ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
      reader.accept(new Rewriter(writer, sites), 0);
      if (sites[0] == 0) {
        return skip(navController, "no " + INIT_NAME + INIT_DESC + " return in NavController");
      }
      System.setProperty(STATUS_PROPERTY, "hooked");
      return writer.toByteArray();
    } catch (RuntimeException e) {
      return skip(navController, String.valueOf(e));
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
      if (!INIT_NAME.equals(name) || !INIT_DESC.equals(desc)) return mv;
      return new MethodVisitor(Opcodes.ASM9, mv) {
        @Override
        public void visitInsn(int opcode) {
          if (opcode == Opcodes.RETURN) {
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, INSPECTOR, REGISTER_METHOD, REGISTER_DESC, false);
            sites[0]++;
          }
          super.visitInsn(opcode);
        }
      };
    }
  }
}

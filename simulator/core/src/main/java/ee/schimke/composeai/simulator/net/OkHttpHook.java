package ee.schimke.composeai.simulator.net;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The network inspector's one rewrite of the app's OkHttp, as Android Studio's network inspector
 * hooks it: {@code RealCall.getResponseWithInterceptorChain} reads {@code
 * client.networkInterceptors()} once per call, and that read goes through {@link #INSPECTOR}'s
 * {@code networkInterceptors(List)} instead, which hands back the app's own list with the
 * simulator's after it: the inspector's while recording is on, and one that says when a server
 * refused the simulated sign-in.
 *
 * <p>Only OkHttp 5 is rewritten. The version is read from the APK's own {@code okhttp3.OkHttp}
 * ({@code VERSION}, assigned in its static initialiser); OkHttp 4 and below, a build whose R8
 * renamed or inlined it, and a {@code RealCall} whose chain method is not the one OkHttp 5 has
 * (exactly one {@code networkInterceptors()} read in {@code
 * getResponseWithInterceptorChain$okhttp}) are left byte for byte as they are. The OkHttp client
 * the app sees is never changed: {@code client.networkInterceptors()} elsewhere, and {@code
 * newBuilder()}, read the app's list.
 *
 * <p>Runs in the sandbox's class loader, outside the sandbox (this package is not acquired), so
 * what it decided is published as the {@link #STATUS_PROPERTY} system property for the inspector
 * inside to report.
 */
public final class OkHttpHook {

  /** The class whose chain is rewritten. */
  public static final String REAL_CALL = "okhttp3/internal/connection/RealCall";

  /** Where the version is read from. */
  public static final String OKHTTP_VERSION_CLASS = "okhttp3/OkHttp";

  /** OkHttp 5's chain method: Kotlin's {@code internal} name mangling. */
  static final String CHAIN_METHOD = "getResponseWithInterceptorChain$okhttp";

  static final String CLIENT = "okhttp3/OkHttpClient";
  static final String INTERCEPTORS = "interceptors";
  static final String NETWORK_INTERCEPTORS = "networkInterceptors";
  static final String LIST_GETTER = "()Ljava/util/List;";

  /**
   * The in-sandbox side, whose static {@code interceptors(List): List} and {@code
   * networkInterceptors(List): List} the call reaches.
   */
  public static final String INSPECTOR = "ee/schimke/composeai/simulator/inspect/HttpInspector";

  /** {@code hooked <version>}, or {@code skipped: <why>}; absent before OkHttp loads. */
  public static final String STATUS_PROPERTY = "composeai.simulator.okhttpHook";

  /** {@code false} turns the rewrite off ({@code --no-inspect-network}). */
  public static final String ENABLED_PROPERTY = "composeai.simulator.okhttpHook.enabled";

  /** The oldest major version rewritten. */
  static final int MIN_MAJOR = 5;

  private OkHttpHook() {}

  /** Whether the class loader should offer [classResName] to {@link #rewrite}. */
  public static boolean wants(String classResName) {
    return classResName.equals(REAL_CALL + ".class")
        && !"false".equals(System.getProperty(ENABLED_PROPERTY));
  }

  /**
   * [realCall] with its interceptor chain routed through the inspector, or [realCall] itself when
   * [okHttpVersionClass] (the APK's {@code okhttp3/OkHttp.class}, null when absent) is not OkHttp 5
   * or the bytecode is not the shape expected. Never throws: a failure leaves the class alone.
   */
  public static byte[] rewrite(byte[] realCall, byte[] okHttpVersionClass) {
    String version = okHttpVersionClass == null ? null : version(okHttpVersionClass);
    if (version == null)
      return skip(realCall, "no okhttp3.OkHttp.VERSION (OkHttp 3, or renamed by R8)");
    int major = major(version);
    if (major < MIN_MAJOR) return skip(realCall, "OkHttp " + version + " (the inspector needs 5)");
    try {
      int[] netSites = new int[1];
      int[] appSites = new int[1];
      ClassReader reader = new ClassReader(realCall);
      // One static call is added after each getter, List in and List out: no local, stack depth or
      // frame changes, so the writer copies the rest as it is.
      ClassWriter writer = new ClassWriter(reader, 0);
      reader.accept(new Rewriter(writer, appSites, netSites), 0);
      if (netSites[0] != 1) {
        return skip(
            realCall,
            "OkHttp "
                + version
                + ": "
                + netSites[0]
                + " networkInterceptors() reads in "
                + CHAIN_METHOD);
      }
      if (appSites[0] != 1) {
        return skip(
            realCall,
            "OkHttp " + version + ": " + appSites[0] + " interceptors() reads in " + CHAIN_METHOD);
      }
      System.setProperty(STATUS_PROPERTY, "hooked " + version);
      return writer.toByteArray();
    } catch (RuntimeException e) {
      return skip(realCall, "OkHttp " + version + ": " + e);
    }
  }

  private static byte[] skip(byte[] bytes, String why) {
    System.setProperty(STATUS_PROPERTY, "skipped: " + why);
    return bytes;
  }

  /**
   * {@code okhttp3.OkHttp.VERSION}: a {@code ConstantValue}, or the string its static initialiser
   * stores (how Kotlin's {@code const val} in an {@code object} compiles); null when neither.
   */
  static String version(byte[] okHttpClass) {
    String[] found = new String[1];
    try {
      new ClassReader(okHttpClass)
          .accept(
              new ClassVisitor(Opcodes.ASM9) {
                @Override
                public org.objectweb.asm.FieldVisitor visitField(
                    int access, String name, String desc, String signature, Object value) {
                  if ("VERSION".equals(name) && value instanceof String s) found[0] = s;
                  return null;
                }

                @Override
                public MethodVisitor visitMethod(
                    int access, String name, String desc, String signature, String[] exceptions) {
                  if (!"<clinit>".equals(name) || found[0] != null) return null;
                  return new MethodVisitor(Opcodes.ASM9) {
                    private String lastString;

                    @Override
                    public void visitLdcInsn(Object value) {
                      lastString = value instanceof String s ? s : null;
                    }

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String field, String d) {
                      if (opcode == Opcodes.PUTSTATIC
                          && OKHTTP_VERSION_CLASS.equals(owner)
                          && "VERSION".equals(field)
                          && lastString != null) {
                        found[0] = lastString;
                      }
                      lastString = null;
                    }
                  };
                }
              },
              ClassReader.SKIP_FRAMES);
    } catch (RuntimeException e) {
      return null;
    }
    return found[0];
  }

  /** The leading number of [version] ({@code 5} of {@code 5.1.0-alpha.2}), or -1. */
  static int major(String version) {
    int end = 0;
    while (end < version.length() && Character.isDigit(version.charAt(end))) end++;
    if (end == 0) return -1;
    try {
      return Integer.parseInt(version.substring(0, end));
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** Counts and rewrites the chain method's {@code interceptors()} and {@code networkInterceptors()} reads. */
  private static final class Rewriter extends ClassVisitor {
    private final int[] appSites;
    private final int[] netSites;

    Rewriter(ClassVisitor next, int[] appSites, int[] netSites) {
      super(Opcodes.ASM9, next);
      this.appSites = appSites;
      this.netSites = netSites;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String desc, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, desc, signature, exceptions);
      if (!CHAIN_METHOD.equals(name)) return next;
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitMethodInsn(
            int opcode, String owner, String method, String descriptor, boolean itf) {
          super.visitMethodInsn(opcode, owner, method, descriptor, itf);
          if (opcode == Opcodes.INVOKEVIRTUAL
              && CLIENT.equals(owner)
              && LIST_GETTER.equals(descriptor)) {
            if (NETWORK_INTERCEPTORS.equals(method)) {
              // The app's list is on the stack; the inspector's choice replaces it.
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  INSPECTOR,
                  NETWORK_INTERCEPTORS,
                  "(Ljava/util/List;)Ljava/util/List;",
                  false);
              netSites[0]++;
            } else if (INTERCEPTORS.equals(method)) {
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  INSPECTOR,
                  INTERCEPTORS,
                  "(Ljava/util/List;)Ljava/util/List;",
                  false);
              appSites[0]++;
            }
          }
        }
      };
    }
  }
}

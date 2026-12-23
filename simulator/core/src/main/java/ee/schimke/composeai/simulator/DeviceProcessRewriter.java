package ee.schimke.composeai.simulator;

import java.util.HashMap;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * The classes of an {@code app_process} program with what they do to their own process sent to
 * {@link DeviceProcessCalls}: exit, standard streams, system properties, the main looper, child
 * processes, and files named by a device path. The program shares the simulator's JVM, where the
 * originals would end the simulator, write into its control channel or read the host's files.
 *
 * <p>Each call becomes a static one taking what it took and then the calling class, which names the
 * process: threads of the app (an accessibility event's) run the program's code too.
 */
final class DeviceProcessRewriter {

  private static final String CALLS = "ee/schimke/composeai/simulator/DeviceProcessCalls";
  private static final String STRING = "Ljava/lang/String;";
  private static final String PROCESS = "Ljava/lang/Process;";

  private static final String SERVER_SOCKET = "java/net/ServerSocket";
  private static final String PROCESS_SERVER_SOCKET =
      Type.getInternalName(DeviceProcessCalls.ProcessServerSocket.class);

  /** {@code owner.name descriptor} of each call, to the method that takes its place. */
  private static final Map<String, String> REPLACED = new HashMap<>();

  static {
    for (String system :
        new String[] {"java/lang/System", "ee/schimke/composeai/simulator/AppSystemProperties"}) {
      REPLACED.put(system + ".getProperty(" + STRING + ")" + STRING, "getProperty");
      REPLACED.put(system + ".getProperty(" + STRING + STRING + ")" + STRING, "getProperty");
    }
    REPLACED.put("java/lang/System.setProperty(" + STRING + STRING + ")" + STRING, "setProperty");
    REPLACED.put("java/lang/System.getenv(" + STRING + ")" + STRING, "getenv");
    REPLACED.put(
        "java/lang/ClassLoader.getSystemClassLoader()Ljava/lang/ClassLoader;",
        "getSystemClassLoader");
    REPLACED.put("java/lang/System.exit(I)V", "exit");
    REPLACED.put("java/lang/Runtime.exit(I)V", "exit");
    REPLACED.put("java/lang/Runtime.halt(I)V", "exit");
    REPLACED.put("java/lang/Runtime.addShutdownHook(Ljava/lang/Thread;)V", "addShutdownHook");
    String file = "Ljava/io/File;";
    for (String command : new String[] {STRING, "[" + STRING}) {
      REPLACED.put("java/lang/Runtime.exec(" + command + ")" + PROCESS, "exec");
      REPLACED.put("java/lang/Runtime.exec(" + command + "[" + STRING + ")" + PROCESS, "exec");
      REPLACED.put(
          "java/lang/Runtime.exec(" + command + "[" + STRING + file + ")" + PROCESS, "exec");
    }
    REPLACED.put("java/lang/ProcessBuilder.start()" + PROCESS, "start");
    REPLACED.put("java/lang/Thread.sleep(J)V", "sleep");
    REPLACED.put(
        "java/lang/Thread.setDefaultUncaughtExceptionHandler("
            + "Ljava/lang/Thread$UncaughtExceptionHandler;)V",
        "setDefaultUncaughtExceptionHandler");
    REPLACED.put("java/lang/Throwable.printStackTrace()V", "printStackTrace");
    REPLACED.put("java/net/ServerSocket.accept()Ljava/net/Socket;", "accept");
    REPLACED.put("android/media/AudioRecord.startRecording()V", "startRecording");
    REPLACED.put("android/os/Looper.prepareMainLooper()V", "prepareMainLooper");
    REPLACED.put("android/os/Looper.getMainLooper()Landroid/os/Looper;", "getMainLooper");
    REPLACED.put(
        "java/lang/reflect/Constructor.newInstance([Ljava/lang/Object;)Ljava/lang/Object;",
        "newInstance");
    REPLACED.put(
        "java/lang/reflect/Method.invoke(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
        "invoke");
    REPLACED.put(
        "java/lang/reflect/Field.set(Ljava/lang/Object;Ljava/lang/Object;)V", "setField");
  }

  /** Constructors of a file from its path, and how many arguments follow the path. */
  private static final Map<String, Integer> PATHS =
      Map.of(
          "java/io/File(" + STRING + ")V", 0,
          "java/io/File(" + STRING + STRING + ")V", 1,
          "java/io/FileInputStream(" + STRING + ")V", 0,
          "java/io/FileOutputStream(" + STRING + ")V", 0,
          "java/io/FileOutputStream(" + STRING + "Z)V", 1,
          "java/io/FileReader(" + STRING + ")V", 0,
          "java/io/FileWriter(" + STRING + ")V", 0,
          "java/io/FileWriter(" + STRING + "Z)V", 1,
          "java/io/RandomAccessFile(" + STRING + STRING + ")V", 1);

  private DeviceProcessRewriter() {}

  static byte[] rewrite(byte[] bytes) {
    ClassReader reader = new ClassReader(bytes);
    // Every replacement leaves the frames as they are; only the stack's height can grow.
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    reader.accept(
        new ClassVisitor(Opcodes.ASM9, writer) {
          private Type caller;
          private boolean isServerSocket;

          @Override
          public void visit(
              int version, int access, String name, String sig, String parent, String[] types) {
            caller = Type.getObjectType(name);
            isServerSocket = SERVER_SOCKET.equals(parent);
            // A class constant needs Java 5's format.
            int major = version & 0xffff;
            super.visit(Math.max(major, Opcodes.V1_5), access, name, sig, parent, types);
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            return new Calls(
                super.visitMethod(access, name, descriptor, signature, exceptions),
                caller,
                isServerSocket);
          }
        },
        0);
    return writer.toByteArray();
  }

  private static final class Calls extends MethodVisitor {
    private final Type caller;
    private final boolean isServerSocket;

    Calls(MethodVisitor next, Type caller, boolean isServerSocket) {
      super(Opcodes.ASM9, next);
      this.caller = caller;
      this.isServerSocket = isServerSocket;
    }

    /** One the program makes is the kind its process closes; its own subclasses stay theirs. */
    private boolean isMadeServerSocket(String type) {
      return type.equals(SERVER_SOCKET) && !isServerSocket;
    }

    @Override
    public void visitTypeInsn(int opcode, String type) {
      boolean made = opcode == Opcodes.NEW && isMadeServerSocket(type);
      super.visitTypeInsn(opcode, made ? PROCESS_SERVER_SOCKET : type);
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
      if (opcode == Opcodes.GETSTATIC
          && owner.equals("java/lang/System")
          && (name.equals("out") || name.equals("err") || name.equals("in"))) {
        call(name, "()" + descriptor);
        return;
      }
      super.visitFieldInsn(opcode, owner, name, descriptor);
    }

    @Override
    public void visitMethodInsn(
        int opcode, String owner, String name, String descriptor, boolean isInterface) {
      if (opcode == Opcodes.INVOKESPECIAL && name.equals("<init>")) {
        if (isMadeServerSocket(owner)) owner = PROCESS_SERVER_SOCKET;
        Integer after = PATHS.get(owner + descriptor);
        if (after != null) {
          if (after == 1) super.visitInsn(Opcodes.SWAP);
          call("path", "(" + STRING + ")" + STRING);
          if (after == 1) super.visitInsn(Opcodes.SWAP);
        }
      } else if (opcode != Opcodes.INVOKESPECIAL) {
        String declared = declaredIn(owner, name, descriptor);
        String replacement = REPLACED.get(declared + "." + name + descriptor);
        if (replacement != null) {
          boolean isStatic = opcode == Opcodes.INVOKESTATIC;
          call(replacement, isStatic ? descriptor : "(L" + declared + ";" + descriptor.substring(1));
          return;
        }
      }
      super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
    }

    /** {@code printStackTrace} is called on the exception's own type. */
    private static String declaredIn(String owner, String name, String descriptor) {
      boolean trace = name.equals("printStackTrace") && descriptor.equals("()V");
      return trace && (owner.endsWith("Exception") || owner.endsWith("Error"))
          ? "java/lang/Throwable"
          : owner;
    }

    private void call(String name, String descriptor) {
      super.visitLdcInsn(caller);
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC,
          CALLS,
          name,
          descriptor.replace(")", "Ljava/lang/Class;)"),
          false);
    }
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * An app class that references a platform class nothing provides links and runs, as it does on a
 * device older than that class: each case is converted as an APK's class is, then loaded by a JVM
 * that verifies it.
 */
public class PlatformStubsTest {

  /** API 37's, which OkHttp 5.5 catches behind an {@code SDK_INT} check. */
  private static final String NEWER_EXCEPTION = "android/net/ssl/InvalidEchDataException";

  private static final String NEWER_TYPE = "android/app/SomethingNewer";

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void aCatchOfANewerPlatformExceptionLinks() throws Exception {
    byte[] guarded = converted(cls("test/Guarded", mv -> catching(mv, NEWER_EXCEPTION)));

    assertThrows(
        "without a stand-in the verifier fails the whole class",
        NoClassDefFoundError.class,
        () -> run(guarded, false));
    assertEquals(7, run(guarded, true));
  }

  @Test
  public void aHandlerSharedWithAKnownExceptionStillReadsAThrowable() throws Exception {
    byte[] guarded =
        converted(
            cls("test/Guarded", mv -> catching(mv, NEWER_EXCEPTION, "java/io/IOException")));

    assertEquals(7, run(guarded, true));
  }

  @Test
  public void aKnownValuePassedAsANewerPlatformTypeLinks() throws Exception {
    byte[] guarded =
        converted(
            cls(
                "test/Guarded",
                mv -> {
                  mv.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
                  mv.visitInsn(Opcodes.DUP);
                  mv.visitMethodInsn(
                      Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false);
                  mv.visitMethodInsn(
                      Opcodes.INVOKESTATIC,
                      "test/Guarded",
                      "take",
                      "(L" + NEWER_TYPE + ";)I",
                      false);
                  mv.visitInsn(Opcodes.IRETURN);
                }));

    assertThrows(NoClassDefFoundError.class, () -> run(guarded, false));
    assertEquals(7, run(guarded, true));
  }

  @Test
  public void onlyPlatformNamesGetAStandIn() {
    assertTrue(PlatformStubs.covers(NEWER_EXCEPTION));
    assertEquals("java/lang/RuntimeException", PlatformStubs.superclass(NEWER_EXCEPTION));
    assertEquals("java/lang/Error", PlatformStubs.superclass("android/os/SomeNewError"));
    assertNull("an interface", PlatformStubs.superclass(NEWER_TYPE));
    // Libraries an app either bundles or does without: probing for one must still fail.
    assertFalse(PlatformStubs.covers("android/support/v4/app/Fragment"));
    assertFalse(PlatformStubs.covers("androidx/window/extensions/WindowExtensions"));
    assertFalse(PlatformStubs.covers("com/example/MissingException"));
    assertNull(PlatformStubs.synthesize("androidx/window/extensions/WindowExtensions"));
  }

  @Test
  public void onlyClassesTheCodeNamesAreReferences() throws Exception {
    Set<String> references = new TreeSet<>();
    PlatformStubs.collectReferences(
        cls(
            "test/Guarded",
            mv -> {
              // A probe by name, as LayoutInflater makes for `<ViewStub>`: not a reference.
              mv.visitLdcInsn("android.widget.ViewStub");
              mv.visitInsn(Opcodes.POP);
              mv.visitLdcInsn("see android/widget/ViewStub for more");
              mv.visitInsn(Opcodes.POP);
              catching(mv, NEWER_EXCEPTION);
            }),
        references);

    // The catch type is a class constant; `take`'s parameter is only in its descriptor.
    assertEquals(Set.of(NEWER_EXCEPTION, NEWER_TYPE), references);
  }

  /** {@code try { return 7; } catch (types e) { throw new IllegalStateException(e); }}. */
  private static void catching(MethodVisitor mv, String... types) {
    Label start = new Label();
    Label end = new Label();
    Label handler = new Label();
    for (String type : types) mv.visitTryCatchBlock(start, end, handler, type);
    mv.visitLabel(start);
    mv.visitLdcInsn("7");
    mv.visitMethodInsn(
        Opcodes.INVOKESTATIC, "java/lang/Integer", "parseInt", "(Ljava/lang/String;)I", false);
    mv.visitLabel(end);
    mv.visitInsn(Opcodes.IRETURN);
    mv.visitLabel(handler);
    mv.visitVarInsn(Opcodes.ASTORE, 0);
    mv.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
    mv.visitInsn(Opcodes.DUP);
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitMethodInsn(
        Opcodes.INVOKESPECIAL,
        "java/lang/IllegalStateException",
        "<init>",
        "(Ljava/lang/Throwable;)V",
        false);
    mv.visitInsn(Opcodes.ATHROW);
  }

  /** A class as dex2jar leaves one, without frames: {@code static int run()} is [body]. */
  private static byte[] cls(String name, Consumer<MethodVisitor> body) {
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    writer.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
    MethodVisitor run =
        writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()I", null, null);
    run.visitCode();
    body.accept(run);
    run.visitMaxs(0, 0);
    run.visitEnd();
    MethodVisitor take =
        writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "take", "(L" + NEWER_TYPE + ";)I", null, null);
    take.visitCode();
    take.visitIntInsn(Opcodes.BIPUSH, 7);
    take.visitInsn(Opcodes.IRETURN);
    take.visitMaxs(0, 0);
    take.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  private byte[] converted(byte[] bytes) throws Exception {
    ClassReader reader = new ClassReader(bytes);
    Map<String, ApkClassConverter.ClassHierarchy.Header> headers = new HashMap<>();
    headers.put(reader.getClassName(), ApkClassConverter.ClassHierarchy.Header.of(reader));
    // A platform older than the classes referenced: it has none of them.
    File platform = temp.newFile();
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(platform))) {
      zip.setComment("empty platform");
    }
    ApkClassConverter.Summary summary = new ApkClassConverter.Summary();
    try (ZipFile zip = new ZipFile(platform);
        ApkClassConverter.ClassHierarchy hierarchy =
            new ApkClassConverter.ClassHierarchy(headers, zip)) {
      byte[] out = ApkClassConverter.rewrite(bytes, hierarchy, summary);
      assertEquals(summary.failures.toString(), 0, summary.unframedClasses);
      return out;
    }
  }

  /** Loads [guarded] where its platform references resolve to stand-ins, or to nothing, and runs it. */
  private static int run(byte[] guarded, boolean standIns) throws Exception {
    String name = new ClassReader(guarded).getClassName().replace('/', '.');
    // As the simulator's loader does: a stand-in only for what the served class names.
    Set<String> references = new TreeSet<>();
    PlatformStubs.collectReferences(guarded, references);
    ClassLoader loader =
        new ClassLoader(PlatformStubsTest.class.getClassLoader()) {
          @Override
          protected Class<?> findClass(String wanted) throws ClassNotFoundException {
            byte[] bytes =
                wanted.equals(name)
                    ? guarded
                    : standIns && references.contains(wanted.replace('.', '/'))
                        ? PlatformStubs.synthesize(wanted.replace('.', '/'))
                        : null;
            if (bytes == null) throw new ClassNotFoundException(wanted);
            return defineClass(wanted, bytes, 0, bytes.length);
          }
        };
    return (int) loader.loadClass(name).getMethod("run").invoke(null);
  }
}

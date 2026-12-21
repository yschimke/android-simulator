package dev.apksim;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodNode;

public class FrameworkFlattenerTest {

  private static final String IDS = "org/robolectric/internal/bytecode/InvokeDynamicSupport";
  private static final String RI = "org/robolectric/internal/bytecode/RobolectricInternals";

  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void flattensUnshadowedTrampolinesAndPreservesShadowedAndNative() throws Exception {
    Path dir = tmp.getRoot().toPath();
    Path frameworkJar = dir.resolve("android-all-instrumented-17-robolectric-test.jar");
    Path shadowJar = dir.resolve("shadows.jar");
    Path outJar = dir.resolve("android-all-flat-37.jar");

    writeJar(
        frameworkJar,
        new JarEntryData("android/widget/Plain.class", syntheticInstrumentedClass("android/widget/Plain")),
        new JarEntryData("android/widget/Shadowed.class", syntheticInstrumentedClass("android/widget/Shadowed")),
        new JarEntryData("res/android.mime.types", "text/plain txt".getBytes()),
        new JarEntryData("res/values/skip.xml", "<resources/>".getBytes()));

    writeJar(
        shadowJar,
        new JarEntryData("org/example/ShadowShadowed.class", syntheticShadow("org/example/ShadowShadowed", "android.widget.Shadowed", "foo")));

    FrameworkFlattener.Stats stats =
        FrameworkFlattener.flattenIfStale(frameworkJar, outJar, List.of(shadowJar));
    assertNotNull(stats);
    assertTrue("expected unshadowed foo + bar to be flattened", stats.indyFlat.get() >= 2);
    assertTrue("expected shadowed foo and native methods to be kept", stats.indyKept.get() >= 2);
    assertTrue("expected unshadowed <clinit> to be flattened", stats.clinitFlat.get() >= 1);
    assertTrue("expected unshadowed $$robo$init to be flattened", stats.initFlat.get() >= 1);

    // Second run with unchanged inputs hits the stamp cache.
    assertNull(FrameworkFlattener.flattenIfStale(frameworkJar, outJar, List.of(shadowJar)));

    ClassNode plain = readClass(outJar, "android/widget/Plain.class");
    MethodNode plainFoo = findMethod(plain, "foo", "()I");
    assertFalse("Plain.foo should have no invokedynamic", hasInvokeDynamic(plainFoo));
    MethodNode plainNative = findMethod(plain, "nativeOp", "()I");
    assertTrue("Plain.nativeOp (native) must stay invokedynamic", hasInvokeDynamic(plainNative));
    MethodNode plainInit = findMethod(plain, "$$robo$init", "()V");
    assertTrue(
        "Plain.$$robo$init should store InvokeDynamicSupport.NO_SHADOW",
        referencesField(plainInit, IDS, "NO_SHADOW"));

    ClassNode shadowed = readClass(outJar, "android/widget/Shadowed.class");
    MethodNode shadowedFoo = findMethod(shadowed, "foo", "()I");
    assertTrue("Shadowed.foo must stay invokedynamic", hasInvokeDynamic(shadowedFoo));
    MethodNode shadowedBar = findMethod(shadowed, "bar", "()I");
    assertFalse("unshadowed Shadowed.bar should be flattened", hasInvokeDynamic(shadowedBar));
    MethodNode shadowedInit = findMethod(shadowed, "$$robo$init", "()V");
    assertFalse(
        "Shadowed.$$robo$init must not store NO_SHADOW",
        referencesField(shadowedInit, IDS, "NO_SHADOW"));

    // Top-level res/ mime files are kept; compiled res/<subdir>/ entries are skipped.
    try (ZipFile zf = new ZipFile(outJar.toFile())) {
      ZipEntry kept = zf.getEntry("res/android.mime.types");
      assertNotNull(kept);
      try (InputStream in = zf.getInputStream(kept)) {
        assertEquals("text/plain txt", new String(in.readAllBytes()));
      }
      assertNull(zf.getEntry("res/values/skip.xml"));
    }
  }

  private static byte[] syntheticInstrumentedClass(String internalName) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
    cw.visitField(Opcodes.ACC_PUBLIC, "__robo_data__", "Ljava/lang/Object;", null, null).visitEnd();

    // Robolectric 3-instruction <clinit>
    MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
    clinit.visitCode();
    clinit.visitLdcInsn(Type.getObjectType(internalName));
    clinit.visitMethodInsn(Opcodes.INVOKESTATIC, RI, "classInitializing", "(Ljava/lang/Class;)V", false);
    clinit.visitInsn(Opcodes.RETURN);
    clinit.visitMaxs(1, 0);
    clinit.visitEnd();

    MethodVisitor staticInit = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "__staticInitializer__", "()V", null, null);
    staticInit.visitCode();
    staticInit.visitInsn(Opcodes.RETURN);
    staticInit.visitMaxs(0, 0);
    staticInit.visitEnd();

    // $$robo$init with bootstrapInit invokedynamic
    MethodVisitor roboInit = cw.visitMethod(Opcodes.ACC_PROTECTED, "$$robo$init", "()V", null, null);
    roboInit.visitCode();
    roboInit.visitVarInsn(Opcodes.ALOAD, 0);
    roboInit.visitVarInsn(Opcodes.ALOAD, 0);
    roboInit.visitInvokeDynamicInsn(
        "initializing",
        "(L" + internalName + ";)Ljava/lang/Object;",
        new Handle(
            Opcodes.H_INVOKESTATIC,
            IDS,
            "bootstrapInit",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
            false));
    roboInit.visitFieldInsn(Opcodes.PUTFIELD, internalName, "__robo_data__", "Ljava/lang/Object;");
    roboInit.visitInsn(Opcodes.RETURN);
    roboInit.visitMaxs(2, 1);
    roboInit.visitEnd();

    // $$robo$getData
    MethodVisitor getData = cw.visitMethod(Opcodes.ACC_PUBLIC, "$$robo$getData", "()Ljava/lang/Object;", null, null);
    getData.visitCode();
    getData.visitVarInsn(Opcodes.ALOAD, 0);
    getData.visitFieldInsn(Opcodes.GETFIELD, internalName, "__robo_data__", "Ljava/lang/Object;");
    getData.visitInsn(Opcodes.ARETURN);
    getData.visitMaxs(1, 1);
    getData.visitEnd();

    Handle bootstrap =
        new Handle(
            Opcodes.H_INVOKESTATIC,
            IDS,
            "bootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;I)Ljava/lang/invoke/CallSite;",
            false);

    // Non-native foo() and bar()
    for (String name : List.of("foo", "bar")) {
      String roboName = "$$robo$$" + internalName.replace('/', '_') + "$" + name;
      MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, "()I", null, null);
      mv.visitCode();
      mv.visitVarInsn(Opcodes.ALOAD, 0);
      mv.visitInvokeDynamicInsn(
          name,
          "(L" + internalName + ";)I",
          bootstrap,
          new Handle(Opcodes.H_INVOKESPECIAL, internalName, roboName, "()I", false),
          0);
      mv.visitInsn(Opcodes.IRETURN);
      mv.visitMaxs(1, 1);
      mv.visitEnd();

      MethodVisitor body = cw.visitMethod(Opcodes.ACC_PRIVATE, roboName, "()I", null, null);
      body.visitCode();
      body.visitInsn(Opcodes.ICONST_1);
      body.visitInsn(Opcodes.IRETURN);
      body.visitMaxs(1, 1);
      body.visitEnd();
    }

    // Native nativeOp() (isNative = 1)
    String nativeRobo = "$$robo$$" + internalName.replace('/', '_') + "$nativeOp";
    MethodVisitor nmv = cw.visitMethod(Opcodes.ACC_PUBLIC, "nativeOp", "()I", null, null);
    nmv.visitCode();
    nmv.visitVarInsn(Opcodes.ALOAD, 0);
    nmv.visitInvokeDynamicInsn(
        "nativeOp",
        "(L" + internalName + ";)I",
        bootstrap,
        new Handle(Opcodes.H_INVOKESPECIAL, internalName, nativeRobo, "()I", false),
        1);
    nmv.visitInsn(Opcodes.IRETURN);
    nmv.visitMaxs(1, 1);
    nmv.visitEnd();

    MethodVisitor nbody = cw.visitMethod(Opcodes.ACC_PRIVATE, nativeRobo, "()I", null, null);
    nbody.visitCode();
    nbody.visitInsn(Opcodes.ICONST_0);
    nbody.visitInsn(Opcodes.IRETURN);
    nbody.visitMaxs(1, 1);
    nbody.visitEnd();

    cw.visitEnd();
    return cw.toByteArray();
  }

  private static byte[] syntheticShadow(String shadowInternal, String targetDot, String method) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, shadowInternal, null, "java/lang/Object", null);
    AnnotationVisitor av = cw.visitAnnotation("Lorg/robolectric/annotation/Implements;", true);
    av.visit("className", targetDot);
    av.visitEnd();

    MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PROTECTED, method, "()I", null, null);
    mv.visitAnnotation("Lorg/robolectric/annotation/Implementation;", true).visitEnd();
    mv.visitCode();
    mv.visitInsn(Opcodes.ICONST_2);
    mv.visitInsn(Opcodes.IRETURN);
    mv.visitMaxs(1, 1);
    mv.visitEnd();

    cw.visitEnd();
    return cw.toByteArray();
  }

  private record JarEntryData(String name, byte[] bytes) {}

  private static void writeJar(Path jar, JarEntryData... entries) throws IOException {
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jar))) {
      for (JarEntryData e : entries) {
        zos.putNextEntry(new ZipEntry(e.name()));
        zos.write(e.bytes());
        zos.closeEntry();
      }
    }
  }

  private static ClassNode readClass(Path jar, String entry) throws IOException {
    try (ZipFile zf = new ZipFile(jar.toFile())) {
      try (InputStream in = zf.getInputStream(zf.getEntry(entry))) {
        ClassNode cn = new ClassNode();
        new ClassReader(in.readAllBytes()).accept(cn, 0);
        return cn;
      }
    }
  }

  private static MethodNode findMethod(ClassNode cn, String name, String desc) {
    return cn.methods.stream()
        .filter(m -> name.equals(m.name) && desc.equals(m.desc))
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing " + name + desc));
  }

  private static boolean hasInvokeDynamic(MethodNode m) {
    for (AbstractInsnNode n = m.instructions.getFirst(); n != null; n = n.getNext()) {
      if (n instanceof InvokeDynamicInsnNode) return true;
    }
    return false;
  }

  private static boolean referencesField(MethodNode m, String owner, String name) {
    for (AbstractInsnNode n = m.instructions.getFirst(); n != null; n = n.getNext()) {
      if (n instanceof FieldInsnNode fi && owner.equals(fi.owner) && name.equals(fi.name)) {
        return true;
      }
    }
    return false;
  }
}

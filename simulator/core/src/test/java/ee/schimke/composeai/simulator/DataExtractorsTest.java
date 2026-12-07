package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.objectweb.asm.Opcodes.ACC_ABSTRACT;
import static org.objectweb.asm.Opcodes.ACC_INTERFACE;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.ALOAD;
import static org.objectweb.asm.Opcodes.ARETURN;
import static org.objectweb.asm.Opcodes.BIPUSH;
import static org.objectweb.asm.Opcodes.IADD;
import static org.objectweb.asm.Opcodes.INVOKESPECIAL;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;
import static org.objectweb.asm.Opcodes.IRETURN;
import static org.objectweb.asm.Opcodes.RETURN;
import static org.objectweb.asm.Opcodes.V11;

import java.io.File;
import java.io.FileOutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/**
 * The extractor jars' loader, against an "app" whose classes came from dex: value-class members it
 * spells with {@code _} where the JVM-compiled extractor calls them with {@code -}.
 */
public class DataExtractorsTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();

  /** The app: {@code app.Offset.getX_impl()} is 7, as dex spells {@code getX-impl}. */
  private static ClassLoader app() {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put("app.Offset", constantClass("app/Offset", "getX_impl", 7));
    return new ClassLoader(DataExtractorsTest.class.getClassLoader()) {
      @Override
      protected Class<?> findClass(String name) throws ClassNotFoundException {
        byte[] bytes = classes.get(name);
        if (bytes == null) throw new ClassNotFoundException(name);
        return defineClass(name, bytes, 0, bytes.length);
      }
    };
  }

  @Test
  public void callsIntoTheAppAreSpelledAsDexSpellsThem() throws Exception {
    Map<String, byte[]> jar = new LinkedHashMap<>();
    // Its own value class keeps the JVM's name; so does a class the app does not have.
    jar.put("ee/schimke/composeai/probe/Own", constantClass("ee/schimke/composeai/probe/Own", "value-impl", 30));
    jar.put("extra/Missing", constantClass("extra/Missing", "count-impl", 500));
    jar.put("ee/schimke/composeai/probe/Probe", probe());
    URL[] urls = {writeJar(jar, Collections.emptyMap()).toURI().toURL()};
    try (DataExtractors.ExtractorLoader loader = new DataExtractors.ExtractorLoader(urls, app())) {
      Class<?> probe = loader.loadClass("ee.schimke.composeai.probe.Probe");
      assertEquals(537, probe.getMethod("run").invoke(null));
    }
  }

  @Test
  public void extractorsAreFoundByKind() throws Exception {
    Map<String, byte[]> jar = new LinkedHashMap<>();
    String spi = DataExtractors.SPI.replace('.', '/');
    jar.put(spi, spi(spi));
    jar.put("ee/schimke/composeai/probe/Fake", fake(spi));
    File file =
        writeJar(
            jar,
            Collections.singletonMap(
                "META-INF/services/" + DataExtractors.SPI, "ee.schimke.composeai.probe.Fake\n"));
    Map<String, Object> byKind =
        DataExtractors.extractors(app(), Collections.singletonList(file));
    assertEquals(Collections.singleton("probe/fake"), byKind.keySet());
  }

  // ---- the classes, written with ASM ------------------------------------------------------------

  private static ClassWriter open(String name, int access, String... interfaces) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
    cw.visit(V11, access, name, null, "java/lang/Object", interfaces);
    return cw;
  }

  private static void constructor(ClassWriter cw) {
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  /** A class whose static [method] returns [value]. */
  private static byte[] constantClass(String name, String method, int value) {
    ClassWriter cw = open(name, ACC_PUBLIC);
    constructor(cw);
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, method, "()I", null, null);
    mv.visitCode();
    mv.visitIntInsn(org.objectweb.asm.Opcodes.SIPUSH, value);
    mv.visitInsn(IRETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** {@code run()}: {@code Offset.getX-impl() + Own.value-impl() + Missing.count-impl()}. */
  private static byte[] probe() {
    ClassWriter cw = open("ee/schimke/composeai/probe/Probe", ACC_PUBLIC);
    constructor(cw);
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "run", "()I", null, null);
    mv.visitCode();
    mv.visitMethodInsn(INVOKESTATIC, "app/Offset", "getX-impl", "()I", false);
    mv.visitMethodInsn(INVOKESTATIC, "ee/schimke/composeai/probe/Own", "value-impl", "()I", false);
    mv.visitInsn(IADD);
    mv.visitMethodInsn(INVOKESTATIC, "extra/Missing", "count-impl", "()I", false);
    mv.visitInsn(IADD);
    mv.visitInsn(IRETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** The SPI as the daemon's {@code data-extractor-api} declares it. */
  private static byte[] spi(String name) {
    ClassWriter cw = open(name, ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT);
    cw.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, "getKind", "()Ljava/lang/String;", null, null)
        .visitEnd();
    cw.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, "getSchemaVersion", "()I", null, null).visitEnd();
    cw.visitMethod(
            ACC_PUBLIC | ACC_ABSTRACT, "extract", "(Ljava/util/Map;)Ljava/lang/String;", null, null)
        .visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** An extractor of kind {@code probe/fake}, schema 3, that returns nothing. */
  private static byte[] fake(String spi) {
    ClassWriter cw = open("ee/schimke/composeai/probe/Fake", ACC_PUBLIC, spi);
    constructor(cw);
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "getKind", "()Ljava/lang/String;", null, null);
    mv.visitCode();
    mv.visitLdcInsn("probe/fake");
    mv.visitInsn(ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    mv = cw.visitMethod(ACC_PUBLIC, "getSchemaVersion", "()I", null, null);
    mv.visitCode();
    mv.visitIntInsn(BIPUSH, 3);
    mv.visitInsn(IRETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    mv = cw.visitMethod(ACC_PUBLIC, "extract", "(Ljava/util/Map;)Ljava/lang/String;", null, null);
    mv.visitCode();
    mv.visitInsn(org.objectweb.asm.Opcodes.ACONST_NULL);
    mv.visitInsn(ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  private File writeJar(Map<String, byte[]> classes, Map<String, String> resources)
      throws Exception {
    File file = folder.newFile();
    try (JarOutputStream out = new JarOutputStream(new FileOutputStream(file))) {
      for (Map.Entry<String, byte[]> e : classes.entrySet()) {
        out.putNextEntry(new JarEntry(e.getKey() + ".class"));
        out.write(e.getValue());
        out.closeEntry();
      }
      for (Map.Entry<String, String> e : resources.entrySet()) {
        out.putNextEntry(new JarEntry(e.getKey()));
        out.write(e.getValue().getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
      }
    }
    return file;
  }
}

package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import com.googlecode.d2j.dex.writer.DexFileWriter;
import com.googlecode.d2j.smali.Smali;
import ee.schimke.composeai.simulator.aglose.LazyDexClassProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Protected members of another package, reached on a sibling: ART allows it and Play services'
 * measurement does it, {@code zzgv} reading {@code zzjk.zzs}. Run, as the JVM checks a field's
 * access where the instruction runs.
 */
public class LazyDexProtectedAccessTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  private static final String BASE =
      """
      .class public Lone/Base;
      .super Ljava/lang/Object;
      .field protected count:I
      .field protected static total:I
      .method public constructor <init>()V
        .registers 2
        invoke-direct { p0 }, Ljava/lang/Object;-><init>()V
        const/4 v0, 3
        iput v0, p0, Lone/Base;->count:I
        sput v0, Lone/Base;->total:I
        return-void
      .end method
      .method protected twice()I
        .registers 2
        iget v0, p0, Lone/Base;->count:I
        add-int v0, v0, v0
        return v0
      .end method
      """;

  private static final String CALLER =
      """
      .class public Ltwo/Caller;
      .super Lone/Base;
      .method public constructor <init>()V
        .registers 1
        invoke-direct { p0 }, Lone/Base;-><init>()V
        return-void
      .end method
      .method public static read(Lone/Base;)I
        .registers 3
        iget v0, p0, Lone/Base;->count:I
        sget v1, Lone/Base;->total:I
        add-int v0, v0, v1
        invoke-virtual { p0 }, Lone/Base;->twice()I
        move-result v1
        add-int v0, v0, v1
        return v0
      .end method
      """;

  @Test
  public void aSubclassInAnotherPackageReachesThemOnAnyInstance() throws Exception {
    DexFileWriter dex = new DexFileWriter();
    Smali.smaliFile("base.smali", BASE, dex);
    Smali.smaliFile("caller.smali", CALLER, dex);
    dex.visitEnd();
    Path apk = temp.getRoot().toPath().resolve("protected.apk");
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(apk))) {
      zip.putNextEntry(new ZipEntry("classes.dex"));
      zip.write(dex.toByteArray());
      zip.closeEntry();
    }
    try (LazyDexClassProvider provider =
        LazyDexClassProvider.open(apk, null, getClass().getClassLoader(), true, null)) {
      ClassLoader loader =
          new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
              byte[] bytes = provider.classBytes(name.replace('.', '/') + ".class");
              if (bytes == null) throw new ClassNotFoundException(name);
              return defineClass(name, bytes, 0, bytes.length);
            }
          };
      Class<?> base = loader.loadClass("one.Base");
      Object read =
          loader
              .loadClass("two.Caller")
              .getMethod("read", base)
              .invoke(null, base.getConstructor().newInstance());
      assertEquals(12, read);
    }
  }
}

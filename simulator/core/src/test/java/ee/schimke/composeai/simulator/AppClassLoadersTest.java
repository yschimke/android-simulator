package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import org.junit.Test;
import org.objectweb.asm.Opcodes;

/**
 * {@link AppClassLoaders}: the app's loader where its code casts it to ART's. {@code asBaseDex}
 * needs Android's classes, so the Unity sample's smoke run covers it (GameActivity's cast).
 */
public class AppClassLoadersTest {

  /** GameActivity's {@code (BaseDexClassLoader) getClassLoader()}, and no other cast. */
  @Test
  public void theConverterRewritesOnlyTheCastToBaseDexClassLoader() {
    assertTrue(
        ApkClassConverter.isBaseDexCast(Opcodes.CHECKCAST, "dalvik/system/BaseDexClassLoader"));
    assertFalse(
        ApkClassConverter.isBaseDexCast(Opcodes.CHECKCAST, "dalvik/system/PathClassLoader"));
    assertFalse(
        ApkClassConverter.isBaseDexCast(Opcodes.INSTANCEOF, "dalvik/system/BaseDexClassLoader"));
  }

  /** {@code findLibrary("main")} answers the app's library directory's {@code libmain.so}. */
  @Test
  public void aLibraryIsFoundInTheAppsLibraryDirectory() throws Exception {
    File dir = Files.createTempDirectory("lib").toFile();
    File main = new File(dir, System.mapLibraryName("main"));
    assertTrue(main.createNewFile());
    assertEquals(main.getAbsolutePath(), AppClassLoaders.libraryIn(dir.getPath(), "main"));
    assertNull(AppClassLoaders.libraryIn(dir.getPath(), "game"));
    assertNull(AppClassLoaders.libraryIn("", "main"));
    assertNull(AppClassLoaders.libraryIn(null, "main"));
    main.delete();
    dir.delete();
  }
}

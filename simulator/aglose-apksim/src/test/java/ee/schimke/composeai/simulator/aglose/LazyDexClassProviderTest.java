/*
 * Copyright 2026 Yuri Schimke
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ee.schimke.composeai.simulator.aglose;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;

public class LazyDexClassProviderTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static Path findFixture(String rel) {
    Path[] candidates = {Path.of("../../" + rel), Path.of(rel)};
    for (Path p : candidates) {
      if (Files.isRegularFile(p)) return p;
    }
    return null;
  }

  @Test
  public void handlesResourceOnlyApkCleanly() throws Exception {
    Path apk = findFixture("simulator/cli/src/test/resources/splits/base.apk");
    assertNotNull("base.apk test fixture not found", apk);
    try (LazyDexClassProvider provider =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), true, null)) {
      assertEquals(0, provider.dexCount());
      assertEquals(0, provider.totalApkClasses());
      assertFalse(provider.hasClass("com/example/Missing.class"));
      assertNull(provider.classBytes("com/example/Missing.class"));
    }
  }

  @Test
  public void translatesSampleApkOnDemandAndCachesToDisk() throws Exception {
    Path apk = findFixture("samples/sysui/build/outputs/apk/debug/sysui-debug.apk");
    if (apk == null) {
      // Sample APK is only present when :samples:sysui:assembleDebug has been built.
      return;
    }
    Path cacheDir = tmp.newFolder("cls-cache").toPath();
    String target = "ee/schimke/composeai/samples/sysui/MainActivity.class";
    byte[] firstBytes;
    try (LazyDexClassProvider provider =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), true, cacheDir)) {
      assertTrue(provider.dexCount() >= 1);
      assertTrue(provider.totalApkClasses() > 100);
      assertEquals(0, provider.translatedCount());
      assertTrue(provider.hasClass(target));

      firstBytes = provider.classBytes(target);
      assertNotNull(firstBytes);
      assertEquals(1, provider.translatedCount());
      assertEquals(0, provider.diskCacheHits());

      ClassReader cr = new ClassReader(firstBytes);
      assertEquals("ee/schimke/composeai/samples/sysui/MainActivity", cr.getClassName());
    }

    // Re-opening against the same cacheDir serves the cached class without re-translating.
    try (LazyDexClassProvider warm =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), true, cacheDir)) {
      byte[] secondBytes = warm.classBytes(target);
      assertArrayEquals(firstBytes, secondBytes);
      assertEquals(0, warm.translatedCount());
      assertEquals(1, warm.diskCacheHits());
    }
  }

  @Test
  public void defaultsToEnabledOnApi37AndHonorsOverrides() {
    String prevSdk = System.getProperty("robolectric.deviceconfig.sdk");
    String prevTrans = System.getProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY);
    try {
      System.clearProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY);
      System.setProperty("robolectric.deviceconfig.sdk", "37");
      assertTrue(LazyDexClassProvider.enabled());
      assertFalse(LazyDexClassProvider.explicitlyEnabled());

      System.setProperty("robolectric.deviceconfig.sdk", "36");
      assertFalse(LazyDexClassProvider.enabled());

      System.setProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY, "apksim");
      assertTrue(LazyDexClassProvider.enabled());
      assertTrue(LazyDexClassProvider.explicitlyEnabled());

      System.setProperty("robolectric.deviceconfig.sdk", "37");
      System.setProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY, "dex2jar");
      assertFalse(LazyDexClassProvider.enabled());
      assertFalse(LazyDexClassProvider.explicitlyEnabled());
    } finally {
      if (prevSdk == null) System.clearProperty("robolectric.deviceconfig.sdk");
      else System.setProperty("robolectric.deviceconfig.sdk", prevSdk);
      if (prevTrans == null) System.clearProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY);
      else System.setProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY, prevTrans);
    }
  }

  @Test
  public void namespacesPackedCacheByComputeFramesMode() throws Exception {
    Path apk = findFixture("samples/sysui/build/outputs/apk/debug/sysui-debug.apk");
    if (apk == null) return;
    Path sharedCache = tmp.newFolder("shared-pack-cache").toPath();
    String target = "ee/schimke/composeai/samples/sysui/MainActivity.class";

    try (LazyDexClassProvider framed =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), true, sharedCache)) {
      assertNotNull(framed.classBytes(target));
      assertEquals(1, framed.translatedCount());
      assertEquals(0, framed.diskCacheHits());
    }

    // Opening with computeFrames=false against the same cache dir must NOT reuse framed pack bytes.
    try (LazyDexClassProvider unframed =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), false, sharedCache)) {
      assertNotNull(unframed.classBytes(target));
      assertEquals(1, unframed.translatedCount());
      assertEquals(0, unframed.diskCacheHits());
    }
  }

  @Test
  public void defaultsComputeFramesToFalseAndPrebuildsPackForDiskHits() throws Exception {
    String prev = System.getProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY);
    try {
      System.clearProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY);
      assertFalse(LazyDexClassProvider.computeFramesEnabled());
      System.setProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY, "true");
      assertTrue(LazyDexClassProvider.computeFramesEnabled());
    } finally {
      if (prev == null) System.clearProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY);
      else System.setProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY, prev);
    }

    Path apk = findFixture("samples/sysui/build/outputs/apk/debug/sysui-debug.apk");
    if (apk == null) return;
    Path packDir = tmp.newFolder("prebuild-pack").toPath();
    String stats = DexPackPrebuilder.prebuild(apk, packDir, null, false);
    assertTrue(Files.isRegularFile(packDir.resolve(DexPackPrebuilder.READY_MARKER)));
    assertTrue(stats.contains("\"computeFrames\":false"));

    String target = "ee/schimke/composeai/samples/sysui/MainActivity.class";
    try (LazyDexClassProvider warm =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), false, packDir)) {
      assertNotNull(warm.classBytes(target));
      assertEquals(0, warm.translatedCount());
      assertEquals(1, warm.diskCacheHits());
    }
  }
}

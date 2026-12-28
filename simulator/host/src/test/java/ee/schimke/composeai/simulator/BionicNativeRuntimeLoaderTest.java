package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** The bionic native-runtime selection: which hosts and jars use it, and what it overrides. */
public class BionicNativeRuntimeLoaderTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void termuxAndAndroidArm64AreBionicHosts() {
    assertTrue(
        BionicNativeRuntimeLoader.isAndroidBionicHost(
            "Linux", "aarch64", "Termux", false));
    assertTrue(
        BionicNativeRuntimeLoader.isAndroidBionicHost("Linux", "arm64", "OpenJDK", true));
    assertFalse(
        BionicNativeRuntimeLoader.isAndroidBionicHost(
            "Linux", "aarch64", "Eclipse Adoptium", false));
    assertFalse(
        BionicNativeRuntimeLoader.isAndroidBionicHost("Linux", "amd64", "Termux", true));
    assertFalse(
        BionicNativeRuntimeLoader.isAndroidBionicHost("Mac OS X", "aarch64", "Termux", true));
  }

  @Test
  public void jarUrlServesOnlyTheNativeLibraryEntry() throws Exception {
    File jar = runtimeJar(36, new byte[] {1, 2, 3, 4});
    URL resource = BionicNativeRuntimeLoader.nativeResource(jar);
    assertNotNull(resource);
    assertEquals("jar", resource.getProtocol());
    assertTrue(resource.toExternalForm().endsWith("!/" + BionicNativeRuntimeLoader.NATIVE_RESOURCE));
    try (InputStream input = resource.openStream()) {
      assertArrayEquals(new byte[] {1, 2, 3, 4}, input.readAllBytes());
    }

    File other = temp.newFile("other.txt");
    other.createNewFile();
    ClassLoader parent =
        new ClassLoader(BionicNativeRuntimeLoaderTest.class.getClassLoader()) {
          @Override
          public URL getResource(String name) {
            if ("build.prop".equals(name)) {
              try {
                return other.toURI().toURL();
              } catch (java.net.MalformedURLException e) {
                throw new AssertionError(e);
              }
            }
            return super.getResource(name);
          }
        };
    ClassLoader loader =
        BionicNativeRuntimeLoader.resourceClassLoader(
            parent, BionicNativeRuntimeLoader.NATIVE_RESOURCE, resource);
    assertSame(resource, loader.getResource(BionicNativeRuntimeLoader.NATIVE_RESOURCE));
    assertNotNull(loader.getResource("build.prop"));
    try (InputStream input =
        loader.getResourceAsStream(BionicNativeRuntimeLoader.NATIVE_RESOURCE)) {
      assertNotNull(input);
      assertArrayEquals(new byte[] {1, 2, 3, 4}, input.readAllBytes());
    }
    assertNull(loader.getResource("no-such-resource"));
  }

  @Test
  public void runtimeSdkComesFromTheJarManifest() throws Exception {
    assertEquals(36, BionicNativeRuntimeLoader.runtimeSdk(runtimeJar(36, new byte[] {1})));
    assertEquals(37, BionicNativeRuntimeLoader.runtimeSdk(runtimeJar(37, new byte[] {1})));

    File plain = temp.newFile("plain.jar");
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(plain))) {
      zip.putNextEntry(new ZipEntry(BionicNativeRuntimeLoader.NATIVE_RESOURCE));
      zip.write(new byte[] {1});
      zip.closeEntry();
    }
    assertEquals(
        BionicNativeRuntimeLoader.DEFAULT_SDK, BionicNativeRuntimeLoader.runtimeSdk(plain));
    assertEquals(-1, BionicNativeRuntimeLoader.runtimeSdk(temp.newFile("missing.jar")));
  }

  @Test
  public void aJarWithoutTheLibraryEntryHasNoResourceUrl() throws Exception {
    File jar = temp.newFile("other.jar");
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(jar))) {
      zip.putNextEntry(new ZipEntry("unrelated"));
      zip.write(new byte[] {1});
      zip.closeEntry();
    }
    assertNull(BionicNativeRuntimeLoader.nativeResource(jar));
    assertNull(BionicNativeRuntimeLoader.nativeResource(null));
  }

  private File runtimeJar(int sdk, byte[] library) throws Exception {
    File jar = temp.newFile("bionic-" + sdk + ".jar");
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(jar))) {
      zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
      zip.write(
          ("Manifest-Version: 1.0\r\n"
                  + BionicNativeRuntimeLoader.SDK_ATTRIBUTE
                  + ": "
                  + sdk
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
      zip.putNextEntry(new ZipEntry(BionicNativeRuntimeLoader.NATIVE_RESOURCE));
      zip.write(library);
      zip.closeEntry();
    }
    return jar;
  }
}

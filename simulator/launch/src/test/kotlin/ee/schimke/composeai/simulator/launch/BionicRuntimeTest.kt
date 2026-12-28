package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val BionicRuntimeTest by testSuite {
  test("the distribution sidecar is searched for jars sorted by name") {
    val home = createTempDir("bionic-home")
    try {
      val sidecar = File(home, BionicRuntime.SIDECAR).apply { mkdirs() }
      val second = runtimeJar(File(sidecar, "b.jar"), 36)
      val first = runtimeJar(File(sidecar, "a.jar"), 36)

      assertEquals(
        listOf(first, second),
        BionicRuntime.jars(home, env = { null }, property = { null }),
      )
    } finally {
      home.deleteRecursively()
    }
  }

  test("an explicit property or environment variable names the jar or a directory of jars") {
    val root = createTempDir("bionic-explicit")
    try {
      val jar = runtimeJar(File(root, "bionic.jar"), 36)
      assertEquals(
        listOf(jar),
        BionicRuntime.jars(null, env = { null }, property = { jar.path }),
      )
      assertEquals(
        listOf(jar),
        BionicRuntime.jars(
          null,
          env = { if (it == BionicRuntime.ENV) jar.path else null },
          property = { null },
        ),
      )
      assertEquals(
        listOf(jar),
        BionicRuntime.jars(
          null,
          env = { null },
          property = { if (it == BionicRuntime.PROPERTY) root.path else null },
        ),
      )
    } finally {
      root.deleteRecursively()
    }
  }

  test("forSdk picks the jar built for the launch SDK with the native entry") {
    val root = createTempDir("bionic-sdk")
    try {
      val sdk36 = runtimeJar(File(root, "sdk36.jar"), 36)
      val sdk37 = runtimeJar(File(root, "sdk37.jar"), 37)
      val withoutLibrary = File(root, "empty.jar")
      ZipOutputStream(withoutLibrary.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
        zip.write("Bionic-Runtime-Sdk: 36\n".toByteArray())
      }
      val candidates = listOf(withoutLibrary, sdk37, sdk36)

      assertEquals(sdk36, BionicRuntime.forSdk(candidates, 36))
      assertEquals(sdk37, BionicRuntime.forSdk(candidates, 37))
      assertNull(BionicRuntime.forSdk(candidates, 38))
      assertTrue(BionicRuntime.supports(sdk36, 36))
      assertFalse(BionicRuntime.supports(withoutLibrary, 36))
    } finally {
      root.deleteRecursively()
    }
  }

  test("a launch passes the bionic runtime for its SDK to the simulator JVM") {
    val root = createTempDir("bionic-launch")
    try {
      val home = File(root, "android-simulator").apply { mkdirs() }
      val runtime = runtimeJar(File(home, "${BionicRuntime.SIDECAR}/bionic-sdk36.jar"), 36)
      val environment =
        AppSimulatorLauncher.Environment(
          java = File("/jdk/bin/java"),
          simulatorJars = listOf(File("/lib-simulator/simulator-host.jar")),
          robolectricJars = listOf(File("/lib-robolectric/robolectric.jar")),
          dex2jarJars = emptyList(),
          androidJar = File("/sdk/platforms/android-36/android.jar"),
          bionicRuntimeJars = listOf(runtime),
        )
      val command =
        AppSimulatorLauncher.command(
          environment,
          AppSimulatorLaunch(
            mapOf(AppSimulatorDevice.PHONE to File("/apps/phone.apk")),
            sdk = 36,
          ),
          AppSimulatorDevice.PHONE,
          File("/apps/phone.apk"),
          File("/cache/classes.jar"),
          hubAddress = null,
          robolectricProperties = emptyMap(),
          physicalMemoryBytes = 16L shl 30,
        )
      assertEquals(runtime.path, property(command, BionicRuntime.PROPERTY))

      val sdk37 =
        AppSimulatorLauncher.command(
          environment,
          AppSimulatorLaunch(mapOf(AppSimulatorDevice.PHONE to File("/apps/phone.apk")), sdk = 37),
          AppSimulatorDevice.PHONE,
          File("/apps/phone.apk"),
          File("/cache/classes.jar"),
          hubAddress = null,
          robolectricProperties = emptyMap(),
          physicalMemoryBytes = 16L shl 30,
        )
      assertNull(property(sdk37, BionicRuntime.PROPERTY))
      assertTrue(AppSimulatorLauncher.fixedWhenPooled(BionicRuntime.PROPERTY))
    } finally {
      root.deleteRecursively()
    }
  }
}

private fun property(command: List<String>, name: String): String? =
  command.firstOrNull { it.startsWith("-D$name=") }?.substringAfter("=")

private fun runtimeJar(file: File, sdk: Int): File {
  file.parentFile?.mkdirs()
  ZipOutputStream(file.outputStream()).use { zip ->
    zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
    zip.write("Manifest-Version: 1.0\r\nBionic-Runtime-Sdk: $sdk\r\n\r\n".toByteArray())
    zip.putNextEntry(ZipEntry("native/linux/aarch64/libandroid_runtime.so"))
    zip.write(byteArrayOf(1, 2, 3))
  }
  return file
}

private fun createTempDir(prefix: String): File =
  java.nio.file.Files.createTempDirectory(prefix).toFile()

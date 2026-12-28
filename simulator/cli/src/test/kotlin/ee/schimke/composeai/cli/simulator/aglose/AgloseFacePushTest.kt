package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.rules.TemporaryFolder

val AgloseFacePushTest by testSuite {
  testFixture { TemporaryFolder().apply { create() } } closeWith
    {
      delete()
    } asContextForEach
    {
      test("only a build with the hook takes the plugin") {
        assertTrue(AgloseFacePush.takes(build("ours", "addCommand addWearManager")))
        assertFalse(AgloseFacePush.takes(build("older", "addCommand")))
        assertFalse(AgloseFacePush.takes(build("no-jar", null)))
      }

      test("the plugin gets the compiler that this CLI runs") {
        val options =
          AgloseFacePush.compiler(File("/lib-rcjvm"), listOf(File("a.jar"), File("b.jar")), root)
        assertEquals(
          List(options.size / 2) { "--jvm" },
          options.filterIndexed { i, _ -> i % 2 == 0 },
        )
        assertContains(options, "-Dcomposeai.cli.libRcjvmDir=/lib-rcjvm")
        assertContains(
          options,
          "-Dcomposeai.simulator.dwfRobolectricClasspath=a.jar${File.pathSeparator}b.jar",
        )
        assertContains(options, "-Dcomposeai.simulator.dwfCacheRoot=${root.absolutePath}")
      }
    }
}

private fun TemporaryFolder.build(name: String, api: String?): File {
  val launcher = File(newFolder(name), "apksim").apply { writeText("#!/bin/bash\n") }
  val jar = launcher.resolveSibling("work/apksim.jar").apply { parentFile.mkdirs() }
  if (api != null) {
    ZipOutputStream(jar.outputStream()).use { zip ->
      zip.putNextEntry(ZipEntry("dev/apksim/plugin/PluginContext.class"))
      zip.write(api.toByteArray())
    }
  }
  return launcher
}

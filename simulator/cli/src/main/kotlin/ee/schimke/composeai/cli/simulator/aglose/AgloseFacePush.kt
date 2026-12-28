package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.zip.ZipFile

/** Watch Face Push on apksim: our `watch-face-push` plugin, for an app that installs faces. */
internal object AgloseFacePush {
  const val PLUGIN = "watch-face-push"
  private const val CONTEXT = "dev/apksim/plugin/PluginContext.class"
  private const val HOOK = "addWearManager"

  /** Whether [launcher]'s apksim has the hook the plugin needs. Without it a launch would fail. */
  fun takes(launcher: File): Boolean = runCatching {
    val jar = launcher.canonicalFile.resolveSibling("work/apksim.jar")
    ZipFile(jar).use { zip ->
      val names = zip.getInputStream(zip.getEntry(CONTEXT)).readBytes()
      HOOK in names.toString(Charsets.ISO_8859_1)
    }
  }
    .getOrDefault(false)

  /**
   * What the plugin runs `ApkDwfCompilerMain` with, for each face the app installs: [library] is
   * the compiler's own folder, `lib-rcjvm`.
   */
  fun compiler(library: File, robolectricJars: List<File>, cache: File): List<String> = buildMap {
    put("composeai.simulator.dwfExtractorClasspath", System.getProperty("java.class.path"))
    put("composeai.simulator.dwfJava", "${System.getProperty("java.home")}/bin/java")
    put(
      "composeai.simulator.dwfRobolectricClasspath",
      robolectricJars.joinToString(File.pathSeparator) { it.path },
    )
    put("composeai.simulator.dwfCacheRoot", cache.absolutePath)
    put("composeai.cli.libRcjvmDir", library.path)
    put("composeai.cli.skikoDir", System.getProperty("composeai.cli.skikoDir"))
  }
    .filterValues { !it.isNullOrBlank() }
    .flatMap { (name, value) -> listOf("--jvm", "-D$name=$value") }
}

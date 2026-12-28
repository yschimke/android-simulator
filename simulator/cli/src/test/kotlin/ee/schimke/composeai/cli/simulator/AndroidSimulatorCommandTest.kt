package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.ApkConversionCache
import ee.schimke.composeai.simulator.launch.SimulatorJvm
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val LaunchCommandTest by testSuite {
  test("the project's sdk dir wins over the working directory's") {
    fixture { root ->
      val projectSdk = File(root, "project-sdk").sdk(36)
      val project = File(root, "app").apply { child("local.properties", "sdk.dir=$projectSdk") }
      val elsewhere = File(root, "elsewhere").apply { mkdirs() }
      val jar =
        AndroidSimulatorCommand.androidJar(
          listOf(project),
          cwd = elsewhere,
          env = { null },
          defaults = emptyList(),
        )
      assertEquals(File(projectSdk, "platforms/android-36/android.jar"), jar)
    }
  }

  test("an apk finds the local properties of the build above it") {
    fixture { root ->
      val sdk = File(root, "sdk").sdk(35)
      root.child("app/local.properties", "sdk.dir=$sdk")
      val apk = root.child("app/app/build/outputs/apk/debug/app-debug.apk")
      val jar =
        AndroidSimulatorCommand.androidJar(
          listOf(apk),
          cwd = File(root, "nowhere"),
          env = { null },
          defaults = emptyList(),
        )
      assertEquals(File(sdk, "platforms/android-35/android.jar"), jar)
    }
  }

  test("a sdk dir with no platform falls back to ANDROID_HOME") {
    fixture { root ->
      val home = File(root, "android-home").sdk(37)
      val project = File(root, "app").apply { child("local.properties", "sdk.dir=$root/missing") }
      val jar =
        AndroidSimulatorCommand.androidJar(
          listOf(project),
          cwd = project,
          env = { if (it == "ANDROID_HOME") home.path else null },
          defaults = emptyList(),
        )
      assertEquals(File(home, "platforms/android-37/android.jar"), jar)
    }
  }

  test("with nothing set, Android Studio's own SDK is found") {
    fixture { root ->
      val studio = File(root, "home/Android/Sdk").sdk(36)
      val roots = AndroidSimulatorCommand.defaultSdkRoots(env = { null }, home = "$root/home")
      val jar =
        AndroidSimulatorCommand.androidJar(
          listOf(root),
          cwd = root,
          env = { null },
          defaults = roots,
        )
      assertEquals(File(studio, "platforms/android-36/android.jar"), jar)
      val windows =
        AndroidSimulatorCommand.defaultSdkRoots(
          env = { if (it == "LOCALAPPDATA") "C:/Users/me/AppData/Local" else null },
          home = null,
        )
      assertEquals(listOf(File("C:/Users/me/AppData/Local", "Android/Sdk")), windows)
    }
  }

  test("no sdk anywhere is null") {
    fixture { root ->
      assertNull(
        AndroidSimulatorCommand.androidJar(
          listOf(root),
          cwd = root,
          env = { null },
          defaults = emptyList(),
        ),
      )
    }
  }

  // -----------------------------------------------------------------------------------------------
  // ApkConversionCache
  test("an apk converts once per converter, then comes from the cache") {
    fixture { root ->
      val apk = root.child("app.apk", "dex bytes")
      val cache = ApkConversionCache(File(root, "cache"))
      var conversions = 0
      val convert: (File, File?) -> String = { out, _ ->
        conversions++
        out.writeText("classes")
        """{"classes":1}"""
      }

      val first = cache.ensure(apk, "stamp-a", convert)
      val second = cache.ensure(apk, "stamp-a", convert)

      assertEquals(1, conversions)
      assertFalse(first.cached)
      assertTrue(second.cached)
      assertEquals(first.classesJar, second.classesJar)
      assertEquals("""{"classes":1}""", second.summary)
      assertEquals(
        apk.absolutePath,
        File(first.classesJar.parentFile.parentFile, "source.txt").readText().trim(),
      )
    }
  }

  test("a rebuilt apk or a new converter converts again, and replaces the old stamp") {
    fixture { root ->
      val apk = root.child("app.apk", "v1")
      val cache = ApkConversionCache(File(root, "cache"))
      val convert: (File, File?) -> String = { out, _ ->
        out.writeText("classes")
        "{}"
      }

      val v1 = cache.ensure(apk, "stamp-a", convert)
      val newConverter = cache.ensure(apk, "stamp-b", convert)
      apk.writeText("v2")
      val rebuilt = cache.ensure(apk, "stamp-b", convert)

      assertFalse(newConverter.cached)
      assertFalse(rebuilt.cached)
      assertFalse(v1.classesJar.exists(), "the superseded stamp is removed")
      assertTrue(rebuilt.apkDir != newConverter.apkDir)
      assertTrue(rebuilt.classesJar.exists())
      assertFalse(newConverter.classesJar.exists(), "the earlier build of the same path is removed")
    }
  }

  test("a failed conversion leaves nothing behind") {
    fixture { root ->
      val apk = root.child("app.apk")
      val cache = ApkConversionCache(File(root, "cache"))
      val failure = runCatching {
        cache.ensure(apk, "stamp") { out, _ ->
          out.writeText("half")
          error("dex2jar fell over")
        }
      }
      assertTrue(failure.isFailure)
      val retried =
        cache.ensure(apk, "stamp") { out, _ ->
          out.writeText("classes")
          "{}"
        }
      assertFalse(retried.cached)
      assertEquals("classes", retried.classesJar.readText())
    }
  }

  test("only the most recently used apks are kept") {
    fixture { root ->
      val cache = ApkConversionCache(File(root, "cache"), keepApks = 2)
      val entries =
        (1..3).map { i ->
          val apk = root.child("app$i.apk", "apk $i")
          cache
            .ensure(apk, "stamp") { out, _ ->
              out.writeText("classes")
              "{}"
            }
            .also { it.classesJar.parentFile.parentFile.setLastModified(1_000L * i) }
        }
      // A fourth use prunes down to two.
      cache.ensure(root.child("app4.apk", "apk 4"), "stamp") { out, _ ->
        out.writeText("classes")
        "{}"
      }
      assertFalse(entries[0].classesJar.exists())
      assertFalse(entries[1].classesJar.exists())
      assertTrue(entries[2].classesJar.exists())
    }
  }

  test("the converter stamp follows the converter, not the rest of the simulator host") {
    fixture { root ->
      val platform = root.child("android-36/android.jar", "platform")
      val host = File(root, "simulator-host.jar")
      fun writeHost(converter: String, other: String) =
        java.util.zip.ZipOutputStream(host.outputStream()).use { zip ->
          for ((name, text) in
            listOf(
              "${ApkConversionCache.CONVERTER_CLASSES}.class" to converter,
              "${ApkConversionCache.CONVERTER_CLASSES}\$Index.class" to converter,
              "ee/schimke/composeai/simulator/Navigator.class" to other,
            )) {
            zip.putNextEntry(java.util.zip.ZipEntry(name))
            zip.write(text.toByteArray())
            zip.closeEntry()
          }
        }
      val dex2jar = root.child("dex-tools.jar", "d2j")
      writeHost("converter v1", "navigator v1")
      val before = ApkConversionCache.converterStamp(listOf(host, dex2jar), platform)
      assertEquals(before, ApkConversionCache.converterStamp(listOf(dex2jar, host), platform))
      writeHost("converter v1", "navigator v2")
      assertEquals(before, ApkConversionCache.converterStamp(listOf(host, dex2jar), platform))
      writeHost("converter v2", "navigator v2")
      assertTrue(before != ApkConversionCache.converterStamp(listOf(host, dex2jar), platform))
      dex2jar.writeText("d2j v2")
      assertTrue(before != ApkConversionCache.converterStamp(listOf(host, dex2jar), platform))
    }
  }

  test("a rebuilt apk is converted from its previous build, which is then removed") {
    fixture { root ->
      val apk = root.child("app.apk", "build 1")
      val cache = ApkConversionCache(File(root, "cache"))
      val previousSeen = mutableListOf<File?>()
      val convert: (File, File?) -> String = { out, previous ->
        previousSeen += previous
        out.writeText("classes")
        ApkConversionCache.indexOf(out).writeText("index")
        "{}"
      }
      val first = cache.ensure(apk, "stamp", convert)
      assertTrue(ApkConversionCache.indexOf(first.classesJar).isFile, "the index is kept")
      apk.writeText("build 2")
      val second = cache.ensure(apk, "stamp", convert)

      assertEquals(listOf(null, first.classesJar), previousSeen)
      assertFalse(first.apkDir.exists(), "the superseded build is removed")
      assertTrue(second.classesJar.isFile)
    }
  }

  test("an entry in use is never pruned") {
    fixture { root ->
      val cache = ApkConversionCache(File(root, "cache"), keepApks = 1)
      val convert: (File, File?) -> String = { out, _ ->
        out.writeText("classes")
        "{}"
      }
      val running = cache.ensure(root.child("a.apk", "a"), "stamp", convert)
      cache.use(running).use {
        // A newer APK's conversion would evict the older one, but its simulator still runs.
        cache.ensure(root.child("b.apk", "b"), "stamp", convert)
        assertTrue(running.classesJar.isFile)
      }
      cache.ensure(root.child("c.apk", "c"), "stamp", convert)
      assertFalse(running.classesJar.exists(), "evicted once released")
    }
  }

  test("pruning deletes an entry but never its lock files") {
    fixture { root ->
      val cacheDir = File(root, "cache")
      val cache = ApkConversionCache(cacheDir, keepApks = 1)
      val convert: (File, File?) -> String = { out, _ ->
        out.writeText("classes")
        "{}"
      }
      val old = cache.ensure(root.child("a.apk", "a"), "stamp", convert)
      cache.use(old).close()
      cache.ensure(root.child("b.apk", "b"), "stamp", convert)
      assertFalse(old.apkDir.exists())
      // A waiter may hold these inodes: unlinking one would let a newcomer lock a fresh file.
      assertTrue(File(cacheDir, "${old.apkDir.name}.lock").isFile)
      assertTrue(File(cacheDir, "${old.apkDir.name}.inuse").isFile)
    }
  }

  test("the cache is held under its size cap") {
    fixture { root ->
      val cache = ApkConversionCache(File(root, "cache"), maxBytes = 25)
      val entries =
        (1..3).map { i ->
          cache
            .ensure(root.child("app$i.apk", "apk $i"), "stamp") { out, _ ->
              out.writeText("0123456789")
              "{}"
            }
            .also { it.apkDir.setLastModified(1_000L * i) }
        }
      // Each entry, with its summary and source path, is over the cap: only the newest is kept.
      assertFalse(entries[0].classesJar.exists())
      assertFalse(entries[1].classesJar.exists())
      assertTrue(entries[2].classesJar.exists())
    }
  }

  test("java versions parse to their feature release") {
    assertEquals(21, SimulatorJava.parseFeature("21.0.2"))
    assertEquals(25, SimulatorJava.parseFeature("25"))
    assertEquals(8, SimulatorJava.parseFeature("1.8.0_402"))
    assertEquals(26, SimulatorJava.parseFeature("26-ea"))
    assertNull(SimulatorJava.parseFeature("unknown"))
  }

  test("the first jdk that is new enough wins, skipping older ones") {
    fixture { root ->
      val old = jdk(root, "jdk17", "17.0.20")
      val new = jdk(root, "jdk25", "25.0.5")
      val result =
        SimulatorJava.resolve(
          explicit = null,
          env = { if (it == "JAVA_HOME") new.path else null },
          ownHome = old.path,
        )
      assertEquals(
        SimulatorJava.Result.Found(SimulatorJava.Java(File(new, "bin/java"), 25)),
        result,
      )
    }
  }

  test("an explicit jdk that is too old is an error, not a cue to look elsewhere") {
    fixture { root ->
      val old = jdk(root, "jdk17", "17.0.20")
      val new = jdk(root, "jdk25", "25.0.5")
      val result =
        SimulatorJava.resolve(
          explicit = File(old, "bin/java").path,
          env = { null },
          ownHome = new.path,
        )
      assertTrue(result is SimulatorJava.Result.NotFound)
      assertTrue(result.tried.single().contains("Java 17"), result.tried.toString())
    }
  }

  test("grte-linked jdk is detected by elf interpreter and path") {
    fixture { root ->
      val grteByElf = File(root, "grte-elf/bin/java")
      writeElf64WithInterp(grteByElf, "/usr/grte/v5/lib64/ld-linux-x86-64.so.2")
      assertEquals(
        "/usr/grte/v5/lib64/ld-linux-x86-64.so.2",
        SimulatorJava.elfInterpreter(grteByElf),
      )
      assertTrue(SimulatorJava.isGrteJdk(grteByElf))

      val standardByElf = File(root, "std-elf/bin/java")
      writeElf64WithInterp(standardByElf, "/lib64/ld-linux-x86-64.so.2")
      assertEquals("/lib64/ld-linux-x86-64.so.2", SimulatorJava.elfInterpreter(standardByElf))
      assertFalse(SimulatorJava.isGrteJdk(standardByElf))

      val grteByPath =
        File(root, "usr/local/buildtools/java/jdk/bin/java").apply {
          parentFile.mkdirs()
          writeText("#!/bin/sh")
        }
      assertNull(SimulatorJava.elfInterpreter(grteByPath))
      assertTrue(SimulatorJava.isGrteJdk(grteByPath))
    }
  }

  test("a grte-linked default jdk falls back to a standard system jdk when available") {
    fixture { root ->
      val grte = jdk(root, "usr/local/buildtools/java/jdk", "21.0.5")
      val system = jdk(root, "jvm/java-21-openjdk-amd64", "21.0.6")
      val result =
        SimulatorJava.resolve(
          explicit = null,
          env = { null },
          ownHome = grte.path,
          systemJdks = SimulatorJava.defaultSystemJdks(File(root, "jvm")),
        )
      assertEquals(
        SimulatorJava.Result.Found(SimulatorJava.Java(File(system, "bin/java"), 21)),
        result,
      )
    }
  }

  test("an explicit --java grte jdk is honored without falling back") {
    fixture { root ->
      val grte = jdk(root, "usr/local/buildtools/java/jdk", "21.0.5")
      val system = jdk(root, "jvm/java-21-openjdk-amd64", "21.0.6")
      val result =
        SimulatorJava.resolve(
          explicit = grte.path,
          env = { null },
          ownHome = system.path,
          systemJdks = listOf(system),
        )
      assertEquals(
        SimulatorJava.Result.Found(SimulatorJava.Java(File(grte, "bin/java"), 21)),
        result,
      )
    }
  }

  test("a grte-linked jdk is still used as a last resort when no standard jdk qualifies") {
    fixture { root ->
      val grte = jdk(root, "usr/local/buildtools/java/jdk", "21.0.5")
      val result =
        SimulatorJava.resolve(
          explicit = null,
          env = { null },
          ownHome = grte.path,
          systemJdks = emptyList(),
        )
      assertEquals(
        SimulatorJava.Result.Found(SimulatorJava.Java(File(grte, "bin/java"), 21)),
        result,
      )
    }
  }

  // -----------------------------------------------------------------------------------------------
  // The launched command
  test("the simulator command carries the options as system properties, apk first") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("/jdk/bin/java"),
        classpath = listOf(File("/lib-simulator/simulator-host.jar"), File("/sdk/android.jar")),
        apk = File("/apps/app.apk"),
        classes = listOf(File("/cache/classes.jar"), File("/extra.jar")),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = "w411dp-h891dp-xxhdpi",
            fontScale = "1.3",
            headless = true,
            control = true,
            installProviders = false,
            showAgent = false,
          ),
        robolectricProperties = mapOf("robolectric.offline" to "true"),
        robolectricJvmArgs = listOf("--add-opens=java.base/java.lang=ALL-UNNAMED"),
      )

    assertEquals("/jdk/bin/java", command.first())
    assertTrue("--add-opens=java.base/java.lang=ALL-UNNAMED" in command)
    assertTrue("-Djava.awt.headless=true" in command)
    // The host jar is the JVM's agent too, so a reload can hot-swap classes.
    assertTrue("-javaagent:/lib-simulator/simulator-host.jar" in command, "$command")
    for (property in
      listOf(
        "-Drobolectric.deviceconfig.sdk=35",
        "-Dcomposeai.simulator.qualifiers=w411dp-h891dp-xxhdpi",
        "-Dcomposeai.simulator.fontScale=1.3",
        "-Dcomposeai.simulator.control=stdio",
        "-Dcomposeai.simulator.skipProviders=true",
        "-Dcomposeai.simulator.showAgent=false",
        "-Drobolectric.offline=true",
      )) {
      assertTrue(property in command, "$property in $command")
    }
    assertEquals(
      listOf(
        AndroidSimulatorCommand.LAUNCH_MAIN,
        "/apps/app.apk",
        "/cache/classes.jar",
        "/extra.jar",
      ),
      command.takeLast(4),
    )
  }

  test("a window launch with the defaults sets neither headless nor control") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = false,
            control = false,
            installProviders = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertFalse(command.any { it.startsWith("-Djava.awt.headless") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.control") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.skipProviders") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.fontScale") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.showAgent") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.device") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.displays") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.launcher") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.globalStatusBar") })
  }

  test("the Wear launcher and its tiles become system properties") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            launcher = true,
            tiles = listOf(".StatusTile", "com.example.WeatherTile"),
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.launcher=true" in command)
    assertTrue("-Dcomposeai.simulator.tiles=.StatusTile,com.example.WeatherTile" in command)
  }

  test("the Wear global status bar flag becomes a system property") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("wear.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = AndroidSimulatorCommand.GLOBAL_STATUS_BAR_MIN_SDK,
            qualifiers = ApkFormFactor.WEAR.qualifiers,
            formFactor = ApkFormFactor.WEAR.id,
            globalStatusBar = true,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Drobolectric.deviceconfig.sdk=37" in command)
    assertTrue("-Dcomposeai.simulator.formFactor=wear" in command)
    assertTrue("-Dcomposeai.simulator.globalStatusBar=true" in command)
  }

  test("host natives lead java library path, and a user's own setting wins") {
    val libraryPath =
      AndroidSimulatorCommand.withJvmLibraryPath(
        listOf(File("/cache/host-natives/files/ab/linux-x86_64")),
        listOf("/usr/lib64", "", "/lib").joinToString(File.pathSeparator),
      )
    assertEquals(
      listOf(File("/cache/host-natives/files/ab/linux-x86_64").path, "/usr/lib64", "/lib"),
      libraryPath,
    )
    fun command(libraryPath: List<String>, jvmOptions: List<String> = emptyList()) =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            jvmOptions = jvmOptions,
            libraryPath = libraryPath,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue(command(emptyList()).none { it.startsWith("-Djava.library.path=") })
    val withUser = command(libraryPath, jvmOptions = listOf("-Djava.library.path=/mine"))
    val ours =
      withUser.indexOf("-Djava.library.path=${libraryPath.joinToString(File.pathSeparator)}")
    assertTrue(ours >= 0, withUser.toString())
    // The JVM takes the last -D, so the user's own must come after.
    assertTrue(withUser.indexOf("-Djava.library.path=/mine") > ours)
  }

  test("a device preset becomes a system property") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            device = "foldable",
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.device=foldable" in command)
    assertTrue("foldable" in AndroidSimulatorCommand.DEVICES)
  }

  test("each --display joins one system property") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            displays = listOf("1280x720@mdpi,name=TV", "rear"),
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.displays=1280x720@mdpi,name=TV;rear" in command)
  }

  test("a build fingerprint becomes a system property, and is absent by default") {
    fun command(fingerprint: String?) =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            fingerprint = fingerprint,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue(
      "-Dcomposeai.simulator.fingerprint=google/sim/sim:16/X/1:user/release-keys" in
        command("google/sim/sim:16/X/1:user/release-keys"),
    )
    assertTrue(command(null).none { it.startsWith("-Dcomposeai.simulator.fingerprint") })
  }

  test("a launcher launch passes the home screen and the widgets to place") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            launcher = true,
            widgets = listOf("WeatherAppWidgetReceiver", "com.example.CounterWidgetReceiver"),
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.launcher=true" in command)
    assertTrue(
      "-Dcomposeai.simulator.widgets=WeatherAppWidgetReceiver;com.example.CounterWidgetReceiver" in
        command,
    )
  }

  test("a max heap becomes the simulator jvm's -Xmx") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            maxHeap = "2g",
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Xmx2g" in command)
    assertTrue(command.indexOf("-Xmx2g") < command.indexOf("-cp"))
  }

  test("the simulator heap defaults to an eighth of the machine, within bounds") {
    val gb = 1L shl 30
    assertEquals("2048m", AndroidSimulatorCommand.defaultMaxHeap(64 * gb))
    assertEquals("2048m", AndroidSimulatorCommand.defaultMaxHeap(16 * gb))
    assertEquals("1024m", AndroidSimulatorCommand.defaultMaxHeap(8 * gb))
    assertEquals("768m", AndroidSimulatorCommand.defaultMaxHeap(2 * gb))
    assertEquals("768m", AndroidSimulatorCommand.defaultMaxHeap(null))
  }

  test("every simulator collects periodically, so idle graphics release their native memory") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue(command.indexOf("-XX:G1PeriodicGCInterval=5000") in 1 until command.indexOf("-cp"))
  }

  test("the converter runs on a capped serial heap and exits on running out") {
    val command =
      AndroidSimulatorCommand.converterCommand(
        java = File("java"),
        converterJars = listOf(File("host.jar"), File("dex2jar.jar")),
        apk = File("app.apk"),
        out = File("classes.jar"),
        androidJar = File("android.jar"),
        heap = AndroidSimulatorCommand.CONVERTER_HEAPS.first(),
      )
    assertEquals("-Xmx1g", command[1])
    assertTrue("-XX:+UseSerialGC" in command)
    assertTrue("-XX:+ExitOnOutOfMemoryError" in command)
    assertEquals(
      listOf(AndroidSimulatorCommand.CONVERTER_MAIN, "app.apk", "classes.jar", "android.jar"),
      command.takeLast(4),
    )
    assertTrue(AndroidSimulatorCommand.CONVERTER_HEAPS.size > 1, "a retry with a larger heap")
  }

  test("no home screen without --launcher") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.launcher") })
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.widgets") })
  }

  test("a network mode becomes a system property and java net is opened") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            network = "cellular,airplane",
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.network=cellular,airplane" in command)
    assertTrue("--add-opens=java.base/java.net=ALL-UNNAMED" in command)
    assertTrue(
      AndroidSimulatorCommand.NETWORK_MODES.containsAll(listOf("offline", "captive", "airplane")),
    )
  }

  test("each simulator JVM gets the shared state and its own device's") {
    val state =
      """{"schema":"android-simulator-state/v1","battery":[{"level":50}],""" +
        """"devices":{"watch":{"battery":[{"level":20}]}}}"""
    fun property(
      formFactor: String,
      dataLayer: AndroidSimulatorCommand.DataLayerNode?,
      stateDevice: String? = null,
    ) =
      AndroidSimulatorCommand.simulatorCommand(
          java = File("java"),
          classpath = emptyList(),
          apk = File("app.apk"),
          classes = emptyList(),
          options =
            AndroidSimulatorCommand.Options(
              sdk = 35,
              qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
              fontScale = null,
              headless = true,
              control = true,
              installProviders = true,
              formFactor = formFactor,
              state = state,
              dataLayer = dataLayer,
              stateDevice = stateDevice,
            ),
          robolectricProperties = emptyMap(),
          robolectricJvmArgs = emptyList(),
        )
        .single { it.startsWith("-Dcomposeai.simulator.state=") }
        .removePrefix("-Dcomposeai.simulator.state=")
    val watch = property(ApkFormFactor.WEAR.id, null)
    assertTrue(""""level":20""" in watch, watch)
    assertFalse("devices" in watch, watch)
    val phone = property(ApkFormFactor.PHONE.id, null)
    assertFalse(""""level":20""" in phone, phone)
    // The launcher's own name for a device (its Data Layer node) is not an --app name: the form
    // factor decides, so a car app beside --install apps is still `car`.
    val implicit =
      property(ApkFormFactor.PHONE.id, AndroidSimulatorCommand.DataLayerNode(0, "watch"))
    assertFalse(""""level":20""" in implicit, implicit)
    // An --app device's name wins over the form factor, with or without a Data Layer node.
    val lone = property(ApkFormFactor.PHONE.id, null, stateDevice = "watch")
    assertTrue(""""level":20""" in lone, lone)
  }

  test("a Wear OS companion app becomes a system property, decided in the simulator when unset") {
    fun command(wearCompanion: String?) =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            wearCompanion = wearCompanion,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.wearCompanion=samsung" in command("samsung"))
    // Unset, the simulator picks: none for a phone alone, pixel when paired.
    assertFalse(command(null).any { it.startsWith("-Dcomposeai.simulator.wearCompanion") })
    assertEquals(
      listOf("none", "pixel", "samsung", "wearos"),
      AndroidSimulatorCommand.WEAR_COMPANIONS,
    )
  }

  test("a Play services state becomes a system property, and installed is the default") {
    fun command(playServices: String?) =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            playServices = playServices,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.playServices=none" in command("none"))
    assertFalse(command(null).any { it.startsWith("-Dcomposeai.simulator.playServices") })
    assertTrue(
      AndroidSimulatorCommand.PLAY_SERVICES_STATES.containsAll(
        listOf("installed", "none", "outdated"),
      ),
    )
  }

  test("Firebase emulator and project options become system properties") {
    val cmd =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            firebaseEmulator = "auto",
            firebaseProject = "demo-proj",
            firebaseLive = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.firebase.emulators=auto" in cmd)
    assertTrue("-Dcomposeai.simulator.firebase.project=demo-proj" in cmd)
    assertTrue("-Dcomposeai.simulator.firebase.live=true" in cmd)
  }

  test("disablePlugins option becomes system property and plugin flags skip positional") {
    val cmd =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = AndroidSimulatorCommand.DEFAULT_QUALIFIERS,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            disablePlugins = listOf("gms-ads", "firebase"),
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.disablePlugins=gms-ads,firebase" in cmd)
    assertEquals(
      "app.apk",
      firstSimulatorPositional(
        listOf("--plugin", "custom.jar", "--disable-plugin", "gms-ads", "app.apk"),
      ),
    )
  }

  test("a wear launch passes the round watch display and its form factor") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("watch.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = ApkFormFactor.WEAR.qualifiers,
            formFactor = ApkFormFactor.WEAR.id,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.qualifiers=w227dp-h227dp-round-watch-xhdpi" in command)
    assertTrue("-Dcomposeai.simulator.formFactor=wear" in command)
    assertFalse(command.any { it.startsWith("-Dcomposeai.simulator.launchActivity") })
  }

  test("a glimmer launch names the projected activity to start") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("glasses.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = ApkFormFactor.GLIMMER.qualifiers,
            formFactor = ApkFormFactor.GLIMMER.id,
            launchActivity = "com.example.GlassesActivity",
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.launchActivity=com.example.GlassesActivity" in command)
  }

  test("a simulator and robolectric from different releases are reported") {
    val sidecar = listOf(File("0109-robolectric-4.17.jar"), File("0126-shadows-framework-4.17.jar"))
    assertNull(
      AndroidSimulatorCommand.robolectricMismatch(listOf(File("simulator-4.17.jar")), sidecar),
    )
    assertEquals(
      "Robolectric simulator 4.18-beta-1 runs on the sidecar's Robolectric 4.17",
      AndroidSimulatorCommand.robolectricMismatch(
        listOf(File("simulator-4.18-beta-1.jar")),
        sidecar,
      ),
    )
  }

  test("a watch face format launch runs the dwf runtime and passes the wff apk and package") {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("DeclarativeWatchFaceRuntime.apk"),
        classes = listOf(File("dwf-classes.jar")),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 36,
            qualifiers = ApkFormFactor.WEAR.qualifiers,
            formFactor = ApkFormFactor.WEAR.id,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            launcher = true,
            noLaunch = true,
            watchface = "com.google.wear.watchface.simpledigital",
            wffApks = listOf(File("SimpleDigital.apk")),
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.launcher=true" in command)
    assertTrue("-Dcomposeai.simulator.noLaunch=true" in command)
    assertTrue("-Dcomposeai.simulator.watchface=com.google.wear.watchface.simpledigital" in command)
    assertTrue("-Dcomposeai.simulator.wffApks=SimpleDigital.apk" in command)
    assertEquals(
      listOf(
        AndroidSimulatorCommand.LAUNCH_MAIN,
        "DeclarativeWatchFaceRuntime.apk",
        "dwf-classes.jar",
      ),
      command.takeLast(3),
    )
  }

  test("a paired launch scopes --watchface and noLaunch to the watch so the phone still starts") {
    val phone = LaunchTopology.App("phone", File("phone.apk"))
    val watch = LaunchTopology.App("watch", File("watch.apk"))
    val topology = listOf(phone, watch)
    val base =
      AndroidSimulatorCommand.Options(
        sdk = 36,
        qualifiers = ApkFormFactor.PHONE.qualifiers,
        formFactor = ApkFormFactor.PHONE.id,
        globalStatusBar = true,
        fontScale = null,
        headless = true,
        control = true,
        installProviders = true,
        launcher = false,
        noLaunch = false,
        watchface = "com.example.watch/.AnalogFace",
        tiles = listOf(".WeatherTile"),
      )
    val phoneOptions =
      AndroidSimulatorCommand.deviceOptions(
        options = base,
        topology = topology,
        primaryDevice = "phone",
        hasWatch = true,
        pairQualifiers = null,
        app = phone,
      )
    val watchOptions =
      AndroidSimulatorCommand.deviceOptions(
        options = base,
        topology = topology,
        primaryDevice = "phone",
        hasWatch = true,
        pairQualifiers = null,
        app = watch,
      )
    assertFalse(phoneOptions.noLaunch)
    assertFalse(phoneOptions.launcher)
    assertFalse(phoneOptions.globalStatusBar)
    assertNull(phoneOptions.watchface)
    assertTrue(phoneOptions.tiles.isEmpty())

    assertTrue(watchOptions.noLaunch)
    assertTrue(watchOptions.launcher)
    assertTrue(watchOptions.globalStatusBar)
    assertEquals("com.example.watch/.AnalogFace", watchOptions.watchface)
    assertEquals(listOf(".WeatherTile"), watchOptions.tiles)
    // The watch picks its own network, Bluetooth through its phone first.
    assertNull(phoneOptions.network)
    assertEquals("wear", watchOptions.network)
  }

  test("a paired watch picks its network as Wear OS does, given what the phone has") {
    assertEquals("wear", SimulatorJvm.pairedWatchNetwork(null))
    assertEquals("wear", SimulatorJvm.pairedWatchNetwork("cellular"))
    assertEquals("wear,airplane", SimulatorJvm.pairedWatchNetwork("wifi,airplane"))
    assertEquals("wear,lte", SimulatorJvm.pairedWatchNetwork("wifi, lte"))
    assertEquals("wear,lte,no-wifi", SimulatorJvm.pairedWatchNetwork("wear,lte,no-wifi"))
    // Nothing for either to reach.
    assertEquals("wear,no-wifi", SimulatorJvm.pairedWatchNetwork("offline"))
    assertEquals("wear,no-wifi", SimulatorJvm.pairedWatchNetwork("captive"))
  }

  test("the home app is the first device's, not the paired watch's") {
    val phone = LaunchTopology.App("phone", File("notes.apk"))
    val home = LaunchTopology.App("phone", File("launcher.apk"))
    val watch = LaunchTopology.App("watch", File("watch.apk"))
    val topology = listOf(phone, home, watch)
    val base =
      AndroidSimulatorCommand.Options(
        sdk = 36,
        qualifiers = ApkFormFactor.PHONE.qualifiers,
        formFactor = ApkFormFactor.PHONE.id,
        fontScale = null,
        headless = true,
        control = true,
        installProviders = true,
        properties = mapOf(AndroidSimulatorCommand.HOME_PROPERTY to "com.example.launcher"),
      )
    fun optionsOf(app: LaunchTopology.App) =
      AndroidSimulatorCommand.deviceOptions(
        options = base,
        topology = topology,
        primaryDevice = "phone",
        hasWatch = true,
        pairQualifiers = null,
        app = app,
      )
    assertEquals(
      "com.example.launcher",
      optionsOf(phone).properties[AndroidSimulatorCommand.HOME_PROPERTY],
    )
    assertEquals(
      "com.example.launcher",
      optionsOf(home).properties[AndroidSimulatorCommand.HOME_PROPERTY],
    )
    assertTrue(optionsOf(home).noLaunch)
    assertNull(optionsOf(watch).properties[AndroidSimulatorCommand.HOME_PROPERTY])
  }

  test("secondary devices in a multi-app topology get their own form factor and qualifiers") {
    val phone = LaunchTopology.App("phone", File("app.apk"), named = true)
    val tv = LaunchTopology.App("livingroom", File("tv.apk"), named = true)
    val glasses = LaunchTopology.App("glasses", File("glasses.apk"), named = true)
    val phoneWithGlasses = LaunchTopology.App("phone-2", File("glasses.apk"), named = true)
    val xr = LaunchTopology.App("xr", File("app.apk"), named = true)
    val quest = LaunchTopology.App("quest", File("quest.apk"), named = true)
    val topology = listOf(phone, tv, glasses, phoneWithGlasses, xr, quest)
    val detected =
      mapOf(
        File("app.apk") to ApkFormFactor.Detected(ApkFormFactor.PHONE, null),
        File("tv.apk") to ApkFormFactor.Detected(ApkFormFactor.TV, null),
        File("glasses.apk") to
          ApkFormFactor.Detected(
            ApkFormFactor.GLIMMER,
            "ee.schimke.terrazzo.glasses.GlassesRoomActivity",
          ),
        File("quest.apk") to ApkFormFactor.Detected(ApkFormFactor.QUEST, null),
      )
    val base =
      AndroidSimulatorCommand.Options(
        sdk = 36,
        qualifiers = ApkFormFactor.PHONE.qualifiers,
        formFactor = ApkFormFactor.PHONE.id,
        device = "tablet",
        fontScale = null,
        headless = true,
        control = true,
        installProviders = true,
      )
    fun optionsOf(app: LaunchTopology.App) =
      AndroidSimulatorCommand.deviceOptions(
        options = base,
        topology = topology,
        primaryDevice = "phone",
        hasWatch = false,
        pairQualifiers = null,
        app = app,
        inspect = { detected.getValue(it) },
      )

    val tvOpts = optionsOf(tv)
    assertEquals(ApkFormFactor.TV.id, tvOpts.formFactor)
    assertEquals(ApkFormFactor.TV.qualifiers, tvOpts.qualifiers)
    assertNull(tvOpts.device)

    val glassesOpts = optionsOf(glasses)
    assertEquals(ApkFormFactor.GLIMMER.id, glassesOpts.formFactor)
    assertEquals(ApkFormFactor.GLIMMER.qualifiers, glassesOpts.qualifiers)
    assertEquals("ee.schimke.terrazzo.glasses.GlassesRoomActivity", glassesOpts.launchActivity)
    assertFalse(glassesOpts.projectedGlasses)

    val phoneGlassesOpts = optionsOf(phoneWithGlasses)
    assertEquals(ApkFormFactor.PHONE.id, phoneGlassesOpts.formFactor)
    assertNull(phoneGlassesOpts.launchActivity)
    assertTrue(phoneGlassesOpts.projectedGlasses)

    val xrOpts = optionsOf(xr)
    assertEquals(ApkFormFactor.XR.id, xrOpts.formFactor)
    assertEquals(ApkFormFactor.XR.qualifiers, xrOpts.qualifiers)

    val questOpts = optionsOf(quest)
    assertEquals(ApkFormFactor.QUEST.id, questOpts.formFactor)
    assertEquals(ApkFormFactor.QUEST.qualifiers, questOpts.qualifiers)
  }

  test(
    "default location option forwards composeai simulator location property and is allowed in state launch",
  ) {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = emptyList(),
        apk = File("app.apk"),
        classes = listOf(File("classes.jar")),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = ApkFormFactor.PHONE.qualifiers,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            location = "London",
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.location=London" in command)
    val flags =
      StateFiles.launchFlags(
        kotlinx.serialization.json.buildJsonObject {
          put("location", kotlinx.serialization.json.JsonPrimitive("London"))
        },
        "test",
      )
    assertEquals(listOf("London"), flags["--location"])
  }

  test("cliVersion uses implementationVersion or falls back to dev and USAGE lists version flags") {
    assertEquals("1.2.0", AndroidSimulatorCommand.cliVersion("1.2.0"))
    assertEquals("dev", AndroidSimulatorCommand.cliVersion(null))
    assertEquals("dev", AndroidSimulatorCommand.cliVersion("  "))
    assertTrue("--version, -V" in AndroidSimulatorCommand.USAGE)
    assertTrue("android-simulator" in AndroidSimulatorCommand.USAGE_SYNOPSIS)
  }

  test("api 37 lazy dex stays enabled with extra jar and skips duplicate apk arg") {
    val apk = File("app.apk")
    val extraJar = File("extra.jar")
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = listOf(File("android.jar")),
        apk = apk,
        classes = listOf(apk, extraJar),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 37,
            qualifiers = ApkFormFactor.PHONE.qualifiers,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertTrue("-Dcomposeai.simulator.dexTranslator=apksim" in command)
    assertTrue("-Dcomposeai.simulator.singleShadowMap=true" in command)
    assertEquals(1, command.count { it == apk.path })
    assertTrue(extraJar.path in command)

    // Pre-converted classes.jar (e.g., SimulatorBundle or --instrument) keeps eager path.
    val eagerCommand =
      AndroidSimulatorCommand.simulatorCommand(
        java = File("java"),
        classpath = listOf(File("android.jar")),
        apk = apk,
        classes = listOf(File("classes.jar")),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 37,
            qualifiers = ApkFormFactor.PHONE.qualifiers,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assertFalse("-Dcomposeai.simulator.dexTranslator=apksim" in eagerCommand)
  }
}

private fun fixture(block: (File) -> Unit) {
  val root = Files.createTempDirectory("launch").toFile()
  try {
    block(root)
  } finally {
    root.deleteRecursively()
  }
}

private fun File.child(name: String, text: String = name): File =
  File(this, name).apply {
    parentFile.mkdirs()
    writeText(text)
  }

// -----------------------------------------------------------------------------------------------
// The Android SDK
private fun File.sdk(level: Int): File = also { child("platforms/android-$level/android.jar") }

// -----------------------------------------------------------------------------------------------
// SimulatorJava
private fun jdk(root: File, name: String, version: String): File =
  File(root, name).apply {
    child("release", "IMPLEMENTOR=\"x\"\nJAVA_VERSION=\"$version\"\n")
    child("bin/java", "#!/bin/sh")
  }

private fun writeElf64WithInterp(file: File, interpreter: String) {
  val interpBytes = (interpreter + "\u0000").toByteArray(Charsets.UTF_8)
  val phoff = 64
  val phentsize = 56
  val interpOffset = phoff + phentsize
  val total = interpOffset + interpBytes.size
  val buf = java.nio.ByteBuffer.allocate(total).order(java.nio.ByteOrder.LITTLE_ENDIAN)
  buf.put(0, 0x7f.toByte())
  buf.put(1, 'E'.code.toByte())
  buf.put(2, 'L'.code.toByte())
  buf.put(3, 'F'.code.toByte())
  buf.put(4, 2.toByte()) // ELF64
  buf.put(5, 1.toByte()) // little-endian
  buf.putLong(32, phoff.toLong())
  buf.putShort(54, phentsize.toShort())
  buf.putShort(56, 1.toShort())
  // PT_INTERP program header
  buf.putInt(phoff, 3)
  buf.putLong(phoff + 8, interpOffset.toLong())
  buf.putLong(phoff + 32, interpBytes.size.toLong())
  buf.position(interpOffset)
  buf.put(interpBytes)
  file.parentFile.mkdirs()
  file.writeBytes(buf.array())
}

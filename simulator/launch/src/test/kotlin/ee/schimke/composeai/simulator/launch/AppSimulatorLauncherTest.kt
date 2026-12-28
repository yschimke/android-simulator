package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.rules.TemporaryFolder

val AppSimulatorLauncherTest by testSuite {
  testFixture { AppSimulatorLauncherFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("host builds of native libraries go ahead of the JVM's own library path") {
        val natives =
          HostNatives.Resolution(
            listOf(File("/opt/host-natives/files/ab/linux-x86_64")),
            mapOf("jna.boot.library.path" to "/opt/host-natives/files/cd/linux-x86_64"),
          )
        val path = AppSimulatorLauncher.libraryPath(natives, default = "/usr/lib64:/lib")
        assertEquals(listOf("/opt/host-natives/files/ab/linux-x86_64", "/usr/lib64", "/lib"), path)
        assertEquals(
          emptyList(),
          AppSimulatorLauncher.libraryPath(HostNatives.Resolution.NONE, "/usr/lib64"),
          "none leaves the JVM's default as it is",
        )
        val command =
          AppSimulatorLauncher.command(
            environment,
            AppSimulatorLaunch(mapOf(AppSimulatorDevice.PHONE to File("/apps/phone.apk"))),
            AppSimulatorDevice.PHONE,
            File("/apps/phone.apk"),
            File("/cache/classes.jar"),
            hubAddress = null,
            robolectricProperties = emptyMap(),
            physicalMemoryBytes = 16L shl 30,
            deviceProperties = natives.properties,
            pluginJars = emptyList(),
            libraryPath = path,
          )
        assertEquals(
          "/opt/host-natives/files/ab/linux-x86_64:/usr/lib64:/lib",
          properties(command)["java.library.path"],
        )
        assertEquals(
          "/opt/host-natives/files/cd/linux-x86_64",
          properties(command)["jna.boot.library.path"],
        )
      }

      test("a phone runs one simulator JVM with a control channel and no launcher JVM") {
        val command =
          AppSimulatorLauncher.command(
            environment,
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File("/apps/phone.apk")),
              network = "offline",
            ),
            AppSimulatorDevice.PHONE,
            File("/apps/phone.apk"),
            File("/cache/classes.jar"),
            hubAddress = null,
            robolectricProperties = mapOf("robolectric.offline" to "true"),
            physicalMemoryBytes = 16L shl 30,
          )
        assertEquals("/jdk/bin/java", command.first())
        assertTrue("-Xmx2048m" in command, "an eighth of 16 GB, capped at 2 GB")
        assertTrue("-javaagent:/lib-simulator/simulator-host-1.jar" in command)
        assertEquals(
          listOf(SimulatorJvm.LAUNCH_MAIN, "/apps/phone.apk", "/cache/classes.jar"),
          command.takeLast(3),
        )
        val props = properties(command)
        assertEquals("stdio", props[SimulatorJvm.PROPERTY_CONTROL])
        assertEquals("phone", props[SimulatorJvm.PROPERTY_FORM_FACTOR])
        assertEquals("w360dp-h640dp-hdpi", props[SimulatorJvm.PROPERTY_QUALIFIERS])
        assertEquals("offline", props[SimulatorJvm.PROPERTY_NETWORK])
        assertEquals("true", props["robolectric.offline"])
        assertNull(props[SimulatorJvm.PROPERTY_DATALAYER_HUB], "a lone phone is not paired")
        assertNull(props[SimulatorJvm.PROPERTY_LAUNCHER])
        assertTrue("-Djava.awt.headless=true" in command)
      }

      test(
        "jailed pooled bind on API 37 passes dexTranslator=apksim and omits duplicate classes jar",
      ) {
        val apk = File("/apps/phone.apk")
        val launch = AppSimulatorLaunch(mapOf(AppSimulatorDevice.PHONE to apk), sdk = 37)
        val line =
          AppSimulatorLauncher.pooledBindLine(
            environment = environment,
            launch = launch,
            device = AppSimulatorDevice.PHONE,
            apk = apk,
            classes = apk,
            apkIn = File("/slot/app.apk"),
            classesIn = null,
            robolectricProperties = emptyMap(),
            extraDeviceProperties = emptyMap(),
            libraryPath = emptyList(),
          )
        assertTrue("\"apk\":\"/slot/app.apk\"" in line, line)
        assertTrue(
          "\"classes\":[]" in line,
          "lazy DEX must not send a duplicate classes.jar: $line",
        )
        assertTrue("\"composeai.simulator.dexTranslator\":\"apksim\"" in line, line)
        assertTrue(
          "\"composeai.simulator.dexTranslator.androidJar\":\"${environment.androidJar.path}\"" in
            line,
          line,
        )
      }

      test("useLazyApksimDex honors launch-level dexTranslator override before conversion") {
        assertTrue(AppSimulatorLauncher.useLazyApksimDex(37, emptyMap()))
        assertFalse(AppSimulatorLauncher.useLazyApksimDex(36, emptyMap()))
        assertFalse(
          AppSimulatorLauncher.useLazyApksimDex(
            37,
            mapOf("composeai.simulator.dexTranslator" to "dex2jar"),
          ),
        )
        assertTrue(
          AppSimulatorLauncher.useLazyApksimDex(
            36,
            mapOf("composeai.simulator.dexTranslator" to "apksim"),
          ),
        )
      }

      test("a watch app with complication sources gets the system UI only in its foreground JVM") {
        val apk =
          BinaryManifests.apk(
            tmp.newFile("watch.apk"),
            BinaryManifests.manifest(
              "com.example.watch",
              extraStrings =
                listOf("android.support.wearable.complications.ACTION_COMPLICATION_UPDATE_REQUEST"),
            ),
          )
        val launch = AppSimulatorLaunch(mapOf(AppSimulatorDevice.WATCH to apk))
        fun launcher(deviceProperties: Map<String, String>) =
          properties(
            AppSimulatorLauncher.command(
              environment,
              launch,
              AppSimulatorDevice.WATCH,
              apk,
              File("/cache/w.jar"),
              hubAddress = null,
              robolectricProperties = emptyMap(),
              deviceProperties = deviceProperties,
              pluginJars = emptyList(),
            ),
          )[SimulatorJvm.PROPERTY_LAUNCHER]
        assertEquals("true", launcher(emptyMap()))
        assertNull(
          launcher(mapOf(SimulatorJvm.PROPERTY_DEVICE_BACKGROUND to "true")),
          "a background app or secondary process adds none of its widgets or sources",
        )
      }

      test("a paired watch joins the hub as the watch node, round") {
        val launch =
          AppSimulatorLaunch(
            mapOf(
              AppSimulatorDevice.PHONE to File("/apps/phone.apk"),
              AppSimulatorDevice.WATCH to File("/apps/watch.apk"),
            ),
            launcher = true,
            maxHeap = "1g",
          )
        val command =
          AppSimulatorLauncher.command(
            environment,
            launch,
            AppSimulatorDevice.WATCH,
            File("/apps/watch.apk"),
            File("/cache/w.jar"),
            hubAddress = "41234",
            robolectricProperties = emptyMap(),
          )
        val props = properties(command)
        assertEquals("wear", props[SimulatorJvm.PROPERTY_FORM_FACTOR])
        assertEquals("w227dp-h227dp-round-watch-xhdpi", props[SimulatorJvm.PROPERTY_QUALIFIERS])
        assertEquals("41234", props[SimulatorJvm.PROPERTY_DATALAYER_HUB])
        assertEquals("watch-sim", props[SimulatorJvm.PROPERTY_DATALAYER_NODE])
        assertEquals("Simulated Watch", props[SimulatorJvm.PROPERTY_DATALAYER_NAME])
        assertEquals("true", props[SimulatorJvm.PROPERTY_LAUNCHER])
        assertTrue("-Xmx1g" in command)
      }

      test("a Watch Face Format face runs on the DWF runtime, over the watch's system UI") {
        val face =
          BinaryManifests.apk(
            tmp.newFile("face.apk"),
            BinaryManifests.manifest(
              "com.example.face",
              extraStrings = listOf("com.google.wear.watchface.format.version"),
            ),
            mapOf("res/raw/watchface.xml" to ByteArray(1)),
          )
        val app =
          BinaryManifests.apk(
            tmp.newFile("app.apk"),
            BinaryManifests.manifest("com.example.app"),
            mapOf("classes.dex" to ByteArray(1)),
          )
        val runtime = tmp.newFile("DeclarativeWatchFaceRuntime.apk")
        assertEquals(runtime, AppSimulatorLauncher.hostApk(face, runtime))
        assertEquals(
          face,
          AppSimulatorLauncher.hostApk(face, null),
          "no runtime: the face as it is",
        )
        assertEquals(app, AppSimulatorLauncher.hostApk(app, runtime), "an app runs as itself")

        val command =
          AppSimulatorLauncher.command(
            environment = environment,
            launch =
              AppSimulatorLaunch(
                apks = mapOf(AppSimulatorDevice.WATCH to face),
                dwfRuntime = runtime,
              ),
            device = AppSimulatorDevice.WATCH,
            apk = runtime,
            classes = File("/cache/runtime.jar"),
            hubAddress = null,
            robolectricProperties = emptyMap(),
            physicalMemoryBytes = null,
            deviceProperties = AppSimulatorLauncher.watchFaceProperties(face, "com.example.face"),
          )
        val p = properties(command)
        assertEquals(face.path, p["composeai.simulator.wffApks"])
        assertEquals("com.example.face", p["composeai.simulator.watchface"])
        assertEquals("true", p["composeai.simulator.launcher"], "the face is the watch's home")
        assertEquals(
          "true",
          p["composeai.simulator.noLaunch"],
          "the runtime has no activity to show",
        )
      }

      test("webview none reaches the simulator, and the default sets nothing") {
        fun webview(launch: AppSimulatorLaunch): String? =
          properties(
            AppSimulatorLauncher.command(
              environment,
              launch,
              AppSimulatorDevice.PHONE,
              File("/a.apk"),
              File("/c.jar"),
              hubAddress = null,
              robolectricProperties = emptyMap(),
            ),
          )[SimulatorJvm.PROPERTY_WEBVIEW]
        val apks = mapOf(AppSimulatorDevice.PHONE to File("/a.apk"))
        assertEquals("none", webview(AppSimulatorLaunch(apks, webview = "none")))
        assertEquals(null, webview(AppSimulatorLaunch(apks)))
        assertFailsWith<IllegalArgumentException> {
          AppSimulatorLaunch(apks, webview = "robolectric")
        }
      }

      test("a launch's own properties win over the launcher's") {
        val command =
          AppSimulatorLauncher.command(
            environment,
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File("/a.apk")),
              properties = mapOf(SimulatorJvm.PROPERTY_QUALIFIERS to "w411dp-h891dp-xxhdpi"),
            ),
            AppSimulatorDevice.PHONE,
            File("/a.apk"),
            File("/c.jar"),
            hubAddress = null,
            robolectricProperties = emptyMap(),
          )
        assertEquals("w411dp-h891dp-xxhdpi", properties(command)[SimulatorJvm.PROPERTY_QUALIFIERS])
      }

      test("java is found by its release file and must be 21 or newer") {
        fun jdk(name: String, version: String): File =
          File(tmp.root, name).apply {
            File(this, "bin").mkdirs()
            File(this, "bin/java").apply {
              writeText("#!/bin/sh\n")
              setExecutable(true)
            }
            File(this, "release").writeText("IMPLEMENTOR=\"x\"\nJAVA_VERSION=\"$version\"\n")
          }
        val old = jdk("jdk17", "17.0.9")
        val new = jdk("jdk21", "21.0.2")
        assertEquals(17, AppSimulatorLauncher.featureVersion(old))
        assertEquals(
          File(new, "bin/java"),
          AppSimulatorLauncher.javaBinary {
            if (it == AppSimulatorLauncher.JAVA_ENV) new.path else null
          },
        )
        assertEquals(
          File(new, "bin/java"),
          AppSimulatorLauncher.javaBinary {
            if (it == AppSimulatorLauncher.JAVA_ENV) File(new, "bin/java").path else null
          },
        )
      }

      /**
       * Phone, watch and a pair on the real simulator. Off unless `APP_SIMULATOR_E2E_DIR` holds
       * `phone.apk`, `watch.apk` and a same-package pair `pairphone.apk` / `pairwatch.apk`, built
       * from `samples/datalayer` (the phone's button messages every connected node; the watch shows
       * "Watch got hi 1"; that README has the commands), and the sidecars are found as on a server
       * (`ANDROID_SIMULATOR_HOME`, or `-Dcomposeai.cli.lib…Dir`). Writes `launcher-results.json`
       * there: time to ready, RSS of each session's JVMs.
       */
      test("phone, watch and paired sessions run on the real simulator") {
        val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
        assumeTrue(e2e != null && File(e2e!!, "phone.apk").isFile, "APP_SIMULATOR_E2E_DIR not set")
        val reason = AppSimulatorLauncher.unavailableReason()
        assertNull(reason, reason)
        val results = linkedMapOf<String, String>()
        for ((label, apks) in
          listOf(
            "phone" to mapOf(AppSimulatorDevice.PHONE to "phone.apk"),
            "watch" to mapOf(AppSimulatorDevice.WATCH to "watch.apk"),
            "paired" to
              mapOf(
                AppSimulatorDevice.PHONE to "pairphone.apk",
                AppSimulatorDevice.WATCH to "pairwatch.apk",
              ),
          )) {
          val events = CopyOnWriteArrayList<String>()
          val t0 = System.nanoTime()
          AppSimulatorLauncher.start(
              AppSimulatorLaunch(apks.mapValues { File(e2e, it.value) }, network = "offline"),
              // As a server runs them: every child JVM on a clean environment, nothing inherited.
              AppSimulatorHost(
                processBuilder = { command ->
                  ProcessBuilder(command).also {
                    it.environment().clear()
                    it.environment()["PATH"] = "/usr/bin:/bin"
                  }
                },
              ),
            ) { device, event ->
              events += "${device.id}:${event["event"]}"
            }
            .use { session ->
              assertTrue(
                session.awaitReady(180_000),
                "$label never ready: ${session.devices.associateWith { session.stderrTail(it).takeLast(5) }}",
              )
              val readyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
              for (device in session.devices) {
                val shot = session.command(device, cmd("screenshot")) as JsonObject
                val png = Base64.getDecoder().decode((shot["png"] as JsonPrimitive).content)
                File(e2e, "launcher-$label-${device.id}.png").writeBytes(png)
                if (device == AppSimulatorDevice.WATCH) {
                  assertEquals(JsonPrimitive(454), shot["width"])
                }
              }
              if (label == "paired") {
                awaitTrue("the pair never connected") {
                  ((session.command(AppSimulatorDevice.PHONE, cmd("dataLayer")) as JsonObject)[
                      "peers"]
                      as JsonArray)
                    .isNotEmpty()
                }
                awaitTrue("the watch never got the phone's message") {
                  session.command(AppSimulatorDevice.PHONE, tap())
                  texts(session, AppSimulatorDevice.WATCH).any { it.startsWith("Watch got hi") }
                }
              } else {
                val device = session.devices.single()
                val label0 = if (device == AppSimulatorDevice.WATCH) "Watch" else "Phone"
                awaitTrue("no tap reached the app") {
                  session.command(device, tap())
                  texts(session, device).none { it == "$label0: 0 taps" }
                }
              }
              Thread.sleep(3_000)
              val rssMb = session.pids().sumOf { rssKb(it) } / 1024
              session.pause()
              session.resume()
              assertTrue(session.command(session.devices.first(), cmd("ping")) != null)
              results[label] = "ready ${readyMs}ms, ${session.pids().size} JVM(s), ${rssMb} MB"
            }
        }
        File(e2e, "launcher-results.json")
          .writeText(
            JsonObject(results.mapValues { JsonPrimitive(it.value) }).toString(),
          )
      }

      test("the launcher's id is the one sent, whatever the command carried") {
        val line =
          AppSimulatorLauncher.commandLine(
            7,
            buildJsonObject {
              put("id", 1)
              put("cmd", "tap")
            },
          )
        assertEquals(
          buildJsonObject {
            put("id", 7)
            put("cmd", "tap")
          },
          kotlinx.serialization.json.Json.parseToJsonElement(line).jsonObject,
        )
      }

      test("offline only with the requested level's own android-all") {
        val deps = File(tmp.root, "deps").apply { mkdirs() }
        File(deps, "android-all-instrumented-15-robolectric-1-i7.jar").writeText("x")
        assertEquals(
          mapOf("robolectric.offline" to "true", "robolectric.dependency.dir" to deps.absolutePath),
          AppSimulatorLauncher.offlineProperties(
            deps,
            "android-all-instrumented-15-robolectric-1-i7.jar",
          ),
        )
        assertEquals(
          emptyMap(),
          AppSimulatorLauncher.offlineProperties(
            deps,
            "android-all-instrumented-16-robolectric-1-i7.jar",
          ),
          "another level's jar is not enough: Robolectric resolves through Maven instead",
        )
        assertEquals(emptyMap(), AppSimulatorLauncher.offlineProperties(deps, null))
        assertEquals(emptyMap(), AppSimulatorLauncher.offlineProperties(null, "x.jar"))
      }

      test("the distribution is the home, else the directory over the binary's bin") {
        assertEquals(
          File("/opt/sim"),
          AppSimulatorLauncher.distribution {
            if (it == AppSimulatorLauncher.HOME_ENV) "/opt/sim" else "/other/bin/android-simulator"
          },
        )
        assertEquals(
          File("/opt/as"),
          AppSimulatorLauncher.distribution {
            if (it == AppSimulatorLauncher.BINARY_ENV) "/opt/as/bin/android-simulator" else null
          },
        )
        assertNull(AppSimulatorLauncher.distribution { null })
      }

      test("lib-robolectric comes first, lib-daemon-android is the fallback") {
        val home = tmp.newFolder("dist")
        File(home, "lib-simulator").mkdirs()
        File(home, "lib-simulator/simulator-host-1.jar").writeText("x")
        File(home, "lib-dex2jar").mkdirs()
        File(home, "lib-dex2jar/dex-tools.jar").writeText("x")
        File(home, "lib-daemon-android").mkdirs()
        File(home, "lib-daemon-android/robolectric-old.jar").writeText("x")
        val sdk = tmp.newFolder("sdk")
        File(sdk, "platforms/android-35").mkdirs()
        File(sdk, "platforms/android-35/android.jar").writeText("x")
        File(sdk, "platforms/android-36").mkdirs()
        File(sdk, "platforms/android-36/android.jar").writeText("x")
        val jdk = tmp.newFolder("jdk21")
        File(jdk, "bin").mkdirs()
        File(jdk, "bin/java").apply {
          writeText("#!/bin/sh\n")
          setExecutable(true)
        }
        File(jdk, "release").writeText("JAVA_VERSION=\"21.0.2\"\n")
        val env = { name: String ->
          when (name) {
            AppSimulatorLauncher.JAVA_ENV -> jdk.path
            AppSimulatorLauncher.HOME_ENV -> home.path
            "ANDROID_HOME" -> sdk.path
            else -> null
          }
        }
        fun robolectric() =
          AppSimulatorLauncher.resolveEnvironment(env, { null }).first!!.robolectricJars.map {
            it.name
          }
        assertEquals(listOf("robolectric-old.jar"), robolectric())
        File(home, "lib-robolectric").mkdirs()
        File(home, "lib-robolectric/robolectric-4.jar").writeText("x")
        assertEquals(listOf("robolectric-4.jar"), robolectric())
        assertEquals(
          File(sdk, "platforms/android-36/android.jar"),
          AppSimulatorLauncher.resolveEnvironment(env, { null }).first!!.androidJar,
        )
      }

      test("a host's home and java win over the environment") {
        val home = tmp.newFolder("host-home")
        File(home, "lib-simulator").mkdirs()
        File(home, "lib-simulator/simulator-host-1.jar").writeText("x")
        File(home, "lib-dex2jar").mkdirs()
        File(home, "lib-dex2jar/dex-tools.jar").writeText("x")
        File(home, "lib-robolectric").mkdirs()
        File(home, "lib-robolectric/robolectric-4.jar").writeText("x")
        val sdk = tmp.newFolder("host-sdk")
        File(sdk, "platforms/android-36").mkdirs()
        File(sdk, "platforms/android-36/android.jar").writeText("x")
        val jdk = tmp.newFolder("host-jdk")
        File(jdk, "bin").mkdirs()
        File(jdk, "bin/java").apply {
          writeText("#!/bin/sh\n")
          setExecutable(true)
        }
        File(jdk, "release").writeText("JAVA_VERSION=\"21.0.2\"\n")
        val env = { name: String ->
          when (name) {
            AppSimulatorLauncher.HOME_ENV -> "/elsewhere"
            "ANDROID_HOME" -> sdk.path
            else -> null
          }
        }
        val resolved =
          AppSimulatorLauncher.resolveEnvironment(
              env,
              { null },
              AppSimulatorHost(home = home, java = jdk),
            )
            .first!!
        assertEquals(File(jdk, "bin/java"), resolved.java)
        assertEquals(listOf("simulator-host-1.jar"), resolved.simulatorJars.map { it.name })
      }

      test("every path a child JVM is given is absolute, whatever the host passed") {
        val cwd = File("").absoluteFile
        val home = File(tmp.root, "rel-home")
        for ((dir, jar) in
          listOf(
            "lib-simulator" to "simulator-host-1.jar",
            "lib-dex2jar" to "dex-tools.jar",
            "lib-robolectric" to "robolectric-4.jar",
          )) {
          File(home, dir).mkdirs()
          File(home, "$dir/$jar").writeText("x")
        }
        val sdk = tmp.newFolder("rel-sdk")
        File(sdk, "platforms/android-36").mkdirs()
        File(sdk, "platforms/android-36/android.jar").writeText("x")
        val jdk = tmp.newFolder("rel-jdk")
        File(jdk, "bin").mkdirs()
        File(jdk, "bin/java").apply {
          writeText("#!/bin/sh\n")
          setExecutable(true)
        }
        File(jdk, "release").writeText("JAVA_VERSION=\"21.0.2\"\n")
        fun relative(f: File) = File(f.absoluteFile.toRelativeString(cwd))
        val resolved =
          AppSimulatorLauncher.resolveEnvironment(
              { if (it == "ANDROID_HOME") relative(sdk).path else null },
              { null },
              AppSimulatorHost(home = relative(home), java = relative(jdk)),
            )
            .first!!
        val paths =
          listOf(resolved.java, resolved.androidJar) +
            resolved.simulatorJars +
            resolved.dex2jarJars +
            resolved.robolectricJars
        assertTrue(paths.all { it.isAbsolute }, "$paths")
      }

      test("the CLI's sidecar overrides are honoured") {
        assertEquals(
          "composeai.cli.libSimulatorDir",
          AppSimulatorLauncher.sidecarProperty("lib-simulator"),
        )
        assertEquals(
          "composeai.cli.libDaemonAndroidDir",
          AppSimulatorLauncher.sidecarProperty("lib-daemon-android"),
        )
      }

      test("a bundle is each device's app, then its installs") {
        val launch =
          AppSimulatorLaunch(
            mapOf(
              AppSimulatorDevice.WATCH to File("/w.apk"),
              AppSimulatorDevice.PHONE to File("/p.apk"),
            ),
            installs = mapOf(AppSimulatorDevice.PHONE to listOf(File("/p2.apk"), File("/p3.apk"))),
          )
        assertEquals(
          listOf(
            AppSimulatorDevice.PHONE to File("/p.apk"),
            AppSimulatorDevice.PHONE to File("/p2.apk"),
            AppSimulatorDevice.PHONE to File("/p3.apk"),
            AppSimulatorDevice.WATCH to File("/w.apk"),
          ),
          launch.bundle,
        )
        assertFalse(
          runCatching {
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File("/p.apk")),
              installs = mapOf(AppSimulatorDevice.WATCH to listOf(File("/w.apk"))),
            )
          }
            .isSuccess,
          "an install needs its device's app",
        )
      }

      test("an installed app joins its device's bus, in the background unless it is first") {
        val first =
          AppSimulatorLauncher.deviceBusProperties(
            busAddress = "4200",
            peers = listOf(File("/b.apk"), File("/c.apk")),
            sdcard = File("/sd"),
            background = false,
          )
        assertEquals(
          mapOf(
            SimulatorJvm.PROPERTY_DEVICE_BUS to "4200",
            SimulatorJvm.PROPERTY_DEVICE_PEERS to "/b.apk${File.pathSeparator}/c.apk",
            SimulatorJvm.PROPERTY_DEVICE_SDCARD to "/sd",
          ),
          first,
        )
        val other =
          AppSimulatorLauncher.deviceBusProperties(
            "4200",
            listOf(File("/a.apk")),
            File("/sd"),
            true,
          )
        assertEquals("true", other[SimulatorJvm.PROPERTY_NO_LAUNCH])
        assertEquals("true", other[SimulatorJvm.PROPERTY_DEVICE_BACKGROUND])
        val command =
          AppSimulatorLauncher.command(
            environment,
            AppSimulatorLaunch(mapOf(AppSimulatorDevice.PHONE to File("/a.apk"))),
            AppSimulatorDevice.PHONE,
            File("/b.apk"),
            File("/c.jar"),
            hubAddress = null,
            robolectricProperties = emptyMap(),
            deviceProperties = other,
          )
        assertEquals("4200", properties(command)[SimulatorJvm.PROPERTY_DEVICE_BUS])
        assertEquals("true", properties(command)[SimulatorJvm.PROPERTY_NO_LAUNCH])
      }

      test("a foreground event on screen moves the device's screen to its app") {
        val app = AppSimulatorApp(AppSimulatorDevice.PHONE, "com.example.b")
        fun event(onScreen: Boolean) = buildJsonObject {
          put("event", "foreground")
          put("package", "com.example.b")
          put("onScreen", onScreen)
        }
        assertEquals(app, AppSimulatorLauncher.screenAfter(app, event(true)))
        assertNull(AppSimulatorLauncher.screenAfter(app, event(false)), "the app going to the back")
        assertNull(AppSimulatorLauncher.screenAfter(app, buildJsonObject { put("event", "ready") }))
      }

      test("an apk without a manifest has no package") {
        val apk = tmp.newFile("empty.apk")
        java.util.zip.ZipOutputStream(apk.outputStream()).use {
          it.putNextEntry(java.util.zip.ZipEntry("x"))
        }
        assertNull(ApkPackage.name(apk))
        assertNull(ApkPackage.name(File("/no/such.apk")))
      }

      /**
       * A bundle on the real simulator: `phone.apk` on screen with `pairphone.apk` installed beside
       * it, each in its own JVM. Off unless `APP_SIMULATOR_E2E_DIR` is set (see the paired test).
       * Writes `bundle-results.json`: each app's JVM RSS, on screen and in the background.
       */
      test("a bundle runs two apps on one phone and switches between them") {
        val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
        assumeTrue(e2e != null && File(e2e!!, "phone.apk").isFile, "APP_SIMULATOR_E2E_DIR not set")
        assertEquals("com.example.simphone", ApkPackage.name(File(e2e, "phone.apk")))
        val results = linkedMapOf<String, String>()
        AppSimulatorLauncher.start(
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File(e2e, "phone.apk")),
              network = "offline",
              launcher = true,
              installs = mapOf(AppSimulatorDevice.PHONE to listOf(File(e2e, "pairphone.apk"))),
            ),
          )
          .use { session ->
            assertTrue(
              session.awaitReady(180_000),
              "never ready: ${session.apps.associateWith { session.stderrTail(it).takeLast(5) }}",
            )
            assertEquals(
              listOf("com.example.simphone", "com.example.pair"),
              session.apps.map { it.packageName },
            )
            val first = session.apps[0]
            val second = session.apps[1]
            assertEquals(first, session.onScreen(AppSimulatorDevice.PHONE))
            Thread.sleep(5_000)
            fun rss(app: AppSimulatorApp) = session.pids(app).sumOf { rssKb(it) } / 1024
            results["onScreenMb"] = "${rss(first)}"
            results["backgroundMb"] = "${rss(second)}"
            session.command(
              AppSimulatorDevice.PHONE,
              buildJsonObject {
                put("cmd", "foreground")
                put("package", second.packageName)
              },
            )
            awaitTrue("the second app never came on screen") {
              session.onScreen(AppSimulatorDevice.PHONE) == second
            }
            val shot = session.command(AppSimulatorDevice.PHONE, cmd("screenshot")) as JsonObject
            File(e2e, "bundle-second.png")
              .writeBytes(Base64.getDecoder().decode((shot["png"] as JsonPrimitive).content))
            Thread.sleep(5_000)
            results["afterSwitchFirstMb"] = "${rss(first)}"
            results["afterSwitchSecondMb"] = "${rss(second)}"
          }
        File(e2e, "bundle-results.json")
          .writeText(JsonObject(results.mapValues { JsonPrimitive(it.value) }).toString())
      }

      /**
       * Two apps that call each other on the real simulator: `interop-client.apk` on screen and
       * `interop-vault.apk` installed beside it, built from `samples/interop` (that README has the
       * commands). Each of the client's buttons runs one group of checks against the vault, each
       * logged as `PASS` or `FAIL` under the tag `Interop`: its content providers, its AIDL,
       * Messenger and started services (callbacks and `replyTo`s included), its activities started
       * for a result, the device's MediaStore and the documents pickers. Off unless
       * `APP_SIMULATOR_E2E_DIR` holds both. Writes `interop-results.txt` there: every check's line.
       */
      test("two apps call each other's providers, services and activities and share storage") {
        val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
        assumeTrue(
          e2e != null && File(e2e!!, "interop-client.apk").isFile,
          "APP_SIMULATOR_E2E_DIR not set",
        )
        AppSimulatorLauncher.start(
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File(e2e, "interop-client.apk")),
              network = "offline",
              // A third app beside them, which the client's <queries> does not name: hidden from
              // it.
              installs =
                mapOf(
                  AppSimulatorDevice.PHONE to
                    listOfNotNull(
                      File(e2e, "interop-vault.apk"),
                      File(e2e, "multiprocess.apk").takeIf { it.isFile },
                    ),
                ),
            ),
          )
          .use { session ->
            assertTrue(
              session.awaitReady(180_000),
              "never ready: ${session.apps.associateWith { session.stderrTail(it).takeLast(5) }}",
            )
            val (client, vault) = session.apps
            assertEquals("com.example.vault", vault.packageName)
            session.command(
              client,
              buildJsonObject {
                put("cmd", "permissions")
                put(
                  "grant",
                  JsonArray(
                    listOf(
                      JsonPrimitive("android.permission.READ_MEDIA_IMAGES"),
                      JsonPrimitive("android.permission.POST_NOTIFICATIONS"),
                    ),
                  ),
                )
              },
            )
            session.command(
              client,
              buildJsonObject {
                put("cmd", "pick")
                put("policy", "ask")
              },
            )
            fun lines(): List<String> {
              val dump =
                session.command(
                  client,
                  buildJsonObject {
                    put("cmd", "logcat")
                    put("op", "dump")
                    put("filters", buildJsonObject { put("Interop", "V") })
                    put("default", "S")
                  },
                ) as JsonObject
              return (dump["entries"] as JsonArray).map {
                (it.jsonObject["message"] as JsonPrimitive).content
              }
            }
            fun done(group: String, times: Int = 1) =
              awaitTrue("the client never finished $group: ${lines().takeLast(5)}") {
                lines().count { it.startsWith("DONE $group ") } >= times
              }
            fun tap(app: AppSimulatorApp, text: String) =
              awaitTrue("no \"$text\" to tap in ${app.packageName}") {
                session.command(
                  app,
                  buildJsonObject {
                    put("cmd", "tap")
                    put("text", text)
                  },
                )
                true
              }
            fun pick(files: List<String>? = null) =
              awaitTrue("no picker opened") {
                session.command(
                  client,
                  buildJsonObject {
                    put("cmd", "pick")
                    put("answer", "next")
                    if (files != null) put("files", JsonArray(files.map(::JsonPrimitive)))
                  },
                )
                true
              }

            for ((button, group) in
              listOf("Providers" to "providers", "Services" to "services", "Echo" to "echo")) {
              tap(client, button)
              done(group)
            }
            // A result the person gives in the vault, which comes on screen meanwhile.
            for ((answer, times) in listOf("Share secret" to 1, "Keep it" to 2)) {
              tap(client, "Pick secret")
              awaitTrue("the vault never came on screen") {
                session.onScreen(AppSimulatorDevice.PHONE) == vault
              }
              tap(vault, answer)
              done("pick", times)
            }
            assertEquals(client, session.onScreen(AppSimulatorDevice.PHONE))
            tap(client, "Storage")
            done("storage")
            tap(client, "Pending intents")
            done("pending")
            // A global setting, written through the vault as `adb shell settings put` would be.
            session.command(
              vault,
              buildJsonObject {
                put("cmd", "settings")
                put("op", "put")
                put("namespace", "global")
                put("key", "interop_flag")
                put("value", "on")
              },
            )
            tap(client, "Broadcasts")
            done("broadcasts")
            // The client's explicit broadcasts, plain and ordered, to the third app's receiver,
            // declared in
            // its :remote process: that process started for them and heard them.
            session.apps
              .firstOrNull { it.process == "com.example.multi:remote" }
              ?.let { remote ->
                awaitTrue(
                  "the :remote receiver never heard the client's two broadcasts",
                  timeoutMillis = 90_000,
                ) {
                  val dump =
                    session.command(
                      remote,
                      buildJsonObject {
                        put("cmd", "logcat")
                        put("op", "dump")
                        put("filters", buildJsonObject { put("Multi", "V") })
                        put("default", "S")
                      },
                    ) as JsonObject
                  val messages =
                    (dump["entries"] as JsonArray).map {
                      (it.jsonObject["message"] as JsonPrimitive).content
                    }
                  // Both its plain and its ordered broadcast.
                  "RemoteReceiver com.example.multi:remote from client" in messages &&
                    "RemoteReceiver com.example.multi:remote ordered from client" in messages
                }
              }
            // Another app's :remote process, called from the client: its exported service and
            // provider, broadcasts to its package, and its PendingIntents as the client's
            // notification's content and action, which the system (this test) taps.
            session.apps
              .firstOrNull { it.process == "com.example.multi:remote" }
              ?.let { remote ->
                tap(client, "Remote app")
                done("remote")
                assertTrue(
                  lines()
                    .containsAll(
                      listOf(
                        "INFO remote provider process com.example.multi:remote",
                        "INFO remote service process com.example.multi:remote",
                      ),
                    ),
                  "${lines().filter { it.startsWith("INFO remote") }}",
                )
                for (op in listOf("tap", "action")) {
                  session.command(
                    client,
                    buildJsonObject {
                      put("cmd", "notification")
                      put("key", 86)
                      put("op", op)
                      if (op == "action") put("index", 0)
                    },
                  )
                }
                // The client's two alarms, which hold :remote's PendingIntents: fired now, as the
                // system fires an alarm when it is due.
                repeat(2) {
                  session.command(
                    client,
                    buildJsonObject {
                      put("cmd", "alarms")
                      put("fire", "next")
                    },
                  )
                }
                awaitTrue(
                  "the client's notification and alarms never reached :remote",
                  timeoutMillis = 30_000,
                ) {
                  val dump =
                    session.command(
                      remote,
                      buildJsonObject {
                        put("cmd", "logcat")
                        put("op", "dump")
                        put("filters", buildJsonObject { put("Multi", "V") })
                        put("default", "S")
                      },
                    ) as JsonObject
                  val messages =
                    (dump["entries"] as JsonArray).map {
                      (it.jsonObject["message"] as JsonPrimitive).content
                    }
                  "RemoteReceiver com.example.multi:remote from a notification" in messages &&
                    "heard service from an action" in messages &&
                    "RemoteReceiver com.example.multi:remote from an alarm" in messages &&
                    "heard service from an alarm" in messages
                }
              }
            tap(client, "Open document")
            pick(listOf("/sdcard/Download/client-note.txt"))
            done("open")
            tap(client, "Create document")
            pick()
            done("create")
            tap(client, "Open tree")
            pick()
            done("tree")

            val results = lines()
            File(e2e, "interop-results.txt").writeText(results.joinToString("\n"))
            assertEquals(emptyList(), results.filter { it.startsWith("FAIL") })
            val groups = results.filter { it.startsWith("DONE ") }
            // Eleven groups, and a twelfth (remote) when the third app is installed.
            val third = session.apps.any { it.process == "com.example.multi:remote" }
            assertEquals(if (third) 12 else 11, groups.size, "$groups")
            assertTrue(results.count { it.startsWith("PASS") } >= 110, "$results")
          }
      }

      /**
       * The interop client, vault and `multiprocess.apk` with every app in one JVM
       * (`AppSimulatorLaunch.oneProcess`, `--one-process`): the client's Remote app checks reach
       * the third app's components, declared in `:remote`, in that app's one JVM, as a device would
       * run them with no process of their own. Off unless `APP_SIMULATOR_E2E_DIR` holds the three
       * APKs.
       */
      test("in one-process mode another app's remote components are reached in its one JVM") {
        val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
        assumeTrue(
          e2e != null &&
            listOf("interop-client.apk", "interop-vault.apk", "multiprocess.apk").all {
              File(e2e!!, it).isFile
            },
          "APP_SIMULATOR_E2E_DIR not set",
        )
        AppSimulatorLauncher.start(
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File(e2e, "interop-client.apk")),
              network = "offline",
              installs =
                mapOf(
                  AppSimulatorDevice.PHONE to
                    listOf(File(e2e, "interop-vault.apk"), File(e2e, "multiprocess.apk")),
                ),
              oneProcess = true,
            ),
          )
          .use { session ->
            assertTrue(session.awaitReady(180_000), "never ready")
            assertTrue(session.apps.none { it.process != null }, "${session.apps}")
            val client = session.apps.first()
            fun lines(): List<String> {
              val dump =
                session.command(
                  client,
                  buildJsonObject {
                    put("cmd", "logcat")
                    put("op", "dump")
                    put("filters", buildJsonObject { put("Interop", "V") })
                    put("default", "S")
                  },
                ) as JsonObject
              return (dump["entries"] as JsonArray).map {
                (it.jsonObject["message"] as JsonPrimitive).content
              }
            }
            awaitTrue("no Remote app button") {
              session.command(
                client,
                buildJsonObject {
                  put("cmd", "tap")
                  put("text", "Remote app")
                },
              )
              true
            }
            awaitTrue("the client never finished remote: ${lines().takeLast(5)}") {
              lines().any { it.startsWith("DONE remote ") }
            }
            val results = lines()
            File(e2e, "one-process-results.txt").writeText(results.joinToString("\n"))
            assertEquals(emptyList(), results.filter { it.startsWith("FAIL") })
            assertTrue(
              results.containsAll(
                listOf(
                  "INFO remote provider process com.example.multi",
                  "INFO remote service process com.example.multi",
                ),
              ),
              "${results.filter { it.startsWith("INFO remote") }}",
            )
          }
      }

      /**
       * One app of two processes on the real simulator: `multiprocess.apk`, built from
       * `samples/multiprocess` (that README has the commands), whose service, provider and receiver
       * run in `android:process=":remote"`. Its Run button checks what a device guarantees across
       * them (separate statics, pids, process names and `Application.onCreate`, copied AIDL
       * arguments, the shared data directory), each check logged under the tag `Multi`. Off unless
       * `APP_SIMULATOR_E2E_DIR` holds it. Writes `multiprocess-results.txt` there.
       */
      test("an app's other process runs in a JVM of its own") {
        val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
        assumeTrue(
          e2e != null && File(e2e!!, "multiprocess.apk").isFile,
          "APP_SIMULATOR_E2E_DIR not set",
        )
        assertEquals(
          listOf("com.example.multi", "com.example.multi:remote"),
          ApkPackage.processes(File(e2e, "multiprocess.apk")),
        )
        AppSimulatorLauncher.start(
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File(e2e, "multiprocess.apk")),
              network = "offline",
            ),
          )
          .use { session ->
            assertTrue(session.awaitReady(180_000), "never ready")
            val (main, remote) = session.apps
            assertEquals("com.example.multi:remote", remote.process)
            // The default process's Application.onCreate starts a service of :remote's (before the
            // app joins the bus), which starts :remote: the service runs there, not in the default
            // one.
            awaitTrue("the service Application.onCreate starts never brought up :remote") {
              session.isRunning(remote)
            }
            fun lines(): List<String> {
              val dump =
                session.command(
                  main,
                  buildJsonObject {
                    put("cmd", "logcat")
                    put("op", "dump")
                    put("filters", buildJsonObject { put("Multi", "V") })
                    put("default", "S")
                  },
                ) as JsonObject
              return (dump["entries"] as JsonArray).map {
                (it.jsonObject["message"] as JsonPrimitive).content
              }
            }
            // A runtime permission the person grants, in the default process: :remote shares it.
            session.command(
              main,
              buildJsonObject {
                put("cmd", "permissions")
                put("grant", JsonArray(listOf(JsonPrimitive("android.permission.READ_CONTACTS"))))
              },
            )
            // Tapped again while nothing is logged: :remote starting beside it can leave the screen
            // not yet laid out for the first tap.
            for (attempt in 1..3) {
              session.command(
                main,
                buildJsonObject {
                  put("cmd", "tap")
                  put("text", "Run")
                },
              )
              val started = runCatching {
                awaitTrue("Run never started", 10_000) { lines().isNotEmpty() }
              }
                .isSuccess
              if (started) break
            }
            awaitTrue("the checks never finished: ${lines().takeLast(5)}") {
              lines().any { it.startsWith("DONE remote ") }
            }
            assertTrue(session.isRunning(remote), ":remote still runs")
            assertEquals(2, session.pids().size, "two JVMs, one per process")
            // :remote kills itself: the default process hears it die, binds again, and a new
            // :remote
            // starts.
            val firstPids = session.pids(remote)
            session.command(
              main,
              buildJsonObject {
                put("cmd", "tap")
                put("text", "Kill remote")
              },
            )
            awaitTrue(
              "the kill checks never finished: ${lines().takeLast(5)}",
              timeoutMillis = 90_000,
            ) {
              lines().any { it.startsWith("DONE kill ") }
            }
            // A broadcast the system sends on the app's behalf (as an alarm's or a notification's
            // PendingIntent is), naming its :remote receiver, through the default process: :remote
            // hears it.
            session.command(
              main,
              buildJsonObject {
                put("cmd", "broadcast")
                put("component", "com.example.multi/.RemoteReceiver")
                put("extras", buildJsonObject { put("text", "from the system") })
              },
            )
            awaitTrue("the system's broadcast never reached :remote's receiver") {
              val dump =
                session.command(
                  remote,
                  buildJsonObject {
                    put("cmd", "logcat")
                    put("op", "dump")
                    put("filters", buildJsonObject { put("Multi", "V") })
                    put("default", "S")
                  },
                ) as JsonObject
              (dump["entries"] as JsonArray).any {
                (it.jsonObject["message"] as JsonPrimitive).content ==
                  "RemoteReceiver com.example.multi:remote from the system"
              }
            }
            val results = lines()
            File(e2e, "multiprocess-results.txt").writeText(results.joinToString("\n"))
            assertEquals(emptyList(), results.filter { it.startsWith("FAIL") })
            assertTrue(results.count { it.startsWith("PASS") } >= 15, "$results")
            assertTrue(session.isRunning(remote), ":remote started again")
            assertTrue(session.pids(remote) != firstPids, "a new :remote JVM")
          }
      }

      /**
       * A responsive app on the real simulator: `adaptive.apk`, built from `samples/adaptive` (that
       * README has the commands), taken from a phone to an open foldable, its book and tabletop
       * postures, folded, its hinge opened and shut again, a tablet and a free-size window. Each
       * layout the app chooses is logged as a `STATE` line under the tag `AdaptiveSample`. Its
       * activity has no no-argument constructor and declares no `configChanges`, so every change
       * re-creates it through the app's `AppComponentFactory`, from its saved state. Off unless
       * `APP_SIMULATOR_E2E_DIR` holds it.
       */
      test(
        "a responsive app follows the fold, rotation and window size, re-created by its factory",
      ) {
        val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
        assumeTrue(
          e2e != null && File(e2e!!, "adaptive.apk").isFile,
          "APP_SIMULATOR_E2E_DIR not set",
        )
        AppSimulatorLauncher.start(
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File(e2e, "adaptive.apk")),
              network = "offline",
            ),
          )
          .use { session ->
            assertTrue(
              session.awaitReady(180_000),
              "never ready: ${session.apps.associateWith { session.stderrTail(it).takeLast(5) }}",
            )
            val app = session.apps.single()
            fun command(cmd: String, vararg args: Pair<String, Any>) =
              session.command(
                app,
                buildJsonObject {
                  put("cmd", cmd)
                  for ((key, value) in args) {
                    if (value is Number) put(key, value) else put(key, value.toString())
                  }
                },
              )
            fun lines(): List<String> {
              val dump =
                session.command(
                  app,
                  buildJsonObject {
                    put("cmd", "logcat")
                    put("op", "dump")
                    put("filters", buildJsonObject { put("AdaptiveSample", "V") })
                    put("default", "S")
                  },
                ) as JsonObject
              return (dump["entries"] as JsonArray).map {
                (it.jsonObject["message"] as JsonPrimitive).content
              }
            }
            fun expect(vararg parts: String) =
              awaitTrue("no STATE with ${parts.toList()}: ${lines().takeLast(3)}") {
                val state = lines().lastOrNull { it.startsWith("STATE ") }
                state != null && parts.all { it in state }
              }

            command("device", "value" to "phone")
            command("tap", "textContains" to "Message 3:")
            expect(
              "411x891dp",
              "class=COMPACT",
              "nav=NavigationBar",
              "panes=1(detail)",
              "selected=2",
            )
            command("device", "value" to "foldable")
            expect(
              "673x841dp",
              "class=MEDIUM",
              "nav=NavigationRail",
              "selected=2",
              "fold=FLAT,VERTICAL",
            )
            command("posture", "value" to "book")
            expect("673x841dp", "fold=HALF_OPENED,VERTICAL", "separating=true", "tabletop=false")
            command("tap", "text" to "Player")
            command("rotate", "value" to "landscape")
            command("posture", "value" to "tabletop")
            expect(
              "841x673dp",
              "nav=NavigationBar",
              "dest=PLAYER",
              "player=tabletop",
              "tabletop=true",
            )
            command("device", "value" to "foldable-folded")
            expect("411x891dp", "class=COMPACT", "dest=PLAYER", "fold=none")
            // The hinge, turned: onto the inner screen as it opens, half-opened at 90 degrees, and
            // back to the cover screen as it shuts.
            command("fold", "value" to "open", "durationMs" to 400)
            expect("673x841dp", "class=MEDIUM", "dest=PLAYER", "fold=FLAT,VERTICAL")
            command("fold", "angle" to 90)
            expect("673x841dp", "fold=HALF_OPENED,VERTICAL", "separating=true")
            command("fold", "value" to "close", "durationMs" to 400)
            expect("411x891dp", "class=COMPACT", "dest=PLAYER", "fold=none")
            command("tap", "text" to "Inbox")
            command("device", "value" to "tablet")
            expect("1280x800dp", "class=LARGE", "nav=NavigationRail", "panes=2(list+detail)")
            command("tap", "text" to "Photos")
            command("resize", "widthDp" to 700, "heightDp" to 800)
            expect("700x800dp", "class=MEDIUM", "dest=PHOTOS", "cols=5")

            val creates = lines().filter { it.startsWith("CREATE ") }
            assertTrue(creates.size >= 7, "$creates")
            assertEquals(listOf("CREATE restored=false by=factory"), creates.take(1))
            assertTrue(creates.drop(1).all { it == "CREATE restored=true by=factory" }, "$creates")
          }
      }

      test("an event callback can command the app that sent the event") {
        val process =
          AppSimulatorLauncher.DeviceProcess(
            AppSimulatorApp(AppSimulatorDevice.PHONE, "com.example.a"),
            FakeSimulator("""{"event":"activity","name":"Main"}"""),
          )
        val answered = java.util.concurrent.CompletableFuture<JsonElement?>()
        process.onEvent = { _ ->
          answered.complete(runCatching { process.command(1, cmd("ping"), 5_000) }.getOrNull())
        }
        process.start()
        assertEquals(JsonPrimitive("pong"), answered.get(10, TimeUnit.SECONDS))
      }

      test("a java binary behind a symlink is judged by the JDK it points into") {
        val jdk = tmp.newFolder("linked-jdk21")
        File(jdk, "bin").mkdirs()
        val binary =
          File(jdk, "bin/java").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
          }
        File(jdk, "release").writeText("JAVA_VERSION=\"21.0.2\"\n")
        val usrBin = tmp.newFolder("usr", "bin")
        val link = File(usrBin, "java")
        java.nio.file.Files.createSymbolicLink(link.toPath(), binary.toPath())
        assertEquals(
          binary.canonicalFile,
          AppSimulatorLauncher.javaBinary {
            if (it == AppSimulatorLauncher.JAVA_ENV) link.path else null
          },
        )
      }

      /**
       * A lazy bundle on the real simulator: `phone.apk` on screen, `pairphone.apk` installed but
       * not started until the first app brings it forward. Off unless `APP_SIMULATOR_E2E_DIR` is
       * set. Writes `lazy-bundle-results.json`: the RSS before and after the second app is needed.
       */
      test("a lazy install starts only when it is needed") {
        val e2e = System.getenv("APP_SIMULATOR_E2E_DIR")?.let(::File)
        assumeTrue(e2e != null && File(e2e!!, "phone.apk").isFile, "APP_SIMULATOR_E2E_DIR not set")
        val results = linkedMapOf<String, String>()
        val events = CopyOnWriteArrayList<String>()
        AppSimulatorLauncher.start(
            AppSimulatorLaunch(
              mapOf(AppSimulatorDevice.PHONE to File(e2e, "phone.apk")),
              network = "offline",
              launcher = true,
              installs = mapOf(AppSimulatorDevice.PHONE to listOf(File(e2e, "pairphone.apk"))),
              lazyInstalls = true,
            ),
          ) { _, event ->
            events += "${event["app"]}:${event["event"]}"
          }
          .use { session ->
            assertTrue(session.awaitReady(180_000), "never ready")
            val (first, second) = session.apps
            assertTrue(session.isRunning(first))
            assertFalse(session.isRunning(second), "an install waits to be needed")
            assertEquals(1, session.pids().size, "one JVM, the launch app's")
            Thread.sleep(3_000)
            results["beforeMb"] = "${session.pids().sumOf { rssKb(it) } / 1024}"
            // The first app opens the second, which is not running: the bus holds the request and
            // the
            // launcher starts it.
            val t0 = System.nanoTime()
            session.command(
              AppSimulatorDevice.PHONE,
              buildJsonObject {
                put("cmd", "foreground")
                put("package", second.packageName)
              },
            )
            val until = System.currentTimeMillis() + 120_000
            while (session.onScreen(AppSimulatorDevice.PHONE) != second) {
              check(System.currentTimeMillis() < until) {
                "the second app never came on screen: $events ${session.stderrTail(second).takeLast(8)}"
              }
              Thread.sleep(250)
            }
            results["startedOnScreenMs"] =
              "${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)}"
            assertTrue(session.isRunning(second))
            val shot = session.command(AppSimulatorDevice.PHONE, cmd("screenshot")) as JsonObject
            File(e2e, "lazy-bundle-second.png")
              .writeBytes(Base64.getDecoder().decode((shot["png"] as JsonPrimitive).content))
            Thread.sleep(3_000)
            results["afterMb"] = "${session.pids().sumOf { rssKb(it) } / 1024}"
            results["events"] =
              events.filter { "appStarting" in it || "foreground" in it }.toString()
          }
        File(e2e, "lazy-bundle-results.json")
          .writeText(JsonObject(results.mapValues { JsonPrimitive(it.value) }).toString())
      }

      test("a lazy app that ends before it joins fails the call held for it") {
        val session = java.util.concurrent.atomic.AtomicReference<AppSimulatorLauncher.Session>()
        val hub =
          DataLayerHub(
              startOnDemand = { pkg -> session.get().startOnDemand(AppSimulatorDevice.PHONE, pkg) },
            )
            .start()
        hub.use {
          session.set(
            lazySession(hub, java.util.concurrent.atomic.AtomicBoolean()) { app ->
              AppSimulatorLauncher.DeviceProcess(app, EndedProcess())
            },
          )
          java.net.Socket(java.net.InetAddress.getLoopbackAddress(), hub.port).use { socket ->
            socket.soTimeout = 10_000
            val out = java.io.DataOutputStream(socket.getOutputStream())
            val input = java.io.DataInputStream(socket.getInputStream())
            fun send(json: String) {
              val bytes = json.toByteArray()
              out.writeInt(bytes.size)
              out.write(bytes)
              out.flush()
            }
            send("""{"type":"hello","from":"com.example.a"}""")
            send(
              """{"type":"request","from":"com.example.a","to":"com.example.b","id":1,"op":"x"}""",
            )
            // The app's JVM ended without joining: the caller hears it is gone rather than waiting.
            val frame = ByteArray(input.readInt()).also { input.readFully(it) }.decodeToString()
            assertEquals(
              buildJsonObject {
                put("type", "bye")
                put("from", "com.example.b")
              },
              kotlinx.serialization.json.Json.parseToJsonElement(frame).jsonObject,
            )
          }
        }
      }

      test("a lazy start that finishes after the session closed is not kept") {
        val hub = DataLayerHub().start()
        hub.use {
          val closed = java.util.concurrent.atomic.AtomicBoolean()
          val starting = java.util.concurrent.CountDownLatch(1)
          val release = java.util.concurrent.CountDownLatch(1)
          val late = EndedProcess()
          val session =
            lazySession(hub, closed) { app ->
              starting.countDown()
              release.await(10, TimeUnit.SECONDS)
              AppSimulatorLauncher.DeviceProcess(app, late)
            }
          val failure = java.util.concurrent.CompletableFuture<Throwable?>()
          Thread {
            failure.complete(
              runCatching { session.command(lazyApp, cmd("ping"), 1_000) }.exceptionOrNull(),
            )
          }
            .start()
          assertTrue(starting.await(10, TimeUnit.SECONDS))
          session.close()
          release.countDown()
          val error = failure.get(10, TimeUnit.SECONDS)
          assertTrue(
            error is IllegalStateException && "closed" in error.message.orEmpty(),
            "$error",
          )
          assertTrue(late.stdinClosed, "the JVM started after close is closed, not kept")
          assertFalse(session.isRunning(lazyApp))
        }
      }

      test("two callers naming a lazy app with equal objects start it once") {
        val hub = DataLayerHub().start()
        hub.use {
          val launches = java.util.concurrent.atomic.AtomicInteger()
          val bothWaiting = java.util.concurrent.CountDownLatch(2)
          val session =
            lazySession(hub, java.util.concurrent.atomic.AtomicBoolean()) { app ->
              launches.incrementAndGet()
              Thread.sleep(500)
              AppSimulatorLauncher.DeviceProcess(app, FakeSimulator("""{"event":"ready"}"""))
            }
          val threads =
            (1..2).map {
              Thread {
                // Equal to the session's app, but not the same object.
                val app = AppSimulatorApp(AppSimulatorDevice.PHONE, "com.example.b")
                bothWaiting.countDown()
                bothWaiting.await()
                runCatching { session.command(app, cmd("ping"), 5_000) }
              }
                .apply { start() }
            }
          threads.forEach { it.join(10_000) }
          assertEquals(1, launches.get(), "one JVM for the app, not one per caller")
          session.close()
        }
      }

      test("a lazy app is started for a call that comes before the launch's own JVMs run") {
        val hub = DataLayerHub().start()
        hub.use {
          val started = java.util.concurrent.CompletableFuture<AppSimulatorApp>()
          val session =
            AppSimulatorLauncher.Session(
              apps = listOf(phoneApp, lazyApp),
              launched = listOf(phoneApp),
              launchApp = { app ->
                started.complete(app)
                AppSimulatorLauncher.DeviceProcess(app, FakeSimulator("""{"event":"ready"}"""))
              },
              buses = mapOf(AppSimulatorDevice.PHONE to hub),
              hubs = listOf(hub),
              sdcards = emptyList(),
              held = emptyList(),
              onEvent = { _, _ -> },
              closedFlag = java.util.concurrent.atomic.AtomicBoolean(),
            )
          // The launch has not started its own app yet; a call to the lazy one is still answered.
          assertTrue(session.startOnDemand(AppSimulatorDevice.PHONE, "com.example.b"))
          assertEquals(lazyApp, started.get(10, TimeUnit.SECONDS))
          session.close()
        }
      }

      test("each device runs its own API level and display") {
        val launch =
          AppSimulatorLaunch(
            mapOf(
              AppSimulatorDevice.PHONE to File("/apps/phone.apk"),
              AppSimulatorDevice.WATCH to File("/apps/watch.apk"),
            ),
            sdk = 36,
            setups =
              mapOf(
                AppSimulatorDevice.PHONE to AppSimulatorDeviceSetup(preset = "foldable"),
                AppSimulatorDevice.WATCH to
                  AppSimulatorDeviceSetup(sdk = 34, qualifiers = "w192dp-h192dp-round-watch-xhdpi"),
              ),
          )
        fun props(device: AppSimulatorDevice) =
          properties(
            AppSimulatorLauncher.command(
              environment,
              launch,
              device,
              File("/apps/${device.id}.apk"),
              File("/cache/c.jar"),
              hubAddress = "1",
              robolectricProperties = emptyMap(),
            ),
          )
        val phone = props(AppSimulatorDevice.PHONE)
        assertEquals("36", phone["robolectric.deviceconfig.sdk"])
        assertEquals("foldable", phone[SimulatorJvm.PROPERTY_DEVICE_PRESET])
        val watch = props(AppSimulatorDevice.WATCH)
        assertEquals("34", watch["robolectric.deviceconfig.sdk"])
        assertEquals("w192dp-h192dp-round-watch-xhdpi", watch[SimulatorJvm.PROPERTY_QUALIFIERS])
        assertNull(watch[SimulatorJvm.PROPERTY_DEVICE_PRESET])
        assertEquals(34, launch.sdkOf(AppSimulatorDevice.WATCH))
      }

      test("a device setup refuses what would reach a command line unchecked") {
        assertFailsWith<IllegalArgumentException> {
          AppSimulatorDeviceSetup(qualifiers = "w1dp -Dx=y")
        }
        assertFailsWith<IllegalArgumentException> { AppSimulatorDeviceSetup(preset = "huge") }
        assertFailsWith<IllegalArgumentException> { AppSimulatorDeviceSetup(sdk = 21) }
      }

      test("a launch starts at least one device") {
        val apks =
          mapOf(
            AppSimulatorDevice.PHONE to File("/apps/phone.apk"),
            AppSimulatorDevice.WATCH to File("/apps/watch.apk"),
          )
        assertFailsWith<IllegalArgumentException> { AppSimulatorLaunch(apks, deferred = apks.keys) }
        assertFailsWith<IllegalArgumentException> {
          AppSimulatorLaunch(
            mapOf(AppSimulatorDevice.PHONE to File("/apps/phone.apk")),
            deferred = setOf(AppSimulatorDevice.WATCH),
          )
        }
      }

      test("a deferred device runs no JVM until it is started") {
        val watchApp = AppSimulatorApp(AppSimulatorDevice.WATCH, "com.example.a")
        val launched = CopyOnWriteArrayList<AppSimulatorApp>()
        val session =
          AppSimulatorLauncher.Session(
            apps = listOf(phoneApp, watchApp),
            launched = listOf(phoneApp),
            launchApp = { app ->
              launched += app
              AppSimulatorLauncher.DeviceProcess(app, FakeSimulator("""{"event":"ready"}"""))
            },
            deferred = setOf(AppSimulatorDevice.WATCH),
            deviceStarts = mapOf(AppSimulatorDevice.WATCH to listOf(watchApp)),
            buses = emptyMap(),
            hubs = emptyList(),
            sdcards = emptyList(),
            held = emptyList(),
            onEvent = { _, _ -> },
            closedFlag = java.util.concurrent.atomic.AtomicBoolean(),
          )
        session.use {
          it.ensure(phoneApp)
          assertTrue(it.isStarted(AppSimulatorDevice.PHONE))
          assertFalse(it.isStarted(AppSimulatorDevice.WATCH))
          assertTrue(it.awaitReady(5_000), "ready without the deferred watch")
          assertFailsWith<IllegalStateException> {
            it.command(AppSimulatorDevice.WATCH, cmd("ping"), 1_000)
          }
          assertEquals(listOf(phoneApp), launched.toList(), "a command does not start the watch")
          it.startDevice(AppSimulatorDevice.WATCH)
          it.startDevice(AppSimulatorDevice.WATCH)
          assertTrue(it.isStarted(AppSimulatorDevice.WATCH))
          assertEquals(listOf(phoneApp, watchApp), launched.toList(), "started once")
          assertTrue(it.isRunning(watchApp))
        }
      }

      test("a launch needs an apk") {
        assertFalse(runCatching { AppSimulatorLaunch(emptyMap()) }.isSuccess)
      }

      test(
        "TV, Glimmer, XR, Quest, and Car devices pass their form factor, qualifiers, and glasses properties",
      ) {
        val dir = java.nio.file.Files.createTempDirectory("launcher-form-factors").toFile()
        try {
          val glassesApk =
            BinaryManifests.apk(
              File(dir, "glasses.apk"),
              BinaryManifests.manifest(
                "com.example.glasses",
                activities =
                  listOf(".LauncherActivity" to null, ".GlassesRoomActivity" to "xr_projected"),
              ),
            )
          fun props(
            device: AppSimulatorDevice,
            apk: File = File("/apps/${device.id}.apk"),
            extraProps: Map<String, String> = emptyMap(),
          ) =
            properties(
              AppSimulatorLauncher.command(
                environment,
                AppSimulatorLaunch(mapOf(device to apk), properties = extraProps),
                device,
                apk,
                File("/cache/c.jar"),
                hubAddress = null,
                robolectricProperties = emptyMap(),
              ),
            )

          for (device in
            listOf(
              AppSimulatorDevice.TV,
              AppSimulatorDevice.XR,
              AppSimulatorDevice.QUEST,
              AppSimulatorDevice.CAR,
            )) {
            val p = props(device)
            assertEquals(device.formFactor, p[SimulatorJvm.PROPERTY_FORM_FACTOR])
            assertEquals(device.qualifiers, p[SimulatorJvm.PROPERTY_QUALIFIERS])
            assertNull(p[SimulatorJvm.PROPERTY_PROJECTED_GLASSES])
            assertNull(p[SimulatorJvm.PROPERTY_LAUNCH_ACTIVITY])
          }

          val glimmer = props(AppSimulatorDevice.GLIMMER, glassesApk)
          assertEquals("glimmer", glimmer[SimulatorJvm.PROPERTY_FORM_FACTOR])
          assertEquals(
            AppSimulatorDevice.GLIMMER.qualifiers,
            glimmer[SimulatorJvm.PROPERTY_QUALIFIERS],
          )
          assertEquals(
            "com.example.glasses.GlassesRoomActivity",
            glimmer[SimulatorJvm.PROPERTY_LAUNCH_ACTIVITY],
          )
          assertNull(glimmer[SimulatorJvm.PROPERTY_PROJECTED_GLASSES])

          val phoneWithGlasses = props(AppSimulatorDevice.PHONE, glassesApk)
          assertEquals("phone", phoneWithGlasses[SimulatorJvm.PROPERTY_FORM_FACTOR])
          assertEquals("true", phoneWithGlasses[SimulatorJvm.PROPERTY_PROJECTED_GLASSES])
          assertNull(phoneWithGlasses[SimulatorJvm.PROPERTY_LAUNCH_ACTIVITY])

          val disabled =
            props(
              AppSimulatorDevice.PHONE,
              glassesApk,
              extraProps = mapOf(SimulatorJvm.PROPERTY_PROJECTED_GLASSES to "false"),
            )
          assertEquals("false", disabled[SimulatorJvm.PROPERTY_PROJECTED_GLASSES])
        } finally {
          dir.deleteRecursively()
        }
      }
    }
}

private class AppSimulatorLauncherFixture {
  val tmp = TemporaryFolder().apply { create() }

  val environment =
    AppSimulatorLauncher.Environment(
      java = File("/jdk/bin/java"),
      simulatorJars =
        listOf(
          File("/lib-simulator/simulator-host-1.jar"),
          File("/lib-simulator/simulator-core-1.jar"),
        ),
      robolectricJars = listOf(File("/lib-robolectric/robolectric-4.jar")),
      dex2jarJars = listOf(File("/lib-dex2jar/dex-tools.jar")),
      androidJar = File("/sdk/platforms/android-36/android.jar"),
    )

  fun properties(command: List<String>): Map<String, String> =
    command
      .filter { it.startsWith("-D") }
      .associate { it.removePrefix("-D").substringBefore('=') to it.substringAfter('=') }

  fun cmd(name: String) = buildJsonObject { put("cmd", name) }

  fun tap() = buildJsonObject {
    put("cmd", "tap")
    put("text", "TAP ME")
  }

  fun texts(session: AppSimulatorSession, device: AppSimulatorDevice): List<String> {
    val tree =
      session.command(
        device,
        buildJsonObject {
          put("cmd", "hierarchy")
          put("flat", true)
        },
      ) as JsonObject
    return (tree["nodes"] as JsonArray).mapNotNull {
      (it.jsonObject["text"] as? JsonPrimitive)?.content
    }
  }

  fun awaitTrue(why: String, timeoutMillis: Long = 30_000, condition: () -> Boolean) {
    val until = System.currentTimeMillis() + timeoutMillis
    while (System.currentTimeMillis() < until) {
      if (runCatching(condition).getOrDefault(false)) return
      Thread.sleep(500)
    }
    throw AssertionError(why)
  }

  fun rssKb(pid: Long): Long = runCatching {
    File("/proc/$pid/status")
      .readLines()
      .first { it.startsWith("VmRSS:") }
      .split(Regex("\\s+"))[1]
      .toLong()
  }
    .getOrDefault(0L)

  val phoneApp = AppSimulatorApp(AppSimulatorDevice.PHONE, "com.example.a")

  val lazyApp = AppSimulatorApp(AppSimulatorDevice.PHONE, "com.example.b")

  fun lazySession(
    hub: DataLayerHub,
    closed: java.util.concurrent.atomic.AtomicBoolean,
    launch: (AppSimulatorApp) -> AppSimulatorLauncher.DeviceProcess,
  ) =
    AppSimulatorLauncher.Session(
        apps = listOf(phoneApp, lazyApp),
        launched = listOf(phoneApp),
        launchApp = { app ->
          if (app == phoneApp) {
            AppSimulatorLauncher.DeviceProcess(phoneApp, FakeSimulator("""{"event":"ready"}"""))
          } else {
            launch(app)
          }
        },
        buses = mapOf(AppSimulatorDevice.PHONE to hub),
        hubs = listOf(hub),
        sdcards = emptyList(),
        held = emptyList(),
        onEvent = { _, _ -> },
        closedFlag = closed,
      )
      .also { it.ensure(phoneApp) }
}

/**
 * A simulator stand-in: prints [event], then answers every command line it reads with `ok`. A
 * callback that commands the app back must get its answer, not wait on the reader delivering it.
 */
private class FakeSimulator(event: String) : Process() {
  private val toSimulator = java.io.PipedInputStream()
  private val fromHost = java.io.PipedOutputStream(toSimulator)
  private val fromSimulator = java.io.PipedOutputStream()
  private val toHost = java.io.PipedInputStream(fromSimulator)
  @Volatile private var alive = true

  init {
    Thread {
      fromSimulator.write("$event\n".toByteArray())
      fromSimulator.flush()
      toSimulator.bufferedReader().forEachLine { line ->
        val id = kotlinx.serialization.json.Json.parseToJsonElement(line).jsonObject["id"]
        fromSimulator.write("""{"id":$id,"ok":true,"result":"pong"}${"\n"}""".toByteArray())
        fromSimulator.flush()
      }
    }
      .apply { isDaemon = true }
      .start()
  }

  override fun getOutputStream(): java.io.OutputStream = fromHost

  override fun getInputStream(): java.io.InputStream = toHost

  override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))

  override fun waitFor(): Int = 0

  override fun exitValue(): Int = 0

  override fun isAlive(): Boolean = alive

  override fun destroy() {
    alive = false
  }
}

/** A JVM that has already ended: nothing to read, never alive. */
private class EndedProcess : Process() {
  @Volatile var stdinClosed = false

  override fun getOutputStream(): java.io.OutputStream =
    object : java.io.OutputStream() {
      override fun write(b: Int) {}

      override fun close() {
        stdinClosed = true
      }
    }

  override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))

  override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))

  override fun waitFor(): Int = 1

  override fun exitValue(): Int = 1

  override fun isAlive(): Boolean = false

  override fun destroy() {}
}

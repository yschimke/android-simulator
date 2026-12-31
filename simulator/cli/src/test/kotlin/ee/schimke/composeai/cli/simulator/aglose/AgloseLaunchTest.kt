package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import java.io.File
import java.nio.file.Files
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

val AgloseLaunchTest by testSuite {
  testFixture { AgloseLaunchFixture() } asContextForEach
    {
      test("relaunch takes the place of keep-alive, and is this backend's alone") {
        val args = arrayOf("a.apk", "--relaunch", "--control", "stdio")
        assertEquals(
          listOf("a.apk", "--fresh", "--relaunch"),
          assertIs<AgloseLaunch.Aglose>(of(*args, "--backend", "aglose")).bridgeArgs,
        )
        assertContains(
          assertIs<AgloseLaunch.Refused>(of(*args, "--backend", "robolectric")).message,
          "only for --backend aglose",
        )
        assertIs<AgloseLaunch.Refused>(of(*args, "--sdk", "36"))
      }

      test("a pair's socket is for apksim's own Data Layer") {
        val args = arrayOf("a.apk", "--control", "stdio", "--peer")
        val made = assertIs<AgloseLaunch.Aglose>(of(*args, "listen:/s/dl", "--backend", "aglose"))
        assertContains(made.bridgeArgs.windowed(2), listOf("--peer", "listen:/s/dl"))
        assertIs<AgloseLaunch.Refused>(of(*args, "/s/dl", "--backend", "aglose"))
        assertIs<AgloseLaunch.Refused>(of(*args, "listen:/s/dl", "--backend", "robolectric"))
      }

      test("a project's APK is built when none is given, and the bridge gets the project") {
        val apk = File("built.apk")
        val project = arrayOf("--project", "dir", "--module=wear", "--gradle-arg", "--offline")
        val named = listOf("--project", "dir", "--module", "wear", "--gradle-arg", "--offline")
        fun launch(vararg args: String) =
          assertIs<AgloseLaunch.Aglose>(of(*args, "--backend", "aglose", built = { apk }))
            .bridgeArgs
        val live = launch(*project, "--live", "--no-standby")
        assertEquals(listOf(named), builds)
        assertEquals("built.apk", live.first())
        assertEquals(
          named + listOf("--live", "--window", "--keep-alive", "--no-control"),
          live.takeLast(10),
        )
        builds.clear()
        assertEquals("app.apk", launch("app.apk", *project, "--control", "stdio").first())
        assertEquals(emptyList(), builds)
      }

      test(
        "a project that does not build is refused, and none is built where apksim does not run",
      ) {
        val broken = { throw AgloseLaunch.NotBuilt("e: Main.kt:1") }
        val refused = of("--project", "dir", env = "aglose", built = broken)
        assertContains(assertIs<AgloseLaunch.Refused>(refused).message, "e: Main.kt:1")
        builds.clear()
        assertIs<AgloseLaunch.Simulator>(
          of("--project", "dir", env = "aglose", unavailable = "a Mac"),
        )
        assertEquals(emptyList(), builds)
        val alone = assertIs<AgloseLaunch.Refused>(of("app.apk", "--live", "--backend", "aglose"))
        assertContains(alone.message, "--live needs --project")
      }

      test("other apps go on the same device, on a build that puts several on one") {
        val dir = Files.createTempDirectory("apks").toFile()
        fun apk(name: String) = dir.resolve(name).apply { writeText("") }.path
        val (a, b, c) = listOf("a.apk", "b.apk", "c.apk").map(::apk)
        dir.resolve("notes.txt").writeText("")
        fun beside(vararg args: String) = bridge(*args).drop(1).takeWhile { it != "--fresh" }
        assertEquals(
          listOf("--beside", b, "--beside", c),
          beside(a, "--install", b, "--install", c),
        )
        assertEquals(listOf("--beside", b, "--beside", c), beside(a, "--apps", dir.path))
        fun refusal(vararg args: String, severalApps: Boolean = true) =
          assertIs<AgloseLaunch.Refused>(
              of(a, *args, "--backend", "aglose", severalApps = severalApps),
            )
            .message
        assertContains(refusal("--install", b, severalApps = false), "one app without its window")
        assertContains(refusal("--install", "$b.gone"), "is not an APK")
        assertContains(refusal("--apps", b), "takes a directory")
        assertContains(refusal("--install", b, "--debug"), "no --debug with several apps")
        dir.deleteRecursively()
      }

      test("the downloaded build takes what a named one must have, before it is there") {
        val old = File.createTempFile("apksim", null).apply { writeText("--headless)") }
        fun launch(form: ApkFormFactor, launcher: File?, vararg args: String) =
          AgloseLaunch.of(
            listOf("a.apk", "--backend", "aglose", *args),
            env = { if (it == AgloseBridge.LAUNCHER_ENV) launcher?.path else null },
            unavailable = { null },
            formFactorOf = { form },
            isFormatFace = { false },
            traitsOf = { AgloseLaunch.Traits() },
          )
        val launches =
          listOf(
            ApkFormFactor.WEAR to arrayOf("--launcher"),
            ApkFormFactor.PHONE to arrayOf("--launcher"),
            ApkFormFactor.WEAR to arrayOf("--watchface", "app.Face"),
            ApkFormFactor.PHONE to arrayOf("--cutout", "tall"),
            ApkFormFactor.PHONE to arrayOf("--strict-mode"),
            ApkFormFactor.XR to emptyArray(),
          )
        for ((form, args) in launches) {
          assertIs<AgloseLaunch.Aglose>(launch(form, null, *args))
          assertIs<AgloseLaunch.Refused>(launch(form, old, *args))
        }
        old.delete()
      }

      test("a cutout goes by apksim's name, to a build that has them") {
        val bridge = bridge("a.apk", "--cutout", "punch-hole")
        assertEquals(listOf("--cutout", "hole"), AgloseBridge.passed(bridge))
        val without = of("a.apk", "--cutout", "tall", "--backend", "aglose", cutouts = false)
        assertContains(assertIs<AgloseLaunch.Refused>(without).message, "no --cutout")
      }

      test("StrictMode and the leak detector go to a build that takes plugins") {
        val bridge = bridge("a.apk", "--strict-mode", "--detect-leaks")
        assertTrue(bridge.containsAll(listOf("--strict-mode", "--detect-leaks")), "$bridge")
        for (flag in listOf("--strict-mode", "--detect-leaks")) {
          val without = of("a.apk", flag, "--backend", "aglose", plugins = false)
          assertContains(assertIs<AgloseLaunch.Refused>(without).message, "no $flag")
        }
      }

      test("Firebase Auth is on the simulator's emulator unless the launch says otherwise") {
        val off = listOf(AgloseBridge.PLUGIN_OPTION, "firebase-auth.on=false")
        fun options(vararg args: String) = AgloseFirebase.options(bridge("a.apk", *args))
        assertEquals(emptyList(), options())
        assertEquals(off, options("--firebase-live"))
        assertEquals(off, options("--firebase-emulator", "auth=none"))
        assertEquals(emptyList(), options("--firebase-live", "--firebase-emulator=auth=builtin"))
        val suite = of("a.apk", "--firebase-emulator", "firestore", "--backend", "aglose")
        assertContains(assertIs<AgloseLaunch.Refused>(suite).message, "not firestore")
      }

      test("a scenario's runner gets the bridge with no window, and its own options stay with it") {
        val runner =
          arrayOf(
            "--scenario",
            "flow.yaml",
            "--report-dir=out",
            "--input-mode",
            "touch",
            "--store-locale",
            "de-DE",
            "--update-goldens",
            "--browser",
            "none",
          )
        assertEquals(bridge("a.apk", "--control", "stdio"), bridge("a.apk", *runner))
        val host =
          of("a.apk", "--backend", "aglose", "--scenario", "flow.yaml", "--browser", "host")
        assertContains(assertIs<AgloseLaunch.Refused>(host).message, "--browser host")
      }

      test("a launch starts from a snapshot that apksim saved, and from no other") {
        val dir = Files.createTempDirectory("snapshot").toFile()
        fun launch(startsFromData: Boolean = true, snapshot: File? = dir) =
          of(
            *arrayOf("a.apk", "--from-snapshot", "onboarded", "--backend", "aglose"),
            snapshot = snapshot,
            startsFromData = startsFromData,
          )
        fun refusal(launch: AgloseLaunch) = assertIs<AgloseLaunch.Refused>(launch).message
        assertContains(refusal(launch()), "saved in the simulator")
        dir.resolve("apksim-data.json").writeText("{}")
        val args = assertIs<AgloseLaunch.Aglose>(launch()).bridgeArgs
        assertEquals(listOf("a.apk", "--fresh", "--data-from", dir.path), args.take(4))
        assertContains(refusal(launch(startsFromData = false)), "has no snapshots")
        assertContains(refusal(launch(snapshot = null)), "by the name onboarded")
        dir.deleteRecursively()
      }

      test("a launch that names no backend is apksim's where there is a build and it can run") {
        fun note(launch: AgloseLaunch) = assertIs<AgloseLaunch.Simulator>(launch).note!!
        assertIs<AgloseLaunch.Aglose>(of("a.apk"))
        assertEquals(AgloseLaunch.Simulator(), of("a.apk", unavailable = "no build"))
        // Windows, for which there is no build.
        assertEquals(AgloseLaunch.Simulator(), of("a.apk", byDefault = false))
        assertIs<AgloseLaunch.Aglose>(of("a.apk", env = "aglose", byDefault = false))
        assertContains(note(of("a.apk", "--sdk", "36")), "API 37")
        assertEquals(AgloseLaunch.Simulator(), of("a.apk", "--desktop"))
        assertContains(
          note(of("a.apk", "--pair", "w.apk", "--backend", "watch=apksim")),
          "one device, not watch=apksim",
        )
        assertContains(note(of("a.apk", installed = "no network")), "no network")
        assertContains(note(of("a.apk", scenario = "it uses `pcap`")), "`pcap`")
        // Asked for by name, it says what is wrong where that comes up.
        assertIs<AgloseLaunch.Aglose>(
          of("a.apk", "--backend", "aglose", installed = "no network", scenario = "it uses `pcap`"),
        )
        // A device without an app was never apksim's.
        assertEquals(AgloseLaunch.Simulator(), of())
        assertEquals(AgloseLaunch.Simulator(), of("a.apk", "--backend", "robolectric"))
      }

      test("apksim is the default on Linux and Macs") {
        assertEquals(
          listOf(true, true, false),
          listOf("Linux", "Mac OS X", "Windows 11").map(AgloseLaunch::isDefault),
        )
      }

      test("a Mac without the Android emulator draws OpenGL ES with our own ANGLE") {
        val dir = Files.createTempDirectory("gles").toFile()
        fun options(vararg env: Pair<String, String>, platform: String = "macos-arm64") =
          AgloseGles.options(mapOf(*env)::get, dir, platform, dir.resolve("lib-angle"))
        fun files(folder: String): String {
          val made = dir.resolve(folder).apply { mkdirs() }
          listOf("libEGL.dylib", "libGLESv2.dylib").forEach { made.resolve(it).writeText("") }
          return made.path
        }
        assertEquals(listOf(), options())
        val own = files("lib-angle/macos-arm64")
        assertEquals(listOf("--jvm", "-Dapksim.gles.dir=$own"), options())
        assertEquals(listOf(), options(platform = "linux-x86_64"))
        assertEquals(listOf(), options("APKSIM_GLES_DIR" to "/angle"))
        files("sdk/emulator/lib64/gles_angle")
        assertEquals(listOf(), options("ANDROID_HOME" to dir.resolve("sdk").path))
        files(".apksim-versions/gles")
        assertEquals(listOf(), options())
        dir.deleteRecursively()
      }

      test("a control launch gets no window unless asked for one, and any other does") {
        assertEquals(
          listOf("a.apk", "--fresh", "--keep-alive"),
          bridge("a.apk", "--control", "stdio"),
        )
        assertEquals(
          listOf("a.apk", "--fresh", "--window", "--keep-alive"),
          bridge("a.apk", "--control=stdio", "--window", "--hide-agent"),
        )
        assertEquals(listOf("a.apk", "--fresh", "--window", "--no-control"), bridge("a.apk"))
        assertEquals(listOf("a.apk", "--fresh", "--no-control"), bridge("--headless", "a.apk"))
      }

      test(
        "a state file's clock is the one the app starts with, and the bridge gets the other sections",
      ) {
        val file = File.createTempFile("state", ".yaml").apply { deleteOnExit() }
        fun options(yaml: String): List<String> {
          file.writeText(yaml)
          return bridge("a.apk", "--control", "stdio", "--state", file.path).drop(2).dropLast(1)
        }
        assertEquals(
          listOf("--clock", "2026-06-01T07:30:00Z,frozen", "--timezone", "Europe/Paris"),
          options(
            "clock:\n  time: \"2026-06-01T09:30:00\"\n  timeZone: Europe/Paris\n  frozen: true\n",
          ),
        )
        assertEquals(
          listOf("--clock", "2026-06-01T09:30:00Z"),
          options("clock:\n  time: \"2026-06-01T09:30:00Z\"\n"),
        )
        fun refusal(yaml: String, stopsClock: Boolean = true): String {
          file.writeText(yaml)
          val launch =
            of("a.apk", "--state", file.path, "--backend", "aglose", stopsClock = stopsClock)
          return assertIs<AgloseLaunch.Refused>(launch).message
        }
        assertEquals(
          listOf(
            "--state",
            file.path,
            "--state-device",
            "phone",
            "--clock",
            "2026-06-01T09:30:00Z",
          ),
          options("clock:\n  time: \"2026-06-01T09:30:00Z\"\nbattery:\n  level: 9\n"),
        )
        // A service is the launcher's to start.
        assertEquals(emptyList(), options("services:\n  - name: api\n    command: [run]\n"))
        assertContains(refusal("batery:\n  level: 9\n"), "no `batery` command")
        assertContains(
          refusal("battery:\n  - level: 9\n    volts: 4\n"),
          "has no `volts` in `battery`",
        )
        assertContains(refusal("clock:\n  rate: 2\n"), "no `rate`")
        val stopped = "clock:\n  time: \"2026-06-01T09:30:00Z\"\n  frozen: true\n"
        assertContains(refusal(stopped, stopsClock = false), "cannot stop its clock")
      }

      test("the screen reader is on from the start when asked for") {
        assertContains(bridge("a.apk", "--control", "stdio", "--screen-reader"), "--screen-reader")
      }

      test("device presets and an exact size become apksim's") {
        fun screen(vararg args: String) =
          bridge("a.apk", "--control", "stdio", *args).drop(2).dropLast(1)
        assertEquals(emptyList(), screen("--device", "phone"))
        assertEquals(listOf("--device", "pixel-10-pro-fold"), screen("--device", "foldable"))
        assertEquals(
          listOf("--device", "pixel-10-pro-fold", "--fold", "closed"),
          screen("--device=foldable-folded"),
        )
        assertEquals(
          listOf("--device", "1080x2400px@420dpi", "--appearance", "dark"),
          screen("--screen-size", "1080x2400", "--qualifiers", "420dpi-night"),
        )
        assertEquals(listOf("--device", "720x1280px@240dpi"), screen("--screen-size", "720x1280"))
        for (args in
          listOf(
            listOf("--device", "watch"),
            listOf("--device", "tablet", "--screen-size", "720x1280"),
            listOf("--screen-size", "720"),
            listOf("--qualifiers", "xhdpi"),
          )) assertIs<AgloseLaunch.Refused>(
          of("a.apk", "--backend", "aglose", *args.toTypedArray()),
        )
        assertIs<AgloseLaunch.Refused>(
          of("a.apk", "--backend", "aglose", "--device", "tablet", form = ApkFormFactor.WEAR),
        )
      }

      test("the sound's options are passed on, a recording's file from here") {
        val args = arrayOf("a.apk", "--audio", "mute", "--audio-record", "a.wav")
        val bridge = assertIs<AgloseLaunch.Aglose>(of(*args, "--backend", "aglose")).bridgeArgs
        assertContains(bridge.zipWithNext(), "--audio" to "mute")
        assertContains(bridge.zipWithNext(), "--audio-record" to java.io.File("a.wav").absolutePath)
        val refused = of("a.apk", "--audio", "loud", "--backend", "aglose")
        assertContains(assertIs<AgloseLaunch.Refused>(refused).message, "--audio has no loud")
      }

      test("where the device is, what it calls itself and a debugger's port are passed on") {
        val control = arrayOf("a.apk", "--control", "stdio")
        assertEquals(
          listOf("a.apk", "--fresh", "--location", "51.5,-0.12", "--anr-timeout", "0") +
            listOf("--build", "FINGERPRINT=a/b:1", "--build", "MODEL=Pixel 9") +
            listOf("--debug", "5005", "--keep-alive"),
          bridge(
            *control,
            "--location=51.5, -0.12",
            "--anr-timeout=0",
            "--fingerprint=a/b:1",
            "--model=Pixel 9",
            "--debug-port=5005",
          ),
        )
        assertContains(bridge(*control, "--debug"), "--debug")
        for ((flag, value) in
          listOf(
            "--location" to "London",
            "--anr-timeout" to "1.5",
            "--debug-port" to "0",
          )) assertIs<
          AgloseLaunch.Refused,
        >(
          of("a.apk", "--backend", "aglose", flag, value),
        )
      }

      test("system properties are passed on in order, and only as NAME=VALUE") {
        val tags = "ro.build.tags=release-keys"
        val url = "debug.app.api=http://host/?a=b"
        val control = arrayOf("a.apk", "--control", "stdio")
        assertEquals(
          listOf("a.apk", "--fresh", "--prop", tags, "--prop", url),
          bridge(*control, "--prop", tags, "--prop=$url").take(6),
        )
        for (bad in listOf("ro.build.tags", "=user", "a b=c")) {
          val refused = of("a.apk", "--backend", "aglose", "--prop", bad)
          assertContains(assertIs<AgloseLaunch.Refused>(refused).message, "NAME=VALUE")
        }
        // Never left out in silence, on the simulator that has no such option.
        for (prop in listOf(listOf("--prop", tags), listOf("--prop=$tags"))) {
          val refused = of("a.apk", "--backend", "robolectric", *prop.toTypedArray())
          assertContains(assertIs<AgloseLaunch.Refused>(refused).message, "--prop is only for")
        }
      }

      test("the findings' rules are the bridge's own") {
        val rules = listOf("--findings", "a11y", "--findings-ignore", "a11y.contrast")
        assertEquals(
          listOf("a.apk", "--fresh") + rules,
          bridge("a.apk", *rules.toTypedArray()).take(6),
        )
      }

      test("the display's options become apksim's") {
        val control = arrayOf("a.apk", "--control", "stdio")
        assertEquals(
          listOf("a.apk", "--fresh") +
            listOf("--device", "360x640@1.5", "--locale", "en-GB", "--appearance", "dark") +
            listOf("--font-scale", "1.3", "--keep-alive"),
          bridge(
            *control,
            "--qualifiers",
            "en-rGB-w360dp-h640dp-port-night-hdpi",
            "--font-scale=1.3",
          ),
        )
        assertEquals(
          listOf("a.apk", "--fresh", "--processes", "one", "--keep-alive"),
          bridge(*control, "--one-process"),
        )
        assertEquals(
          listOf("a.apk", "--fresh", "--device", "800x600@1.3125", "--keep-alive"),
          bridge(*control, "--qualifiers", "w800dp-h600dp-land-210dpi", "--sdk", "37"),
        )
        assertEquals(
          listOf("a.apk", "--fresh", "--device", "wear", "--keep-alive"),
          bridge(*control, form = ApkFormFactor.WEAR),
        )
        assertEquals(
          listOf("a.apk", "--fresh", "--device", "tv", "--keep-alive"),
          bridge(*control, "--form-factor", "tv"),
        )
      }

      test("the network's options become apksim's, but those it has no way to do") {
        val control = arrayOf("a.apk", "--control", "stdio")
        assertEquals(
          listOf("a.apk", "--fresh", "--inspect-network", "--network-replay", "x.har") +
            listOf("--wifi", "off", "--cellular", "on", "--keep-alive"),
          bridge(
            *control,
            "--inspect-network",
            "--network-replay=x.har",
            "--network-replay-miss",
            "fail",
            "--network",
            "cellular",
          ),
        )
        listOf("--network-replay-miss" to "passthrough", "--network" to "vpn").forEach {
          (flag, value) ->
          val launch = of(*control, "--backend", "aglose", flag, value)
          assertContains(assertIs<AgloseLaunch.Refused>(launch).message, value)
        }
      }

      test("a watch and a television of another size stay what they are") {
        val control = arrayOf("a.apk", "--control", "stdio")
        fun screen(form: ApkFormFactor, vararg args: String) =
          bridge(*control, *args, form = form).drop(2).dropLast(1)
        val small = "w192dp-h192dp-round-watch-xhdpi"
        assertEquals(
          listOf("--device", "192x192@2.0", "--device-kind", "watch"),
          screen(ApkFormFactor.WEAR, "--qualifiers", small),
        )
        assertEquals(
          listOf("--device", "480x480px@320dpi", "--device-kind", "watch"),
          screen(ApkFormFactor.WEAR, "--screen-size", "480x480"),
        )
        assertEquals(
          listOf("--device", "1280x720px@320dpi", "--device-kind", "tv"),
          screen(ApkFormFactor.TV, "--screen-size", "1280x720"),
        )
        val phone = of("a.apk", "--qualifiers", small, "--backend", "aglose")
        assertContains(assertIs<AgloseLaunch.Refused>(phone).message, "only for a watch's app")
      }

      test("a watch has its own screens around the app, where the build has them") {
        val args = arrayOf("a.apk", "--control", "stdio", "--launcher")
        assertEquals(
          listOf("a.apk", "--fresh", "--device", "wear", "--launcher", "--keep-alive"),
          bridge(*args, form = ApkFormFactor.WEAR),
        )
        fun refused(form: ApkFormFactor, watchScreens: Boolean) =
          of(*args, "--backend", "aglose", form = form, watchScreens = watchScreens).let {
            assertIs<AgloseLaunch.Refused>(it).message
          }
        assertContains(refused(ApkFormFactor.TV, true), "only on a phone and a watch")
        assertContains(refused(ApkFormFactor.WEAR, false), "no --launcher")
      }

      test("a phone has a home screen under the app, where the build has one") {
        val args = arrayOf("a.apk", "--control", "stdio", "--launcher", "--relaunch")
        assertEquals(listOf("a.apk", "--fresh", "--launcher", "--relaunch"), bridge(*args))
        val older = of(*args, "--backend", "aglose", homeScreen = false)
        assertContains(assertIs<AgloseLaunch.Refused>(older).message, "no home screen on a phone")
      }

      test("a watch starts on a face, and one without code on Google's runtime") {
        val args = arrayOf("a.apk", "--control", "stdio", "--backend", "aglose")
        assertEquals(
          AgloseLaunch.Aglose(
            listOf("a.apk", "--fresh", "--device", "wear", "--watchface", ".Plain", "--keep-alive"),
          ),
          of(*args, "--watchface", ".Plain", form = ApkFormFactor.WEAR),
        )
        val runtime = File("/r/runtime.apk")
        val face = File("a.apk").absolutePath
        val shown =
          AgloseLaunch.Aglose(
            listOf(
              runtime.path,
              "--fresh",
              "--device",
              "wear",
              "--watchface",
              face,
              "--keep-alive",
            ),
          )
        assertEquals(shown, of(*args, formatFace = true, runtime = runtime))
        assertEquals(shown, of(*args, "--watchface", "a.b", formatFace = true, runtime = runtime))
        assertEquals(
          shown,
          of(*args.drop(1).toTypedArray(), "--watchface", "a.apk", runtime = runtime),
        )
        fun refused(launch: AgloseLaunch) = assertIs<AgloseLaunch.Refused>(launch).message
        val builtin = args + arrayOf("--dwf-runtime", "builtin")
        assertEquals(
          AgloseLaunch.Aglose(
            listOf(face, "--fresh", "--device", "wear", "--watchface", face) +
              listOf("--face-player", "--keep-alive"),
          ),
          of(*builtin, formatFace = true),
        )
        assertContains(refused(of(*builtin)), "is for a face")
        assertContains(refused(of(*builtin, formatFace = true, plugins = false)), "builtin")
        assertContains(refused(of(*args, formatFace = true)), "dwf-runtime pull")
        assertContains(refused(of(*args, "--watchface", ".Plain")), "only on a watch")
        assertContains(
          refused(of(*args, "--watchface", "b.apk", form = ApkFormFactor.WEAR, runtime = runtime)),
          "one app",
        )
        assertContains(
          refused(of(*args, "--watchface", ".P", form = ApkFormFactor.WEAR, watchFaces = false)),
          "no watch faces",
        )
      }

      test("a watch's tiles are drawn by the simulator's renderers when asked") {
        val args = arrayOf("a.apk", "--wear-renderers")
        assertTrue("--wear-renderers" in bridge(*args, form = ApkFormFactor.WEAR))
        val phone = of(*args, "--backend", "aglose", form = ApkFormFactor.PHONE)
        assertContains(assertIs<AgloseLaunch.Refused>(phone).message, "only on a watch")
      }

      test("a headset, AI glasses and a car run where the build has them") {
        val args = arrayOf("a.apk", "--control", "stdio")
        fun started(vararg options: String) = listOf("a.apk", "--fresh", *options, "--keep-alive")
        assertEquals(started("--device", "xr"), bridge(*args, form = ApkFormFactor.XR))

        val projected = AgloseLaunch.Traits(projectedActivity = "app/app.Glasses")
        assertEquals(
          started("--device", "glasses", "--activity", "app/app.Glasses"),
          bridge(*args, form = ApkFormFactor.GLIMMER, traits = projected),
        )
        assertEquals(started("--device", "glasses"), bridge(*args, form = ApkFormFactor.GLIMMER))
        // Its phone half has the glasses connected.
        assertEquals(
          started("--glasses"),
          bridge(*args, "--form-factor", "phone", form = ApkFormFactor.GLIMMER, traits = projected),
        )

        assertEquals(
          started("--device", "auto", "--car"),
          bridge(*args, form = ApkFormFactor.CAR, traits = AgloseLaunch.Traits(carApp = true)),
        )
        assertEquals(started("--device", "auto"), bridge(*args, form = ApkFormFactor.CAR))

        for (form in listOf(ApkFormFactor.XR, ApkFormFactor.GLIMMER, ApkFormFactor.CAR)) {
          val old = of(*args, "--backend", "aglose", form = form, glasses = false)
          assertContains(assertIs<AgloseLaunch.Refused>(old).message, "has no ${form.id} device")
        }
        val phone = of(*args, "--backend", "aglose", traits = projected, glasses = false)
        assertEquals(started(), assertIs<AgloseLaunch.Aglose>(phone).bridgeArgs)
      }

      test("an app with nothing to start begins at the watch face, or runs on the simulator") {
        val none = AgloseLaunch.Traits(starts = false)
        val tiles = bridge("a.apk", form = ApkFormFactor.WEAR, traits = none.copy(tiles = true))
        assertTrue(tiles.containsAll(listOf("--launcher", "--no-activity")), "$tiles")
        val complications = of("a.apk", form = ApkFormFactor.WEAR, traits = none)
        assertIs<AgloseLaunch.Simulator>(complications)
        // A media app, which the car's own player shows.
        val car = of("a.apk", "--backend", "aglose", form = ApkFormFactor.CAR, traits = none)
        assertContains(assertIs<AgloseLaunch.Refused>(car).message, "no activity to start")
        val cars = AgloseLaunch.Traits(carApp = true, starts = false)
        assertTrue("--car" in bridge("a.apk", form = ApkFormFactor.CAR, traits = cars))
      }

      test("a phone and its watch each have their own options") {
        val args =
          arrayOf("a.apk", "--pair", "w.apk", "--control", "stdio", "--launcher") +
            arrayOf("--network", "cellular", "--qualifiers", "w360dp-h640dp-xhdpi") +
            arrayOf("--pair-qualifiers", "w192dp-h192dp-round-watch-xhdpi", "--font-scale", "1.3")
        val pair = assertIs<AgloseLaunch.Paired>(of(*args))
        assertEquals("a.apk", pair.phone.first())
        assertEquals("w.apk", pair.watch.first())
        for (both in listOf(pair.phone, pair.watch)) {
          assertTrue(both.containsAll(listOf("--launcher", "--font-scale", "1.3")), "$both")
          assertTrue("--pair" !in both && "w.apk" !in both.drop(1), "$both")
        }
        assertTrue("360x640@2.0" in pair.phone && "192x192@2.0" in pair.watch, "$pair")
        assertTrue(pair.watch.containsAll(listOf("--device-kind", "watch")), "$pair")
        assertTrue("--cellular" in pair.phone && "--cellular" !in pair.watch, "$pair")
        val offline =
          assertIs<AgloseLaunch.Paired>(of(*args.take(5).toTypedArray(), "--network=offline"))
        assertTrue("--wifi" in offline.phone && "--wifi" in offline.watch, "$offline")
        val older = assertIs<AgloseLaunch.Simulator>(of(*args, pairs = false))
        assertContains(older.note!!, "no Wearable Data Layer")
      }

      test("the flag refuses what apksim cannot do, by name") {
        fun refused(vararg args: String, form: ApkFormFactor = ApkFormFactor.PHONE) =
          assertIs<AgloseLaunch.Refused>(of(*args, "--backend", "aglose", form = form)).message
        for (one in listOf("--scenario", "--project", "--from-snapshot", "--install", "--apps")) {
          assertContains(refused("a.apk", "--pair", "w.apk", one, "x"), "no $one with --pair")
        }
        assertContains(refused("a.apk", "--sdk", "36"), "API 37, not 36")
        assertContains(refused("a.apk", "b.apk"), "one APK")
        assertContains(refused("a.simapp"), "a.simapp")
        assertContains(refused("a.apk", form = ApkFormFactor.QUEST), "quest")
        assertContains(refused("a.apk", "--qualifiers", "w360dp"), "width and height")
        assertContains(refused("a.apk", "--qualifiers", "w360dp-h640dp-land"), "orientation")
        assertContains(refused("a.apk", "--qualifiers", "w360dp-h640dp-round"), "`round`")
        assertContains(
          assertIs<AgloseLaunch.Refused>(of("a.apk", "--backend", "apksim")).message,
          "unknown backend apksim",
        )
      }

      test("the variable picks apksim for the launches it can run") {
        assertIs<AgloseLaunch.Aglose>(of("a.apk", env = "aglose"))
        assertContains(
          assertIs<AgloseLaunch.Simulator>(of("a.apk", "--sdk", "36", env = "aglose")).note!!,
          "API 37",
        )
        assertContains(
          assertIs<AgloseLaunch.Simulator>(of("a.apk", env = "aglose", unavailable = "no build"))
            .note!!,
          "no build",
        )
        // A command that needs this simulator names it.
        val named = of("--backend", "robolectric", "a.apk", env = "aglose")
        assertNull(assertIs<AgloseLaunch.Simulator>(named).note)
        assertEquals(AgloseLaunch.Simulator(), of("a.apk", env = "robolectric"))
        assertIs<AgloseLaunch.Refused>(of("a.apk", env = "emulator"))
      }
    }
}

private class AgloseLaunchFixture {
  fun of(
    vararg args: String,
    env: String? = null,
    unavailable: String? = null,
    byDefault: Boolean = true,
    form: ApkFormFactor = ApkFormFactor.PHONE,
    watchScreens: Boolean = true,
    homeScreen: Boolean = true,
    watchFaces: Boolean = true,
    formatFace: Boolean = false,
    runtime: File? = null,
    traits: AgloseLaunch.Traits = AgloseLaunch.Traits(),
    glasses: Boolean = true,
    stopsClock: Boolean = true,
    cutouts: Boolean = true,
    plugins: Boolean = true,
    snapshot: File? = null,
    startsFromData: Boolean = true,
    severalApps: Boolean = true,
    pairs: Boolean = true,
    installed: String? = null,
    scenario: String? = null,
    built: () -> File = { error("a build") },
  ) =
    AgloseLaunch.of(
      args.toList(),
      env = { if (it == AgloseLaunch.ENV) env else null },
      unavailable = { unavailable },
      byDefault = { byDefault },
      formFactorOf = { form },
      isFormatFace = { formatFace },
      faceRuntime = { runtime },
      watchScreens = { watchScreens },
      homeScreen = { homeScreen },
      watchFaces = { watchFaces },
      traitsOf = { traits },
      glasses = { glasses },
      stopsClock = { stopsClock },
      cutouts = { cutouts },
      plugins = { plugins },
      snapshot = { name, _ -> snapshot ?: error("no snapshot by the name $name") },
      startsFromData = { startsFromData },
      severalApps = { severalApps },
      pairs = { pairs },
      install = { installed },
      scenario = { scenario },
      build = {
        builds += it
        built()
      },
    )

  val builds = mutableListOf<List<String>>()

  fun bridge(
    vararg args: String,
    form: ApkFormFactor = ApkFormFactor.PHONE,
    traits: AgloseLaunch.Traits = AgloseLaunch.Traits(),
  ) =
    assertIs<AgloseLaunch.Aglose>(of(*args, "--backend", "aglose", form = form, traits = traits))
      .bridgeArgs
}

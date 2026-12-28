package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import java.io.File
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * The simulator's routes over real HTTP and a real socket, against [FakeSimulatorRuntime]: who may
 * register and start what, phone / watch / paired sessions, the command policy as a client meets
 * it, embeds, and frames for each device of a pair.
 */
val ServeSimulatorRoutesTest by testSuite {
  testFixture { ServeSimulatorRoutesFixture() } closeWith
    {
      tearDown()
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("a signed-in account keeps its app data, is told so, and can delete it") {
        val store = SimulatorKeptData(File(dir.toFile(), "kept"), signersOf = { null }, onLog = {})
        var account: SimSignedIn? = SimSignedIn("octocat", id = "github:1")
        start(kept = store, account = { account })
        registerPair("""{"access":"signed-in"}""")
        signedIn = "github:octocat"
        runtime.answers["exportData"] = Json.parseToJsonElement("""{"zip":"c2lnbmVkIGlu"}""")
        val keep = ""","keep":true"""
        fun kept() = json(call("$SIMULATOR_API/kept").second)
        fun end(session: JsonObject) =
          call(
            session["statusPath"]!!.jsonPrimitive.content,
            "DELETE",
            headers = mapOf(SIMULATOR_SECRET_HEADER to session["secret"]!!.jsonPrimitive.content),
          )
        assertEquals("true", kept()["available"]!!.jsonPrimitive.content)

        // Not asked for: nothing is kept, and ending it answers as it always did.
        val plain = startSession("phone", admin = false).second
        assertFalse("kept" in awaitLive(plain))
        assertEquals(204, end(plain).first)
        assertEquals(0, kept()["apps"]!!.jsonArray.size)

        val first = startSession("phone", admin = false, extra = keep).second
        assertEquals("new", awaitLive(first)["kept"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        assertEquals(200 to """{"kept":true}""", end(first))
        val app = kept()["apps"]!!.jsonArray.single().jsonObject
        assertEquals("demo", app["appId"]!!.jsonPrimitive.content)

        val second = startSession("phone", admin = false, extra = keep).second
        val state = awaitLive(second)["kept"]!!.jsonObject
        assertEquals("restored", state["state"]!!.jsonPrimitive.content)
        assertEquals(app["savedAtEpochMillis"], state["savedAtEpochMillis"])
        val sent = runtime.launches.last().restoreData.getValue(SimulatorDevice.PHONE)
        assertEquals("signed in", sent.decodeToString())
        runtime.failing["exportData"] = "the app data is over 10 MB"
        val (code, why) = end(second)
        assertEquals(200, code)
        assertTrue("false" in why && "over 10 MB" in why, why)

        // Someone else's is neither seen nor deleted, whatever their login.
        account = SimSignedIn("octocat", id = "github:2")
        assertEquals(0, kept()["apps"]!!.jsonArray.size)
        assertEquals(404, call("$SIMULATOR_API/kept/demo", "DELETE").first)
        // Nobody to keep it for: a guest, a sign-in with no number, and no sign-in.
        for (nobody in
          listOf(SimSignedIn("g", guest = true, id = "github:3"), SimSignedIn("old"), null)) {
          account = nobody
          assertEquals("false", kept()["available"]!!.jsonPrimitive.content)
          val (status, refused) = startSession("phone", extra = keep)
          assertEquals(403, status)
          assertEquals("simulator_keep_refused", refused["code"]!!.jsonPrimitive.content)
        }
        account = SimSignedIn("renamed", id = "github:1")
        assertEquals(204, call("$SIMULATOR_API/kept/demo", "DELETE").first)
        assertEquals(0, kept()["apps"]!!.jsonArray.size)
      }

      test("a server that keeps no app data says so") {
        start(account = { SimSignedIn("octocat", id = "github:1") })
        registerPair()
        assertEquals(
          "false",
          json(call("$SIMULATOR_API/kept").second)["available"]!!.jsonPrimitive.content,
        )
        val (code, refused) = startSession("phone", extra = ""","keep":true""")
        assertEquals(422, code)
        assertEquals("simulator_keep_refused", refused["code"]!!.jsonPrimitive.content)
      }

      test("an app's fixture is stored through its config, and a bad one refused") {
        start()
        registerPair(
          """{"fixture":{"bluetooth":{"op":"connect","address":"00:11:22:33:44:55","name":"Buds"},
          "devices":{"watch":{"battery":{"level":15}}}}}""",
        )
        val app = json(call("/admin/simulator/apps/demo", admin = true).second)
        val fixture = app["config"]!!.jsonObject["fixture"]!!.jsonObject
        assertEquals("Buds", fixture["bluetooth"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val (code, text) =
          call(
            "/admin/simulator/apps/demo",
            "PUT",
            """{"fixture":{"tap":{"x":1,"y":1}}}""".toByteArray(),
            admin = true,
          )
        // Refused as any invalid config is, with the fixture's reason.
        assertEquals(400, code, text)
        assertTrue("not a fixture command" in text, text)
      }

      test("an upload past the cap is refused and leaves nothing behind") {
        val apk = SimulatorFixtures.phoneApk()
        start(maxApkBytes = apk.size - 1L)
        val (code, text) = call("/admin/simulator/apps/demo/apks/phone", "PUT", apk, admin = true)
        assertEquals(413, code, text)
        assertEquals("simulator_apk_too_large", json(text)["code"]!!.jsonPrimitive.content)
        assertEquals(emptyList(), stagedApks())
        assertFalse(File(dir.toFile(), "apps/demo").exists(), "no app is created")
      }

      test("an upload is installed from disk and leaves nothing staged") {
        val apk = SimulatorFixtures.phoneApk()
        start(maxApkBytes = apk.size.toLong())
        val (code, text) = call("/admin/simulator/apps/demo/apks/phone", "PUT", apk, admin = true)
        assertEquals(200, code, text)
        val installed = assertNotNull(simulator!!.registry.apkFile("demo", SimulatorDevice.PHONE))
        assertContentEquals(apk, installed.readBytes())
        assertEquals(emptyList(), stagedApks())
        // Refused uploads, of a non-APK and to a bad app id, leave nothing behind either.
        assertEquals(
          400,
          call("/admin/simulator/apps/demo/apks/phone", "PUT", "nope".toByteArray(), admin = true)
            .first,
        )
        assertEquals(
          400,
          call("/admin/simulator/apps/Bad_Id/apks/phone", "PUT", apk, admin = true).first,
        )
        assertEquals(emptyList(), stagedApks())
      }

      test("the registry is the operator's alone") {
        start()
        assertEquals(404, call("/admin/simulator/apps").first)
        assertEquals(
          404,
          call("/admin/simulator/apps/demo/apks/phone", "PUT", SimulatorFixtures.phoneApk()).first,
        )
        registerPair()
        val app = json(call("/admin/simulator/apps/demo", admin = true).second)
        assertEquals(
          listOf("phone", "watch", "paired"),
          app["modes"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
          400,
          call(
              "/admin/simulator/apps/demo/apks/phone",
              "PUT",
              SimulatorFixtures.watchApk(),
              admin = true,
            )
            .first,
        )
        // A visitor is not told the app exists.
        assertEquals("[]", call("$SIMULATOR_API/apps").second)
        assertEquals(404, startSession("phone", admin = false).first)
      }

      test("phone, watch and paired sessions each boot their devices") {
        start()
        registerPair()
        for ((mode, devices) in
          listOf(
            "phone" to listOf("phone"),
            "watch" to listOf("watch"),
            "paired" to listOf("phone", "watch"),
          )) {
          val (code, started) = startSession(mode)
          assertEquals(201, code, started.toString())
          assertEquals(devices, started["devices"]!!.jsonArray.map { it.jsonPrimitive.content })
          val live = awaitLive(started)
          assertEquals(devices.toSet(), live["displays"]!!.jsonObject.keys)
          if ("watch" in devices) {
            assertEquals(
              JsonPrimitive(true),
              live["displays"]!!.jsonObject["watch"]!!.jsonObject["round"],
            )
          }
        }
        val paired = runtime.launches.single { it.mode == SimulatorMode.PAIRED }
        assertEquals(setOf(SimulatorDevice.PHONE, SimulatorDevice.WATCH), paired.apks.keys)
        assertEquals(
          "offline",
          paired.network,
          "an app has no network unless its operator gives it one",
        )
      }

      test("a paired app starts its phone now and its watch later, each with its own display") {
        start()
        registerPair()
        val (code, text) =
          call(
            "$SIMULATOR_API/apps/demo/sessions",
            "POST",
            ("""{"devices":[{"device":"phone","profile":"foldable"},""" +
                """{"device":"watch","profile":"watch-small","sdk":35,"start":false}]}""")
              .toByteArray(),
            admin = true,
          )
        assertEquals(201, code, text)
        val started = json(text)
        assertEquals("paired", started["mode"]!!.jsonPrimitive.content)
        assertEquals(
          listOf("watch"),
          started["pending"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val live = awaitLive(started)
        assertEquals(setOf("phone"), live["displays"]!!.jsonObject.keys)
        assertEquals("waiting", live["deviceStates"]!!.jsonObject["watch"]!!.jsonPrimitive.content)
        val launch = runtime.launches.last()
        assertEquals(setOf(SimulatorDevice.WATCH), launch.deferred)
        assertEquals(SimulatorDeviceSetup("foldable"), launch.setups[SimulatorDevice.PHONE])
        assertEquals(SimulatorDeviceSetup("watch-small", 35), launch.setups[SimulatorDevice.WATCH])

        val secret = mapOf(SIMULATOR_SECRET_HEADER to started["secret"]!!.jsonPrimitive.content)
        val statusPath = started["statusPath"]!!.jsonPrimitive.content
        val (startCode, startText) =
          call(
            "$statusPath/devices/watch/start",
            "POST",
            """{"profile":"watch-square"}""".toByteArray(),
            headers = secret,
          )
        assertEquals(202, startCode, startText)
        val running =
          (1..200).firstNotNullOfOrNull {
            json(call(statusPath, headers = secret).second).takeIf { s ->
              s["deviceStates"]!!.jsonObject["watch"]!!.jsonPrimitive.content == "running"
            }
              ?: run {
                Thread.sleep(25)
                null
              }
          } ?: error("the watch never started")
        assertEquals(setOf("phone", "watch"), running["displays"]!!.jsonObject.keys)
        assertEquals(
          SimulatorDeviceSetup("watch-square"),
          runtime.processes.last().startSetups[SimulatorDevice.WATCH],
          "the profile picked as it starts wins over the launch's",
        )
        assertEquals(
          404,
          call("$statusPath/devices/watch/start", "POST", ByteArray(0)).first,
          "only with the session's secret",
        )
      }

      test("a device starting later sends progress, and the lane only once it is up") {
        start()
        registerPair()
        val (code, text) =
          call(
            "$SIMULATOR_API/apps/demo/sessions",
            "POST",
            """{"devices":[{"device":"phone"},{"device":"watch","start":false}]}""".toByteArray(),
            admin = true,
          )
        assertEquals(201, code, text)
        val started = json(text)
        awaitLive(started)
        val secret = started["secret"]!!.jsonPrimitive.content
        val messages = LinkedBlockingQueue<JsonObject>()
        val socket =
          client.newWebSocket(
            Request.Builder()
              .url(
                "ws://127.0.0.1:$port${started["socketPath"]!!.jsonPrimitive.content}?secret=$secret",
              )
              .build(),
            object : WebSocketListener() {
              override fun onMessage(webSocket: WebSocket, text: String) {
                messages += json(text)
              }
            },
          )
        try {
          fun take(): JsonObject =
            messages.poll(10, TimeUnit.SECONDS) ?: error("the socket went quiet")
          while (take()["type"]!!.jsonPrimitive.content != "lane") Unit
          runtime.bootEvents = false
          val statusPath = started["statusPath"]!!.jsonPrimitive.content
          assertEquals(
            202,
            call(
                "$statusPath/devices/watch/start",
                "POST",
                ByteArray(0),
                headers = mapOf(SIMULATOR_SECRET_HEADER to secret),
              )
              .first,
          )
          val whileStarting = mutableListOf<String>()
          val until = System.currentTimeMillis() + 2_500
          while (System.currentTimeMillis() < until) {
            messages.poll(100, TimeUnit.MILLISECONDS)?.let {
              whileStarting += it["type"]!!.jsonPrimitive.content
            }
          }
          assertTrue(
            whileStarting.count { it == "stage" } >= 2,
            "progress each second: $whileStarting",
          )
          assertTrue("lane" !in whileStarting, "the running phone is not rebuilt: $whileStarting")

          runtime.processes
            .last()
            .emit(
              SimulatorDevice.WATCH,
              kotlinx.serialization.json.buildJsonObject { put("event", JsonPrimitive("ready")) },
            )
          var lane: JsonObject
          do lane = take() while (lane["type"]!!.jsonPrimitive.content != "lane")
          assertEquals(
            listOf("phone", "watch"),
            lane["devices"]!!.jsonArray.map { it.jsonObject["device"]!!.jsonPrimitive.content },
          )
        } finally {
          socket.close(1000, null)
        }
      }

      test("a start names devices that make a mode, each once, with real profiles") {
        start()
        registerPair()
        fun refused(devices: String): Int =
          call(
              "$SIMULATOR_API/apps/demo/sessions",
              "POST",
              """{"devices":$devices}""".toByteArray(),
              admin = true,
            )
            .first
        assertEquals(400, refused("""[{"device":"unknown"}]"""))
        assertEquals(422, refused("""[{"device":"tv"}]"""))
        assertEquals(400, refused("""[{"device":"phone"},{"device":"phone"}]"""))
        assertEquals(422, refused("""[{"device":"phone","profile":"watch-small"}]"""))
        assertEquals(422, refused("""[{"device":"watch","profile":"fit-412x915-420"}]"""))
        assertEquals(422, refused("""[{"device":"phone","profile":"fit-4120x915-420"}]"""))
        assertEquals(422, refused("""[{"device":"phone","start":false}]"""))
        assertEquals(422, refused("""[{"device":"watch","sdk":21}]"""))
      }

      test("an app fed by releases runs the newest, or the version a session asks for") {
        start()
        releaseTags += listOf("v1", "v2", "v3")
        val config =
          """{"access":"signed-in","release":{"repository":"acme/app","phoneAsset":"app-{tag}.apk","versions":2}}"""
        assertEquals(
          200,
          call("/admin/simulator/apps/demo", "PUT", config.toByteArray(), admin = true).first,
        )
        val (code, synced) = call("/admin/simulator/apps/demo/release/sync", "POST", admin = true)
        assertEquals(200, code, synced)
        assertEquals(
          listOf("v3", "v2"),
          json(synced)["versions"]!!.jsonArray.map {
            it.jsonObject["version"]!!.jsonPrimitive.content
          },
        )
        assertEquals(404, call("/admin/simulator/apps/demo/release/sync", "POST").first)

        // A visitor sees the versions, and nothing of the files.
        signedIn = "github:octocat"
        val listed = Json.parseToJsonElement(call("$SIMULATOR_API/apps").second).jsonArray.single()
        assertEquals("v3", listed.jsonObject["version"]!!.jsonPrimitive.content)
        assertEquals(
          listOf("v3", "v2"),
          listed.jsonObject["versions"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertFalse("sha256" in listed.toString())
        assertContains(call("/simulator/demo").second, "sim-version")

        val (latestCode, latest) = startSession("phone", admin = false)
        assertEquals(201, latestCode, latest.toString())
        assertEquals("v3", latest["version"]!!.jsonPrimitive.content)
        assertEquals("v3", awaitLive(latest)["version"]!!.jsonPrimitive.content)
        val (olderCode, older) = startSession("phone", admin = false, extra = ""","version":"v2"""")
        assertEquals(201, olderCode, older.toString())
        assertEquals("v2", older["version"]!!.jsonPrimitive.content)
        awaitLive(older)
        assertEquals(
          listOf("com.example.r3", "com.example.r2"),
          runtime.launches.map { it.packages.getValue(SimulatorDevice.PHONE) },
        )
        assertEquals(
          2,
          runtime.launches.map { it.apks.getValue(SimulatorDevice.PHONE) }.toSet().size,
        )

        val (goneCode, gone) = startSession("phone", admin = false, extra = ""","version":"v1"""")
        assertEquals(422, goneCode)
        assertEquals("simulator_version_unknown", gone["code"]!!.jsonPrimitive.content)
        assertEquals(422, startSession("phone", extra = ""","version":"../v2"""").first)

        // A repository that cannot be read says so, and the app keeps what it has.
        val broken = config.replace("acme/app", "acme/gone")
        call("/admin/simulator/apps/demo", "PUT", broken.toByteArray(), admin = true)
        val (failed, why) = call("/admin/simulator/apps/demo/release/sync", "POST", admin = true)
        assertEquals(502, failed)
        assertContains(why, "simulator_release_sync_failed")
        // Without a source, its releases are forgotten and its current APK stays.
        call("/admin/simulator/apps/demo", "PUT", "{}".toByteArray(), admin = true)
        val after = json(call("/admin/simulator/apps/demo", admin = true).second)
        assertEquals(0, after["versions"]!!.jsonArray.size)
        assertEquals(1, after["apks"]!!.jsonArray.size)
        assertEquals(
          400,
          call("/admin/simulator/apps/demo/release/sync", "POST", admin = true).first,
        )
      }

      test("commands go through the policy and to the device they name") {
        start()
        registerPair()
        val (_, started) = startSession("paired")
        awaitLive(started)
        val (ok, reply) =
          command(started, """{"cmd":"rotary","device":"watch","delta":-1,"path":"/etc/x"}""")
        assertEquals(200, ok, reply.toString())
        val sent = runtime.commands.last()
        assertEquals(SimulatorDevice.WATCH, sent.device)
        assertEquals(json("""{"cmd":"rotary","delta":-1.0}"""), sent.command)
        assertEquals(422, command(started, """{"cmd":"shell","command":"id"}""").first)
        assertEquals(422, command(started, """{"cmd":"rotary","device":"phone","delta":1}""").first)
        // Operator tier: app state commands too; results never carry host paths.
        val (infoCode, info) = command(started, """{"cmd":"info","device":"watch"}""")
        assertEquals(200, infoCode)
        assertTrue("apk" !in info["result"]!!.jsonObject, info.toString())
        assertEquals(
          200,
          command(started, """{"cmd":"permissions","grant":["android.permission.CAMERA"]}""").first,
        )
      }

      test("a session is reached only with its secret") {
        start()
        registerPair()
        val (_, started) = startSession("phone")
        val path = started["statusPath"]!!.jsonPrimitive.content
        assertEquals(404, call(path).first)
        assertEquals(404, call("$path?secret=wrong").first)
        assertEquals(200, call("$path?secret=${started["secret"]!!.jsonPrimitive.content}").first)
        assertEquals(404, call(path, "DELETE").first)
      }

      test("signed in visitors get viewer access to apps that allow it") {
        start()
        registerPair("""{"access":"signed-in"}""")
        assertEquals(401, startSession("phone", admin = false).first, "signed out: told to sign in")
        signedIn = "someone"
        val (code, started) = startSession("phone", admin = false)
        assertEquals(201, code)
        assertEquals("viewer", started["tier"]!!.jsonPrimitive.content)
        awaitLive(started)
        assertEquals(422, command(started, """{"cmd":"permissions","grant":["x"]}""").first)
        assertEquals(200, command(started, """{"cmd":"tap","x":5,"y":5}""").first)
        assertEquals(
          listOf("demo"),
          Json.parseToJsonElement(call("$SIMULATOR_API/apps").second).jsonArray.map {
            it.jsonObject["appId"]!!.jsonPrimitive.content
          },
        )
      }

      test(
        "an app's APKs download to the operator, and to signed-in visitors only where it allows",
      ) {
        start()
        registerPair("""{"access":"signed-in"}""")
        fun download(path: String, admin: Boolean = false): Response {
          val builder = Request.Builder().url(url(path))
          if (admin) builder.header(SIMULATOR_ADMIN_HEADER, TOKEN)
          return client.newCall(builder.build()).execute()
        }
        val phone = "$SIMULATOR_API/apps/demo/apks/phone"

        download(phone, admin = true).use {
          assertEquals(200, it.code)
          val bytes = it.body.bytes()
          assertTrue(bytes.contentEquals(SimulatorFixtures.phoneApk()))
          val sha =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { b ->
              "%02x".format(b)
            }
          assertEquals(sha, it.header(SIMULATOR_APK_SHA256_HEADER))
          assertEquals("com.example.phone", it.header(SIMULATOR_APK_PACKAGE_HEADER))
          assertContains(it.header("Content-Disposition").orEmpty(), "demo-phone.apk")
        }
        download("$SIMULATOR_API/apps/demo/apks/watch", admin = true).use {
          assertEquals(200, it.code)
        }
        download("$SIMULATOR_API/apps/demo/apks/tv", admin = true).use {
          assertEquals(404, it.code)
        }
        download("$SIMULATOR_API/apps/nope/apks/phone", admin = true).use {
          assertEquals(404, it.code)
        }

        // Signed out, nothing; signed in, nothing until the app allows downloads.
        download(phone).use { assertEquals(404, it.code) }
        signedIn = "github:octocat"
        download(phone).use { assertEquals(404, it.code) }
        fun listed() =
          Json.parseToJsonElement(call("$SIMULATOR_API/apps").second).jsonArray.single().jsonObject
        assertEquals("false", listed()["downloadable"]!!.jsonPrimitive.content)
        assertEquals(
          200,
          call(
              "/admin/simulator/apps/demo",
              "PUT",
              """{"access":"signed-in","download":true}""".toByteArray(),
              admin = true,
            )
            .first,
        )
        assertEquals("true", listed()["downloadable"]!!.jsonPrimitive.content)
        download(phone).use {
          assertEquals(200, it.code)
          assertTrue(it.body.bytes().contentEquals(SimulatorFixtures.phoneApk()))
        }
        // An operator-only app stays the operator's, download or not.
        call(
          "/admin/simulator/apps/demo",
          "PUT",
          """{"access":"operator","download":true}""".toByteArray(),
          admin = true,
        )
        download(phone).use { assertEquals(404, it.code) }
      }

      test("a release's APK downloads by its version") {
        start()
        releaseTags += listOf("v1", "v2")
        val config =
          """{"access":"signed-in","download":true,"release":{"repository":"acme/app","phoneAsset":"app-{tag}.apk","versions":2}}"""
        assertEquals(
          200,
          call("/admin/simulator/apps/demo", "PUT", config.toByteArray(), admin = true).first,
        )
        assertEquals(
          200,
          call("/admin/simulator/apps/demo/release/sync", "POST", admin = true).first,
        )
        signedIn = "github:octocat"
        for ((query, tag) in listOf("" to "v2", "?version=v1" to "v1")) {
          client
            .newCall(
              Request.Builder().url(url("$SIMULATOR_API/apps/demo/apks/phone$query")).build(),
            )
            .execute()
            .use {
              assertEquals(200, it.code, query)
              assertEquals(tag, it.header(SIMULATOR_APK_VERSION_HEADER))
              assertEquals("com.example.r${tag.drop(1)}", it.header(SIMULATOR_APK_PACKAGE_HEADER))
              assertContains(it.header("Content-Disposition").orEmpty(), "demo-phone-$tag.apk")
            }
        }
        for (bad in listOf("v9", "../v1")) {
          client
            .newCall(
              Request.Builder()
                .url(url("$SIMULATOR_API/apps/demo/apks/phone?version=$bad"))
                .build(),
            )
            .execute()
            .use { assertEquals(404, it.code, bad) }
        }
      }

      test("the index offers sign-in, then links the apps a signed-in visitor may run") {
        start(signIn = SimulatorSignIn("/auth/github/start", "/auth/github/logout"))
        registerPair("""{"access":"signed-in","label":"Demo <app>","description":"A & B"}""")

        val signedOut = call("/").second
        assertContains(signedOut, """href="/auth/github/start?return=%2F"""")
        assertContains(signedOut, "Sign in to see the apps you can run.")
        assertFalse(signedOut.contains("/simulator/demo"), "signed out: no app is listed")
        val viewer = call("/simulator/demo").second
        assertContains(
          viewer,
          "\"signIn\":\"/auth/github/start\"",
          message = "a refused start links here",
        )
        assertContains(viewer, """<a class="muted crumb" href="/">All apps</a>""")

        signedIn = "github:someone"
        val page = call("/").second
        assertContains(page, "Signed in as someone")
        assertContains(page, """<a href="/simulator/demo"><strong>Demo &lt;app&gt;</strong></a>""")
        assertContains(page, "<dd>phone · watch · paired</dd>")
        val starts =
          listOf("phone" to "phone", "watch" to "watch", "paired" to "phone and watch, paired")
        for ((mode, label) in starts) {
          assertContains(
            page,
            """<a class="button icon" href="/simulator/demo?mode=$mode&amp;run=1" """ +
              """aria-label="Start Demo &lt;app&gt; on $label"><svg""",
            message = "an icon launch button per mode",
          )
        }
        // The collapsed row's displays start it too: the phone alone, the watch with its phone.
        val tile =
          page.substringAfter("""<li class="tile" data-app="demo"""").substringBefore("</li>")
        assertContains(
          tile,
          """<a class="run" data-mode="phone" href="/simulator/demo?mode=phone&amp;run=1"""",
        )
        assertContains(tile, "Start phone</span>")
        assertContains(
          tile,
          """<a class="run" data-mode="paired" data-solo="watch" """ +
            """data-solo-label="Start Demo &lt;app&gt; on watch" """ +
            """data-paired-label="Start Demo &lt;app&gt; on phone and watch, paired" """ +
            """href="/simulator/demo?mode=paired&amp;run=1"""",
          message = "the pair, or with Shift its watch alone",
        )
        assertContains(tile, "Start phone + watch<small>Shift: watch only</small></span>")
        assertFalse(tile.contains("mode=watch"), "a watch beside a phone starts the pair")
        assertContains(tile, """<a class="tname" href="/simulator/demo" """, message = "its page")
        assertContains(page, "<p>A &amp; B</p>")
        assertContains(
          page,
          """<li class="tile" data-app="demo" data-search=""",
          message = "the collapsed row",
        )
        assertContains(page, """data-app="demo" aria-label="Favourite Demo &lt;app&gt;"""")
        assertContains(page, """fetch("/auth/github/logout?return=%2F"""")
        assertFalse(page.contains("Sign in with GitHub"))
      }

      test("the index shows each app's startup screen, served only to whoever could start it") {
        start(signIn = SimulatorSignIn("/auth/github/start", "/auth/github/logout"))
        registerPair("""{"access":"signed-in","label":"Demo"}""")
        signedIn = "github:someone"
        assertFalse(call("/").second.contains("/startup/"), "no shot until a session boots it")
        assertContains(call("/").second, """<span class="shot phone none">D</span>""")
        val frame =
          SimulatorSessions.Frame(
            device = SimulatorDevice.PHONE,
            seq = 1,
            pngBase64 = java.util.Base64.getEncoder().encodeToString(SimulatorFixtures.PNG),
            widthPx = 1,
            heightPx = 1,
            digest = "d",
            takenAtMillis = 1,
          )
        simulator!!.startupShots!!.store("demo", null, frame)

        val page = call("/").second
        assertContains(page, """src="/simulator/demo/startup/phone.png?t=""")
        val (code, _) = call("/simulator/demo/startup/phone.png")
        assertEquals(200, code)
        assertEquals(404, call("/simulator/demo/startup/watch.png").first, "no watch shot yet")
        assertEquals(404, call("/simulator/demo/startup/tablet.png").first, "no tablet shot yet")
        simulator!!.startupShots!!.store("demo", null, frame, SimulatorDeviceProfile.of("tablet")!!)
        assertEquals(200, call("/simulator/demo/startup/tablet.png").first, "a display's own shot")
        assertFalse(
          call("/").second.contains("/startup/tablet.png"),
          "the index shows the default's",
        )
        assertEquals(404, call("/simulator/demo/startup/fit-412x915-420.png").first)
        signedIn = null
        assertEquals(404, call("/simulator/demo/startup/tablet.png").first)
        assertEquals(404, call("/simulator/demo/startup/phone.png").first, "signed out: nothing")
      }

      test(
        "the index lists no operator-only app to a signed-in visitor, and every app to the operator",
      ) {
        start()
        registerPair()
        signedIn = "github:someone"
        val page = call("/").second
        assertContains(page, "There are no apps you can run yet.")
        assertFalse(page.contains("/simulator/demo"))
        assertFalse(page.contains("sim-signout"), "no sign-in configured: no sign-out button")
        assertContains(call("/", admin = true).second, """href="/simulator/demo"""")
      }

      test("the pages' script and style come from this origin, cached for good under their hash") {
        start()
        for (name in
          listOf(
            "viewer.js",
            "gestures.js",
            "favourites.js",
            "filters.js",
            "start.js",
            "viewer.css",
          )) {
          val versioned = SimulatorWebAssets.url(name)
          response(versioned).use {
            assertEquals(200, it.code, name)
            assertEquals("public, max-age=31536000, immutable", it.header("Cache-Control"), name)
            assertContentEquals(SimulatorWebAssets.asset(name)!!.bytes, it.body.bytes(), name)
          }
          // An old page's version is still served, but not kept.
          response("/simulator-web/$name?v=0").use {
            assertEquals(200, it.code, name)
            assertEquals("no-cache", it.header("Cache-Control"), name)
          }
        }
        assertEquals(404, call("/simulator-web/nothing.js").first)
        assertContains(
          response(SimulatorWebAssets.url("viewer.js")).use { it.header("Content-Type") }!!,
          "javascript",
        )
        assertContains(
          response(SimulatorWebAssets.url("viewer.css")).use { it.header("Content-Type") }!!,
          "text/css",
        )
      }

      test(
        "the index groups apps by repository, others last, each repository with a favourite star",
      ) {
        start()
        registerPair("""{"label":"Demo","repository":"Example/Samples"}""")
        val other = """{"label":"Loose"}""".toByteArray()
        assertEquals(200, call("/admin/simulator/apps/loose", "PUT", other, admin = true).first)
        assertEquals(
          200,
          call(
              "/admin/simulator/apps/loose/apks/phone",
              "PUT",
              SimulatorFixtures.phoneApk(),
              admin = true,
            )
            .first,
        )
        val page = call("/", admin = true).second
        val repo = page.indexOf("""<section class="repo" data-repo="example/samples">""")
        val others =
          page.indexOf(
            """<section class="repo" data-repo=""><h2><span class="title"><span class="rname">Other apps""",
          )
        assertTrue(repo >= 0 && others > repo, "the repository's group, then other apps")
        assertContains(page, """aria-label="Favourite Example/Samples"""")
        assertContains(
          page,
          """<a href="https://github.com/Example/Samples" title="Example/Samples">""" +
            """<span class="owner">Example/</span><span class="rname">Samples</span></a>""",
        )
        assertTrue(page.indexOf("/simulator/demo") in repo until others, "demo is in its group")
        assertTrue(page.indexOf("/simulator/loose") > others, "loose is under other apps")
        // The index's script, from this origin under its content's hash: what it keeps in the
        // browser.
        val script = Regex("""<script src="(/simulator-web/favourites\.js\?v=[0-9a-f]+)">""")
        val favourites =
          call(checkNotNull(script.find(page)) { "no favourites script" }.groupValues[1])
        assertEquals(200, favourites.first)
        assertContains(favourites.second, "sim-favourites")
        assertContains(favourites.second, "sim-app-favourites")
        assertContains(favourites.second, "sim-expanded")
        val listed =
          Json.parseToJsonElement(call("$SIMULATOR_API/apps", admin = true).second).jsonArray
        assertEquals(
          "Example/Samples",
          listed
            .first { it.jsonObject["appId"]!!.jsonPrimitive.content == "demo" }
            .jsonObject["repository"]!!
            .jsonPrimitive
            .content,
        )
        val bad = """{"repository":"not a repo"}""".toByteArray()
        assertEquals(400, call("/admin/simulator/apps/demo", "PUT", bad, admin = true).first)
      }

      test(
        "status reports the service's health as a page and as JSON, and every page has a footer",
      ) {
        start()
        val json = json(call("/status.json").second)
        assertEquals("android-simulator/status/v1", json["schema"]!!.jsonPrimitive.content)
        assertEquals(SimulatorServiceInfo.version, json["version"]!!.jsonPrimitive.content)
        assertTrue(json["status"]!!.jsonPrimitive.content in setOf("ok", "degraded"))
        assertEquals(
          4,
          json["simulator"]!!.jsonObject["maxSessions"]!!.jsonPrimitive.content.toInt(),
        )
        assertTrue(json["jvm"]!!.jsonObject["heapUsedBytes"]!!.jsonPrimitive.content.toLong() > 0)
        val (code, page) = call("/status")
        assertEquals(200, code)
        assertContains(page, "Server status")
        assertContains(page, """<a href="/status.json">""")
        assertEquals(SimulatorServiceInfo.version, call("/version").second.trim())
        // The footer: on the index and on the status page itself.
        for (path in listOf("/", "/status")) {
          assertContains(
            call(path).second,
            """<footer class="sim-footer muted">Android simulator """,
          )
          assertContains(call(path).second, """<a href="/status">Status</a></footer>""")
        }
      }

      test("the status says disabled when the simulator is off") {
        start(enabled = false)
        assertEquals(
          "disabled",
          json(call("/status.json").second)["status"]!!.jsonPrimitive.content,
        )
      }

      test("a pull request build is offered on the apps it builds, by repository and package") {
        fun app(id: String, repo: String?, pkg: String) =
          SimulatorAppV1(
            appId = id,
            config = SimulatorAppConfig(repository = repo),
            apks = listOf(SimulatorApkV1("phone", pkg, "0".repeat(64), 1, 0)),
            modes = listOf("phone"),
          )
        fun build(id: String, project: String, vararg pkgs: String) =
          SimulatorBuildRecord(
            buildId = id,
            project = project,
            pr = 7,
            publisher = "someone",
            visibility = "collaborators",
            createdAtEpochMillis = 0,
            expiresAtEpochMillis = 1,
            apks = pkgs.map { SimulatorApkV1("phone", it, "0".repeat(64), 1, 0) },
            archiveSha256 = "0".repeat(64),
          )
        val mobile = app("mobile", "o/r", "ee.example.mobile")
        val wear = app("wear", "O/R", "ee.example.wear")
        val other = app("other", "o/other", "ee.example.mobile")
        val loose = app("loose", null, "ee.example.mobile")
        val apps = listOf(mobile, wear, other, loose)
        val builds =
          listOf(
            build("m", "o/r", "ee.example.mobile"),
            build("w", "o/r", "ee.example.wear"),
            build("debug", "o/r", "ee.example.mobile.debug"),
            build("x", "o/elsewhere", "ee.example.mobile"),
          )
        assertEquals(listOf("m", "debug"), buildsOf(mobile, apps, builds).map { it.buildId })
        assertEquals(listOf("w", "debug"), buildsOf(wear, apps, builds).map { it.buildId })
        assertEquals(emptyList(), buildsOf(other, apps, builds).map { it.buildId })
        assertEquals(emptyList(), buildsOf(loose, apps, builds).map { it.buildId })
      }

      test("the index says when the simulator is off") {
        start(enabled = false)
        assertContains(call("/").second, "This server does not run the simulator.")
      }

      test("a full host queues new sessions, and a full queue refuses them") {
        start(maxSessions = 1, maxQueued = 1)
        registerPair()
        val (_, first) = startSession("phone")
        awaitLive(first)
        val (code, second) = startSession("watch")
        assertEquals(201, code)
        val status =
          json(
            call(
                second["statusPath"]!!.jsonPrimitive.content +
                  "?secret=" +
                  second["secret"]!!.jsonPrimitive.content,
              )
              .second,
          )
        assertEquals("queued", status["stage"]!!.jsonPrimitive.content)
        assertEquals(0, status["queueAhead"]!!.jsonPrimitive.content.toInt())
        assertEquals(429, startSession("paired").first)
        val capacity = json(call("/admin/simulator/capacity", admin = true).second)
        assertEquals(1, capacity["queued"]!!.jsonPrimitive.content.toInt())
        // The first ending lets the second boot.
        call(
          first["statusPath"]!!.jsonPrimitive.content,
          "DELETE",
          headers = mapOf(SIMULATOR_SECRET_HEADER to first["secret"]!!.jsonPrimitive.content),
        )
        awaitLive(second)
      }

      test("the feature flag gates starts") {
        start(enabled = false)
        registerPair()
        assertEquals(503, startSession("phone").first)
        assertEquals(
          false,
          json(call("$SIMULATOR_API/status").second)["enabled"]!!.jsonPrimitive.content.toBoolean(),
        )
      }

      test("embeds need the app's consent, its origins and a token") {
        start()
        registerPair()
        assertEquals(404, response("/simulator/embed/demo").use { it.code }, "not embeddable")
        assertEquals(
          409,
          call("/admin/simulator/apps/demo/embed-tokens", "POST", admin = true).first,
        )
        registerPair(
          """{"embed":{"enabled":true,"origins":["https://docs.example.com"],"maxConcurrentSessions":1}}""",
        )
        response("/simulator/embed/demo").use {
          assertEquals(200, it.code)
          val csp = assertNotNull(it.header("Content-Security-Policy"))
          assertTrue("frame-ancestors https://docs.example.com" in csp, csp)
          assertTrue(it.body.string().contains("\"parents\":[\"https://docs.example.com\"]"))
        }
        assertEquals(
          404,
          startSession("phone", admin = false, extra = ""","embed":true""").first,
          "no token",
        )
        assertEquals(
          404,
          startSession("phone", admin = false, extra = ""","embedToken":"forged.token"""").first,
        )
        val minted =
          json(
            call(
                "/admin/simulator/apps/demo/embed-tokens",
                "POST",
                """{"ttlSeconds":600}""".toByteArray(),
                admin = true,
              )
              .second,
          )
        val token = minted["token"]!!.jsonPrimitive.content
        assertTrue(
          minted["embedPath"]!!.jsonPrimitive.content.startsWith("/simulator/embed/demo?token="),
        )
        val (code, started) =
          startSession("watch", admin = false, extra = ""","embedToken":"$token"""")
        assertEquals(201, code, started.toString())
        assertEquals("viewer", started["tier"]!!.jsonPrimitive.content)
        assertEquals(
          429,
          startSession("phone", admin = false, extra = ""","embedToken":"$token"""").first,
          "one embedded session at a time",
        )
      }

      test("anonymous embeds start without a token") {
        start()
        registerPair(
          """{"embed":{"enabled":true,"anonymous":true,"origins":["https://docs.example.com"]}}""",
        )
        assertEquals(201, startSession("phone", admin = false, extra = ""","embed":true""").first)
      }

      test("an embed's page lists the startup screens its visitor may load") {
        start()
        registerPair("""{"embed":{"enabled":true,"origins":["https://docs.example.com"]}}""")
        val frame =
          SimulatorSessions.Frame(
            device = SimulatorDevice.PHONE,
            seq = 1,
            pngBase64 = java.util.Base64.getEncoder().encodeToString(SimulatorFixtures.PNG),
            widthPx = 1,
            heightPx = 1,
            digest = "d",
            takenAtMillis = 1,
          )
        val shots = simulator!!.startupShots!!
        shots.store("demo", null, frame)
        shots.store("demo", null, frame, SimulatorDeviceProfile.of("tablet")!!)
        // A token embed's visitor, not signed in here, could not load them: the page lists none.
        response("/simulator/embed/demo").use {
          assertContains(it.body.string(), "\"startupShots\":{}")
        }
        assertEquals(404, call("/simulator/demo/startup/tablet.png").first)

        // Anyone may start an anonymous embed, so anyone may see how it starts.
        registerPair(
          """{"embed":{"enabled":true,"anonymous":true,"origins":["https://docs.example.com"]}}""",
        )
        response("/simulator/embed/demo").use {
          val body = it.body.string()
          assertContains(body, "\"tablet\":")
          assertContains(body, "\"phone\":")
        }
        assertEquals(200, call("/simulator/demo/startup/tablet.png").first)
        assertEquals(200, call("/simulator/demo/startup/phone.png").first)
      }

      test("a session on another backend says what it lacks") {
        runtime.others = listOf(runtime.apksim)
        start()
        registerPair()
        val page = call("/simulator/demo", admin = true).second
        assertContains(page, "id=\"sim-backend\"")
        assertFalse("automaticBackend" in page, "the page offers the choice")
        val config = """{"backend":"apksim"}""".toByteArray()
        assertEquals(200, call("/admin/simulator/apps/demo", "PUT", config, admin = true).first)
        assertContains(call("/simulator/demo", admin = true).second, "automaticBackend")
        val (code, started) = startSession("phone", extra = ""","backend":"apksim"""")
        assertEquals(201, code)
        assertEquals("apksim", started["backend"]!!.jsonPrimitive.content)
        val messages = LinkedBlockingQueue<JsonObject>()
        val socket =
          client.newWebSocket(
            Request.Builder()
              .url(
                "ws://127.0.0.1:$port${started["socketPath"]!!.jsonPrimitive.content}?secret=${started["secret"]!!.jsonPrimitive.content}",
              )
              .build(),
            object : WebSocketListener() {
              override fun onMessage(webSocket: WebSocket, text: String) {
                messages += json(text)
              }
            },
          )
        try {
          val lane = generateSequence {
            messages.poll(10, TimeUnit.SECONDS)
          }
            .first { it["type"]!!.jsonPrimitive.content == "lane" }
          fun names(key: String) = lane[key]!!.jsonArray.map { it.jsonPrimitive.content }
          assertEquals("apksim", lane["backend"]!!.jsonPrimitive.content)
          assertEquals(listOf("one app"), names("limits"))
          assertTrue("tap" in names("commands"))
          assertFalse("permissions" in names("commands"))
          assertEquals(setOf("audio", "displayList"), names("missing").toSet())
        } finally {
          socket.close(1000, null)
        }
        assertEquals(422, startSession("phone", extra = ""","backend":"nope"""").first)
      }

      test("the socket streams stages, the lane and frames for both paired devices") {
        start()
        registerPair()
        val (_, started) = startSession("paired")
        val messages = LinkedBlockingQueue<JsonObject>()
        val socket =
          client.newWebSocket(
            Request.Builder()
              .url(
                "ws://127.0.0.1:$port${started["socketPath"]!!.jsonPrimitive.content}?secret=${started["secret"]!!.jsonPrimitive.content}",
              )
              .build(),
            object : WebSocketListener() {
              override fun onMessage(webSocket: WebSocket, text: String) {
                messages += json(text)
              }
            },
          )
        try {
          val seen = mutableListOf<JsonObject>()
          fun next(type: String, device: String? = null): JsonObject {
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
              val m = messages.poll(100, TimeUnit.MILLISECONDS) ?: continue
              seen += m
              if (
                m["type"]!!.jsonPrimitive.content == type &&
                  (device == null || m["device"]?.jsonPrimitive?.content == device)
              )
                return m
            }
            error("no $type ${device.orEmpty()} in ${seen.map { it["type"] }}")
          }
          val lane = next("lane")
          assertEquals(
            listOf("phone", "watch"),
            lane["devices"]!!.jsonArray.map { it.jsonObject["device"]!!.jsonPrimitive.content },
          )
          assertTrue(
            "permissions" in lane["commands"]!!.jsonArray.map { it.jsonPrimitive.content },
            "operator lane",
          )
          next("frame", "phone")
          next("frame", "watch")
          assertTrue(seen.any { it["type"]!!.jsonPrimitive.content == "stage" })

          // A command over the socket, with an id, is answered; one the policy refuses says why.
          socket.send(
            """{"type":"command","id":7,"cmd":"key","device":"watch","key":"stem_primary"}""",
          )
          val result = next("result")
          assertEquals(7, result["id"]!!.jsonPrimitive.content.toInt())
          assertEquals(
            json("""{"cmd":"key","key":"STEM_PRIMARY"}"""),
            runtime.commands.last { it.command["cmd"] == JsonPrimitive("key") }.command,
          )
          socket.send("""{"type":"command","cmd":"quit"}""")
          assertEquals("false", next("result")["ok"]!!.jsonPrimitive.content)

          // Events reach the viewer filtered and tagged with their device.
          runtime.processes
            .last()
            .emit(
              SimulatorDevice.WATCH,
              json("""{"event":"activity","state":"resumed","activity":"w.Main","apk":"/srv/x"}"""),
            )
          val event = next("event")
          assertEquals("watch", event["device"]!!.jsonPrimitive.content)
          assertTrue("apk" !in event["event"]!!.jsonObject)

          // Ending the session tells the socket.
          call(
            started["statusPath"]!!.jsonPrimitive.content,
            "DELETE",
            headers = mapOf(SIMULATOR_SECRET_HEADER to started["secret"]!!.jsonPrimitive.content),
          )
          next("ended")
          assertTrue(runtime.processes.last().closed)
        } finally {
          socket.cancel()
        }
      }

      test("every simulator JVM starts on a clean environment in the state dir") {
        val root = dir.toFile()
        val sdk = File(root, "sdk/platforms/android-36").apply { mkdirs() }.parentFile.parentFile
        val runtime =
          LauncherSimulatorRuntime(
            home = { File(root, "android-simulator") },
            androidSdk = { sdk },
            javaHome = File("/jdk"),
            stateDir = File(root, "state"),
            appsDir = File(root, "apps"),
          )
        val env = runtime.environment(sdk)
        assertEquals(
          setOf("PATH", "HOME", "LANG", "TZ", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT"),
          env.keys,
          "nothing of the server's environment, which holds operator secrets",
        )
        assertEquals("/jdk/bin:/usr/local/bin:/usr/bin:/bin", env["PATH"])
        assertTrue(
          "JAVA_TOOL_OPTIONS" !in env,
          "the jail sets user.home itself, not an option variable",
        )
        val host = runtime.host(File(root, "android-simulator"))
        assertEquals(File(root, "state/converted"), host.cacheDir)
        assertEquals(File("/jdk"), host.java)
        val builder = host.processBuilder(listOf("/jdk/bin/java", "-version"))
        assertEquals(listOf("/jdk/bin/java", "-version"), builder.command(), "no jail prefix")
        assertEquals(File(root, "state"), builder.directory())
        assertEquals(env, builder.environment().toMap())
      }

      test(
        "an app with allowHosts gets a jail whose proxy reaches only them, through the egress proxy",
      ) {
        val root = dir.toFile()
        val sandbox =
          ee.schimke.composeai.simulator.launch.AppSimulatorSandbox(
            ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap(),
            File(root, "state/jails"),
          )
        fun runtime(egress: File?) =
          LauncherSimulatorRuntime(
            home = { File(root, "android-simulator") },
            androidSdk = { null },
            javaHome = File("/jdk"),
            stateDir = File(root, "state"),
            appsDir = File(root, "apps"),
            sandbox = sandbox,
            egress = egress,
            onLog = {},
          )
        fun launch(vararg hosts: String) =
          SimulatorLaunch(
            sessionId = "s",
            mode = SimulatorMode.PHONE,
            apks = emptyMap(),
            network = "wifi",
            launcher = false,
            allowHosts = hosts.toSet(),
          )
        val egress = File("/run/sim-egress/egress.sock")
        assertTrue(
          runtime(egress).launchSandbox(launch()) === sandbox,
          "no hosts: the runner's jail",
        )
        assertTrue(
          runtime(null).launchSandbox(launch("example.com")) === sandbox,
          "no egress proxy: hosts change nothing",
        )
        val jail = assertNotNull(runtime(egress).launchSandbox(launch("example.com")))
        val network =
          jail.network as ee.schimke.composeai.simulator.launch.AppSimulatorNetwork.Proxy
        assertEquals(setOf("example.com"), network.allowHosts)
        assertEquals(egress, network.upstream)
        assertTrue(network.blockPrivateNetworks)
        assertEquals(setOf(80, 443), network.ports)
        assertTrue(jail.sandbox === sandbox.sandbox && jail.workDir == sandbox.workDir)
      }

      test("a sandboxed runtime hands the launcher its jail, which wraps every child JVM itself") {
        val root = dir.toFile()
        val sandbox =
          ee.schimke.composeai.simulator.launch.AppSimulatorSandbox(
            ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap(),
            File(root, "state/jails"),
          )
        val runtime =
          LauncherSimulatorRuntime(
            home = { File(root, "android-simulator") },
            androidSdk = { null },
            javaHome = File("/jdk"),
            stateDir = File(root, "state"),
            appsDir = File(root, "apps"),
            sandbox = sandbox,
          )
        val host = runtime.host(File(root, "android-simulator"))
        assertTrue(host.sandbox === sandbox)
        // The launcher wraps the command in the jail before this builder sees it: no prefix here.
        val builder = host.processBuilder(listOf("bwrap", "--", "/jdk/bin/java"))
        assertEquals(listOf("bwrap", "--", "/jdk/bin/java"), builder.command())
      }

      test("a provisioned host-natives directory reaches the launcher, and its path is redacted") {
        val root = dir.toFile()
        val natives = File(root, "opt/host-natives").apply { mkdirs() }
        fun runtime(hostNativesDir: File?) =
          LauncherSimulatorRuntime(
            home = { File(root, "android-simulator") },
            androidSdk = { null },
            javaHome = File("/jdk"),
            stateDir = File(root, "state"),
            appsDir = File(root, "apps"),
            hostNativesDir = hostNativesDir,
          )
        val withNatives = runtime(natives)
        assertEquals(natives, withNatives.host(File(root, "android-simulator")).hostNativesDir)
        assertTrue(natives.absolutePath in withNatives.hostRoots())
        assertNull(runtime(null).host(File(root, "android-simulator")).hostNativesDir)
        assertNull(
          runtime(File(root, "missing")).host(File(root, "android-simulator")).hostNativesDir,
          "a directory that is not there is none",
        )
      }

      test("the simulator home is the setting, the environment's, or the image's") {
        assertEquals(
          File("/opt/sim"),
          LauncherSimulatorRuntime.locateHome(
            env = { if (it == "ANDROID_SIMULATOR_HOME") "/opt/sim" else null },
            sysProp = { null },
          ),
        )
        assertEquals(
          File("/x/android-simulator"),
          LauncherSimulatorRuntime.locateHome(
            env = {
              if (it == "COMPOSE_PREVIEW_SIMULATOR") "/x/android-simulator/bin/android-simulator"
              else null
            },
            sysProp = { null },
          ),
        )
        assertEquals(
          File("/p"),
          LauncherSimulatorRuntime.locateHome(
            env = { "/ignored" },
            sysProp = { if (it == "composeai.serve.simulatorHome") "/p" else null },
          ),
        )
      }

      test("a server without the simulator says why") {
        val root = dir.toFile()
        val missing =
          LauncherSimulatorRuntime(
            home = { null },
            stateDir = File(root, "state"),
            appsDir = File(root, "apps"),
          )
        val unavailable = missing.availability() as SimulatorRuntime.Availability.Unavailable
        assertEquals(SimulatorRuntime.UNAVAILABLE_SIMULATOR, unavailable.code)
        val empty = File(root, "empty-home").apply { mkdirs() }
        val sdk = File(root, "sdk2/platforms").apply { mkdirs() }.parentFile
        val jdk = File(root, "jdk21").apply { mkdirs() }
        File(jdk, "release").writeText("JAVA_VERSION=\"21.0.2\"\n")
        File(jdk, "bin").mkdirs()
        File(jdk, "bin/java").apply {
          writeText("#!/bin/sh\n")
          setExecutable(true)
        }
        val incomplete =
          LauncherSimulatorRuntime(
            home = { empty },
            androidSdk = { sdk },
            javaHome = jdk,
            stateDir = File(root, "state"),
            appsDir = File(root, "apps"),
          )
        val reason = incomplete.availability() as SimulatorRuntime.Availability.Unavailable
        assertEquals(SimulatorRuntime.UNAVAILABLE_SIMULATOR, reason.code)
        assertTrue("lib-simulator" in reason.reason, reason.reason)
      }

      test("the embed rate limit forgets addresses that have gone quiet") {
        var now = 1_000_000L
        val registry = SimulatorAppRegistry(File(dir.toFile(), "apps-rate"), onLog = {})
        val sim =
          ServeSimulator(
            registry = registry,
            sessions = SimulatorSessions(registry, runtime, onLog = {}),
            embedTokens = SimulatorEmbedTokens(ByteArray(32)),
            embedStartsPerWindow = 2,
            embedWindowMillis = 600_000,
            clock = { now },
          )
        try {
          assertTrue(sim.admitEmbedStart("a"))
          assertTrue(sim.admitEmbedStart("a"))
          assertTrue(!sim.admitEmbedStart("a"), "two per window")
          repeat(5_000) { sim.admitEmbedStart("visitor-$it") }
          assertEquals(5_001, sim.trackedAddresses)
          now += 600_001
          assertTrue(sim.admitEmbedStart("a"), "a new window")
          assertEquals(1, sim.trackedAddresses, "every quiet address is dropped")
        } finally {
          sim.close()
        }
      }

      test("embed tokens are bound to their app and expire") {
        var now = 1_000_000L
        val tokens = SimulatorEmbedTokens("x".repeat(32).toByteArray(), clock = { now })
        val token = tokens.mint("demo", ttlSeconds = 120)
        assertTrue(tokens.verify(token, "demo"))
        assertTrue(!tokens.verify(token, "other"))
        // One character of the signature changed: its first, whose six bits all count (the last
        // carries bits the decoder drops, and may already be what a fixed tamper writes).
        val sig = token.substringAfter('.')
        val tampered =
          "${token.substringBefore('.')}.${if (sig[0] == 'A') 'B' else 'A'}${sig.drop(1)}"
        assertTrue(!tokens.verify(tampered, "demo"))
        assertTrue(
          !SimulatorEmbedTokens("y".repeat(32).toByteArray(), clock = { now })
            .verify(token, "demo"),
        )
        now += 121_000
        assertTrue(!tokens.verify(token, "demo"))
      }

      test("a viewer's scenario taps and snapshots, and its device-state steps are refused") {
        start()
        registerPair("""{"access":"signed-in"}""")
        signedIn = "github:someone"
        val (code, started) = startSession("phone", admin = false)
        assertEquals(201, code, "$started")
        awaitLive(started)
        val (ok, result) =
          scenario(
            started,
            """{"name": "smoke", "steps": [
             {"cmd": "tap", "x": 10, "y": 10},
             {"snapshot": "home"},
             {"battery": {"level": 5}}
           ]}""",
          )
        assertEquals(200, ok, "$result")
        val report = result["report"]!!.jsonObject
        val steps = report["steps"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
          listOf("true", "true", "false"),
          steps.map { it["ok"]!!.jsonPrimitive.content },
        )
        assertTrue("battery" in steps[2]["error"]!!.jsonPrimitive.content, "${steps[2]}")
        assertEquals("false", report["ok"]!!.jsonPrimitive.content)
        val snap = report["snapshots"]!!.jsonArray.single().jsonObject
        assertTrue("path" !in snap, "no path of this host's: $snap")
        assertTrue(result["snapshots"]!!.jsonObject["home"]!!.jsonPrimitive.content.isNotEmpty())
        val sent = runtime.commands.map { (it.command["cmd"] as JsonPrimitive).content }
        assertTrue("tap" in sent)
        assertTrue("battery" !in sent, "a viewer's scenario sets no device state")
        // A snapshot is the session's own frame: the simulator was never asked to write a file.
        assertTrue(runtime.commands.none { "path" in it.command }, "${runtime.commands}")
      }

      test("a scenario's vision screenshot asks the simulator for the filter") {
        start()
        registerPair("""{"access":"signed-in"}""")
        signedIn = "github:someone"
        val (code, started) = startSession("phone", admin = false)
        assertEquals(201, code, "$started")
        awaitLive(started)
        val (ok, result) =
          scenario(
            started,
            """{"name": "colour", "steps": [
             {"snapshot": {"name": "protan", "vision": "protanopia", "radius": 3}}
           ]}""",
          )
        assertEquals(200, ok, "$result")
        val step = result["report"]!!.jsonObject["steps"]!!.jsonArray.single().jsonObject
        assertEquals("true", step["ok"]!!.jsonPrimitive.content, "$step")
        assertTrue(result["snapshots"]!!.jsonObject["protan"]!!.jsonPrimitive.content.isNotEmpty())
        val shot =
          runtime.commands
            .map { it.command }
            .last { (it["cmd"] as JsonPrimitive).content == "screenshot" }
        assertEquals("protanopia", shot["vision"]!!.jsonPrimitive.content, "$shot")
        assertEquals("3", shot["radius"]!!.jsonPrimitive.content, "$shot")
        assertTrue("path" !in shot, "the simulator writes no file of this host's: $shot")
      }

      test("a scenario that would reach this host is refused before it runs") {
        start()
        registerPair()
        val (_, started) = startSession("phone")
        awaitLive(started)
        for (bad in
          listOf(
            """{"steps": [{"include": "/etc/passwd"}]}""",
            """{"state": "/srv/simulator/state.json", "steps": [{"cmd": "tap", "x": 1, "y": 1}]}""",
            """{"steps": [{"peer": {"op": "start", "command": "sh"}}]}""",
            """{"launch": {"network": "full"}, "steps": [{"cmd": "info"}]}""",
            """{"steps": [{"sleep": 600000}]}""",
          )) {
          val (code, problem) = scenario(started, bad)
          assertEquals(400, code, "$bad: $problem")
          assertEquals("simulator_scenario_invalid", problem["code"]!!.jsonPrimitive.content)
        }
        // A command the policy does not name fails its step, and nothing reaches the simulator.
        val (ok, result) = scenario(started, """{"steps": [{"cmd": "shell", "args": "id"}]}""")
        assertEquals(200, ok)
        assertEquals("false", result["report"]!!.jsonObject["ok"]!!.jsonPrimitive.content)
        assertTrue(
          runtime.commands.none { (it.command["cmd"] as JsonPrimitive).content == "shell" },
        )
      }

      test("a viewer's scenario sees only the events its socket would") {
        start()
        registerPair("""{"access":"signed-in"}""")
        signedIn = "github:someone"
        val (_, started) = startSession("phone", admin = false)
        awaitLive(started)
        val process = runtime.processes.last()
        val emitter = Thread {
          Thread.sleep(300)
          process.emit(
            SimulatorDevice.PHONE,
            json("""{"event":"http","method":"GET","url":"https://secret.example/token?k=1"}"""),
          )
        }
        emitter.start()
        val (ok, result) =
          scenario(started, """{"steps": [{"sleep": 1500, "expect": {"events.0": null}}]}""")
        emitter.join()
        assertEquals(200, ok, "$result")
        assertTrue("secret.example" !in result.toString(), "$result")
      }

      test("a busy scenario still sees new events once its buffer is full") {
        start()
        registerPair()
        val (_, started) = startSession("phone")
        awaitLive(started)
        val process = runtime.processes.last()
        val emitter = Thread {
          Thread.sleep(100)
          repeat(2_100) {
            process.emit(SimulatorDevice.PHONE, json("""{"event":"tick","n":$it}"""))
          }
          Thread.sleep(1_200)
          process.emit(SimulatorDevice.PHONE, json("""{"event":"done"}"""))
        }
        emitter.start()
        val (ok, result) =
          scenario(
            started,
            """{"steps": [{"sleep": 1000},
                      {"waitFor": {"event": "done", "new": true, "timeoutMs": 5000}}]}""",
          )
        emitter.join()
        assertEquals(200, ok, "$result")
        assertEquals("true", result["report"]!!.jsonObject["ok"]!!.jsonPrimitive.content, "$result")
      }

      test(
        "socket command queue coalesces pointer moves, scrolls and rotary without dropping gestures",
      ) {
        val queue = SocketCommandQueue()
        queue.enqueue(json("""{"type":"command","cmd":"touch","action":"down","x":10,"y":20}"""))
        queue.enqueue(json("""{"type":"command","cmd":"touch","action":"move","x":10,"y":30}"""))
        queue.enqueue(json("""{"type":"command","cmd":"touch","action":"move","x":10,"y":50}"""))
        queue.enqueue(json("""{"type":"command","cmd":"touch","action":"up","x":10,"y":50}"""))
        queue.enqueue(
          json(
            """{"type":"command","cmd":"scroll","x":100,"y":200,"vscroll":-1.5,"hscroll":0.5}""",
          ),
        )
        queue.enqueue(
          json(
            """{"type":"command","cmd":"scroll","x":105,"y":210,"vscroll":-2.0,"hscroll":0.25}""",
          ),
        )
        queue.enqueue(
          json(
            """{"type":"command","cmd":"rotary","device":"watch","delta":-1.0,"count":1,"settleMs":0}""",
          ),
        )
        queue.enqueue(
          json(
            """{"type":"command","cmd":"rotary","device":"watch","delta":-1.5,"count":1,"settleMs":0}""",
          ),
        )
        // Commands with an id are never coalesced with fire-and-forget ones.
        queue.enqueue(
          json(
            """{"type":"command","id":9,"cmd":"scroll","x":1,"y":1,"vscroll":-1.0,"hscroll":0.0}""",
          ),
        )

        val items = queue.snapshot()
        assertEquals(6, items.size, "$items")
        assertEquals("down", items[0]["action"]!!.jsonPrimitive.content)
        assertEquals("move", items[1]["action"]!!.jsonPrimitive.content)
        assertEquals(50, items[1]["y"]!!.jsonPrimitive.content.toInt())
        assertEquals("up", items[2]["action"]!!.jsonPrimitive.content)
        assertEquals("scroll", items[3]["cmd"]!!.jsonPrimitive.content)
        assertEquals(105, items[3]["x"]!!.jsonPrimitive.content.toInt())
        assertEquals(-3.5, items[3]["vscroll"]!!.jsonPrimitive.content.toDouble(), 1e-6)
        assertEquals(0.75, items[3]["hscroll"]!!.jsonPrimitive.content.toDouble(), 1e-6)
        assertEquals("rotary", items[4]["cmd"]!!.jsonPrimitive.content)
        assertEquals(-2.5, items[4]["delta"]!!.jsonPrimitive.content.toDouble(), 1e-6)
        assertEquals(9, items[5]["id"]!!.jsonPrimitive.content.toInt())
        queue.close()
      }

      test("a newer camera frame replaces one still queued") {
        val queue = SocketCommandQueue()
        queue.enqueue(json("""{"type":"command","cmd":"camera","frame":{"base64":"AAAA"}}"""))
        queue.enqueue(json("""{"type":"command","cmd":"camera","frame":{"base64":"BBBB"}}"""))
        queue.enqueue(json("""{"type":"command","cmd":"camera","live":false}"""))
        assertEquals(
          listOf(
            json("""{"type":"command","cmd":"camera","frame":{"base64":"BBBB"}}"""),
            json("""{"type":"command","cmd":"camera","live":false}"""),
          ),
          queue.snapshot(),
        )
      }

      test("coalesced timed moves keep the samples they replace") {
        val queue = SocketCommandQueue()
        queue.enqueue(
          json("""{"type":"command","cmd":"touch","action":"down","x":10,"y":100,"t":1000}"""),
        )
        queue.enqueue(
          json("""{"type":"command","cmd":"touch","action":"move","x":10,"y":90,"t":1016}"""),
        )
        queue.enqueue(
          json(
            """{"type":"command","cmd":"touch","action":"move","x":10,"y":70,"t":1032,"history":[[10,80,1024]]}""",
          ),
        )
        queue.enqueue(
          json("""{"type":"command","cmd":"touch","action":"move","x":10,"y":60,"t":1048}"""),
        )
        val moved = queue.snapshot()[1]
        assertEquals(
          json(
            """{"type":"command","cmd":"touch","action":"move","x":10,"y":60,"t":1048,"history":[[10,90,1016],[10,80,1024],[10,70,1032]]}""",
          ),
          moved,
        )
        // Untimed moves (an older client) keep only the newest position.
        queue.enqueue(json("""{"type":"command","cmd":"touch","action":"up","x":10,"y":60}"""))
        queue.enqueue(json("""{"type":"command","cmd":"touch","action":"move","x":1,"y":1}"""))
        queue.enqueue(json("""{"type":"command","cmd":"touch","action":"move","x":2,"y":2}"""))
        assertEquals(
          json("""{"type":"command","cmd":"touch","action":"move","x":2,"y":2}"""),
          queue.snapshot().last(),
        )
        queue.close()
      }

      test("several fingers' moves become the later one, and their lifts are kept") {
        fun touch(action: String, x: Int) =
          json(
            """{"type":"command","cmd":"touch","action":"$action","x":$x,"y":1,"t":$x,"pointers":[{"id":0,"x":$x,"y":1},{"id":1,"x":9,"y":9}]}""",
          )
        val queue = SocketCommandQueue(maxSize = 1)
        assertTrue(queue.enqueue(touch("move", 1)))
        assertTrue(queue.enqueue(touch("move", 2)))
        assertEquals(listOf(touch("move", 2)), queue.snapshot())
        queue.enqueue(json("""{"type":"command","id":1,"cmd":"tap","x":1,"y":1}"""))
        assertTrue(queue.enqueue(touch("pointerUp", 3)))
        assertTrue(queue.enqueue(touch("cancel", 4)))
        queue.close()
      }

      test(
        "socket command queue reports overflow for non-coalescible commands while preserving touch up",
      ) {
        val queue = SocketCommandQueue(maxSize = 2)
        assertTrue(queue.enqueue(json("""{"type":"command","id":1,"cmd":"tap","x":1,"y":1}""")))
        assertTrue(queue.enqueue(json("""{"type":"command","id":2,"cmd":"tap","x":2,"y":2}""")))
        // Queue is full with no drop-safe touch moves: reject explicitly rather than dropping
        // silently.
        assertTrue(!queue.enqueue(json("""{"type":"command","id":3,"cmd":"tap","x":3,"y":3}""")))
        // A pointer release is still admitted into headroom so an active drag is never stranded
        // down.
        assertTrue(
          queue.enqueue(json("""{"type":"command","cmd":"touch","action":"up","x":3,"y":3}""")),
        )
        assertEquals(3, queue.snapshot().size)
        queue.close()

        // When a drop-safe touch move is present, it is evicted to admit a discrete command.
        val evictQueue = SocketCommandQueue(maxSize = 2)
        assertTrue(
          evictQueue.enqueue(
            json("""{"type":"command","cmd":"touch","action":"move","x":1,"y":1}"""),
          ),
        )
        assertTrue(
          evictQueue.enqueue(json("""{"type":"command","id":1,"cmd":"tap","x":2,"y":2}""")),
        )
        assertTrue(
          evictQueue.enqueue(json("""{"type":"command","id":2,"cmd":"tap","x":3,"y":3}""")),
        )
        assertEquals(
          listOf("1", "2"),
          evictQueue.snapshot().map { it["id"]!!.jsonPrimitive.content },
        )
        evictQueue.close()
      }

      test("socket command queue streams glasses touchpad moves and keeps their release") {
        val queue = SocketCommandQueue()
        val pad = """"type":"command","cmd":"touchpad","device":"phone","display":1"""
        assertTrue(queue.enqueue(json("""{$pad,"action":"down","x":10,"y":10}""")))
        assertTrue(queue.enqueue(json("""{$pad,"action":"move","x":20,"y":10,"t":1}""")))
        // Consecutive pad moves coalesce into one.
        assertTrue(queue.enqueue(json("""{$pad,"action":"move","x":30,"y":10,"t":2}""")))
        assertEquals(2, queue.snapshot().size)
        // A move on another display is not merged into the pad's.
        assertTrue(
          queue.enqueue(
            json(
              """{"type":"command","cmd":"touch","device":"phone","action":"move","x":1,"y":1}""",
            ),
          ),
        )
        assertEquals(
          listOf("touchpad", "touchpad", "touch"),
          queue.snapshot().map { it["cmd"]!!.jsonPrimitive.content },
        )
        // The release is admitted even when the queue is full of undroppable commands.
        val full = SocketCommandQueue(maxSize = 1)
        assertTrue(full.enqueue(json("""{"type":"command","id":1,"cmd":"tap","x":1,"y":1}""")))
        assertTrue(full.enqueue(json("""{$pad,"action":"up","x":30,"y":10}""")))
        assertEquals(2, full.snapshot().size)
        // A pad move is drop-safe: a full queue evicts it to admit a discrete command.
        val evict = SocketCommandQueue(maxSize = 1)
        assertTrue(evict.enqueue(json("""{$pad,"action":"move","x":20,"y":10}""")))
        assertTrue(evict.enqueue(json("""{"type":"command","id":1,"cmd":"tap","x":1,"y":1}""")))
        assertEquals(listOf("tap"), evict.snapshot().map { it["cmd"]!!.jsonPrimitive.content })
        evict.close()
        queue.close()
        full.close()
      }

      test("the socket streams binary frames with frameAck and delivers native scroll commands") {
        start()
        registerPair()
        val (_, started) = startSession("phone")
        val texts = LinkedBlockingQueue<JsonObject>()
        val binaries = LinkedBlockingQueue<ByteArray>()
        val socket =
          client.newWebSocket(
            Request.Builder()
              .url(
                "ws://127.0.0.1:$port${started["socketPath"]!!.jsonPrimitive.content}?secret=${started["secret"]!!.jsonPrimitive.content}",
              )
              .build(),
            object : WebSocketListener() {
              override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(
                  """{"type":"hello","binary":true,"codecs":["jpeg","png"],"ack":true}""",
                )
              }

              override fun onMessage(webSocket: WebSocket, text: String) {
                texts += json(text)
              }

              override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                binaries += bytes.toByteArray()
              }
            },
          )
        try {
          // Wait for lane, then request a frame after hello has taken effect and verify binary
          // framing.
          val deadline = System.currentTimeMillis() + 10_000
          while (System.currentTimeMillis() < deadline) {
            val m = texts.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (m["type"]?.jsonPrimitive?.content == "lane") {
              assertTrue(
                "scroll" in m["commands"]!!.jsonArray.map { it.jsonPrimitive.content },
                "lane lists scroll",
              )
              break
            }
          }
          socket.send("""{"type":"requestFrame"}""")
          val packet = assertNotNull(binaries.poll(5, TimeUnit.SECONDS), "expected binary frame")
          val metaLen = ((packet[0].toInt() and 0xFF) shl 8) or (packet[1].toInt() and 0xFF)
          val meta = json(packet.copyOfRange(2, 2 + metaLen).decodeToString())
          assertEquals("phone", meta["device"]!!.jsonPrimitive.content)
          val payload = packet.copyOfRange(2 + metaLen, packet.size)
          assertTrue(payload.contentEquals(SimulatorFixtures.PNG))
          socket.send("""{"type":"frameAck","seq":${meta["seq"]!!.jsonPrimitive.content}}""")

          // Send a native scroll command over the socket and confirm it reaches the simulator.
          socket.send(
            """{"type":"command","id":11,"cmd":"scroll","x":120,"y":300,"vscroll":-2.5,"hscroll":0}""",
          )
          var gotScrollReply = false
          val replyDeadline = System.currentTimeMillis() + 5_000
          while (System.currentTimeMillis() < replyDeadline) {
            val m = texts.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (
              m["type"]?.jsonPrimitive?.content == "result" &&
                m["id"]?.jsonPrimitive?.content == "11"
            ) {
              assertEquals("true", m["ok"]!!.jsonPrimitive.content)
              gotScrollReply = true
              break
            }
          }
          assertTrue(gotScrollReply, "scroll reply received")
          val sent =
            runtime.commands.last { (it.command["cmd"] as JsonPrimitive).content == "scroll" }
          assertEquals(-2.5, (sent.command["vscroll"] as JsonPrimitive).content.toDouble(), 1e-6)
        } finally {
          socket.cancel()
        }
      }

      test("the socket defaults to muted audio level updates and streams binary PCM once unmuted") {
        val pcmSample = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x01)
        val pcmB64 = java.util.Base64.getEncoder().encodeToString(pcmSample)
        var seq = 1L
        runtime.onAudio = { _, req ->
          val wantPcm = (req["pcm"] as? JsonPrimitive)?.content == "true"
          val sinceSeq = (req["sinceSeq"] as? JsonPrimitive)?.content?.toLongOrNull() ?: -1L
          val cur = ++seq
          kotlinx.serialization.json.buildJsonObject {
            put("playing", JsonPrimitive(true))
            put("level", JsonPrimitive(0.65))
            put("seq", JsonPrimitive(cur))
            put("sampleRate", JsonPrimitive(44_100))
            put("channels", JsonPrimitive(2))
            if (wantPcm && sinceSeq >= 0) {
              put("pcmBase64", JsonPrimitive(pcmB64))
            }
          }
        }
        start()
        registerPair()
        // Viewer page includes the default-muted sound toggle and visual 3-bar level indicator.
        val page =
          client
            .newCall(Request.Builder().url("http://127.0.0.1:$port/simulator/app").build())
            .execute()
        val html = page.body.string()
        assertContains(html, """id="sim-audio"""")
        assertContains(html, """aria-pressed="false"""")
        assertContains(html, """class="eq"""")

        val (_, started) = startSession("phone")
        val texts = LinkedBlockingQueue<JsonObject>()
        val binaries = LinkedBlockingQueue<ByteArray>()
        val socket =
          client.newWebSocket(
            Request.Builder()
              .url(
                "ws://127.0.0.1:$port${started["socketPath"]!!.jsonPrimitive.content}?secret=${started["secret"]!!.jsonPrimitive.content}",
              )
              .build(),
            object : WebSocketListener() {
              override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(
                  """{"type":"hello","binary":true,"codecs":["jpeg","png"],"ack":true,"audio":true}""",
                )
              }

              override fun onMessage(webSocket: WebSocket, text: String) {
                texts += json(text)
              }

              override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                binaries += bytes.toByteArray()
              }
            },
          )
        try {
          // Muted by default: receives lightweight JSON audio level updates with NO PCM payload.
          var gotMutedLevel = false
          val levelDeadline = System.currentTimeMillis() + 5_000
          while (System.currentTimeMillis() < levelDeadline) {
            val m = texts.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (m["type"]?.jsonPrimitive?.content == "audio") {
              assertEquals("true", m["playing"]!!.jsonPrimitive.content)
              assertEquals(0.65, m["level"]!!.jsonPrimitive.content.toDouble(), 1e-6)
              assertFalse("pcmBase64" in m, "muted audio updates carry no PCM")
              gotMutedLevel = true
              break
            }
          }
          assertTrue(gotMutedLevel, "expected visual audio level update while muted")

          // Unmute: server switches to binary audio packets containing raw Int16LE PCM.
          socket.send("""{"type":"audio","enabled":true}""")
          var gotBinaryAudio = false
          val pcmDeadline = System.currentTimeMillis() + 5_000
          while (System.currentTimeMillis() < pcmDeadline) {
            val pkt = binaries.poll(100, TimeUnit.MILLISECONDS) ?: continue
            val metaLen = ((pkt[0].toInt() and 0xFF) shl 8) or (pkt[1].toInt() and 0xFF)
            val meta = json(pkt.copyOfRange(2, 2 + metaLen).decodeToString())
            if (meta["type"]?.jsonPrimitive?.content == "audio") {
              assertEquals("phone", meta["device"]!!.jsonPrimitive.content)
              assertEquals(44_100, meta["sampleRate"]!!.jsonPrimitive.content.toInt())
              assertEquals(2, meta["channels"]!!.jsonPrimitive.content.toInt())
              val payload = pkt.copyOfRange(2 + metaLen, pkt.size)
              assertTrue(payload.contentEquals(pcmSample), "binary audio payload matches PCM")
              gotBinaryAudio = true
              break
            }
          }
          assertTrue(gotBinaryAudio, "expected binary audio packet after unmute")
        } finally {
          socket.cancel()
        }
      }

      test("the socket records viewer commands into a scenario YAML") {
        start()
        registerPair()
        val page =
          client
            .newCall(Request.Builder().url("http://127.0.0.1:$port/simulator/app").build())
            .execute()
        val html = page.body.string()
        assertContains(html, """id="sim-record-scenario"""")

        val (_, started) = startSession("phone")
        val texts = LinkedBlockingQueue<JsonObject>()
        val socket =
          client.newWebSocket(
            Request.Builder()
              .url(
                "ws://127.0.0.1:$port${started["socketPath"]!!.jsonPrimitive.content}?secret=${started["secret"]!!.jsonPrimitive.content}",
              )
              .build(),
            object : WebSocketListener() {
              override fun onMessage(webSocket: WebSocket, text: String) {
                texts += json(text)
              }
            },
          )
        try {
          socket.send("""{"type":"record","action":"start"}""")
          var startedRecord = false
          val startDeadline = System.currentTimeMillis() + 5_000
          while (System.currentTimeMillis() < startDeadline) {
            val m = texts.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (
              m["type"]?.jsonPrimitive?.content == "record" &&
                m["recording"]?.jsonPrimitive?.content == "true"
            ) {
              startedRecord = true
              break
            }
          }
          assertTrue(startedRecord, "expected record started ack")

          socket.send("""{"type":"command","id":1,"cmd":"text","text":"hello"}""")
          socket.send("""{"type":"command","id":2,"cmd":"key","key":"BACK"}""")
          // Wait for command replies so commands have been processed by the recorder.
          var replies = 0
          val cmdDeadline = System.currentTimeMillis() + 5_000
          while (replies < 2 && System.currentTimeMillis() < cmdDeadline) {
            val m = texts.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (m["type"]?.jsonPrimitive?.content == "result") replies++
          }
          assertEquals(2, replies)

          socket.send("""{"type":"record","action":"stop"}""")
          var yaml: String? = null
          val stopDeadline = System.currentTimeMillis() + 5_000
          while (System.currentTimeMillis() < stopDeadline) {
            val m = texts.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (
              m["type"]?.jsonPrimitive?.content == "record" &&
                m["recording"]?.jsonPrimitive?.content == "false"
            ) {
              yaml = m["yaml"]?.jsonPrimitive?.content
              break
            }
          }
          assertTrue(
            yaml != null && "text: hello" in yaml && "back: true" in yaml,
            "got yaml: $yaml",
          )
        } finally {
          socket.cancel()
        }
      }

      test("app handoff enforces app access policy and does not reveal operator-only apps") {
        start()
        registerPair() // default access is operator-only
        val payload =
          """{"kind":"resume","appId":"demo","mode":"phone","devices":[]}""".toByteArray()

        // Signed-in non-operator cannot probe or create handoffs for an operator-only app.
        signedIn = "github:octocat"
        val (operatorOnlyCode, operatorOnlyBody) =
          call("$SIMULATOR_API/apps/demo/handoffs", "POST", payload)
        assertEquals(404, operatorOnlyCode, operatorOnlyBody)
        assertEquals(
          "simulator_app_unknown",
          json(operatorOnlyBody)["code"]?.jsonPrimitive?.content,
        )

        // Operator can create a handoff for an operator-only app.
        val (opCode, opBody) =
          call("$SIMULATOR_API/apps/demo/handoffs", "POST", payload, admin = true)
        assertEquals(201, opCode, opBody)

        // Once the app allows signed-in users, the signed-in user can create a handoff.
        registerPair(config = """{"access":"signed-in"}""")
        val (signedInCode, signedInBody) =
          call("$SIMULATOR_API/apps/demo/handoffs", "POST", payload)
        assertEquals(201, signedInCode, signedInBody)
      }

      test("an agent with the link drives the session but does not own it") {
        start()
        registerPair()
        val started = startSession("phone").second
        awaitLive(started)
        val path = started.text("statusPath")!!
        val owner = mapOf(SIMULATOR_SECRET_HEADER to started.text("secret")!!)
        // Not shared until the person makes a link, and the same link until they stop.
        val (id, token) = share(started)
        assertEquals(started.text("sessionId"), id)
        assertTrue(token != started.text("secret"))
        assertEquals(token, share(started).second)
        val agent = mapOf(SIMULATOR_SECRET_HEADER to token, SIMULATOR_AGENT_NAME_HEADER to "Claude")

        val (code, status) = call(path, headers = agent)
        assertEquals(200, code, status)
        assertFalse(started.text("secret")!! in status, "the secret is never told")
        assertEquals("operator", json(status).text("tier"))
        val tap = """{"cmd":"tap","x":10,"y":20}""".toByteArray()
        assertEquals(200, call("$path/commands", "POST", tap, headers = agent).first)
        assertEquals(200, call("$path/screenshot", headers = agent).first)

        // Ending it, handing it over, sharing it on and answering for the person are the person's.
        assertEquals(403, call(path, "DELETE", headers = agent).first)
        assertEquals(403, call("$path/handoff", "POST", headers = agent).first)
        assertEquals(403, call("$path/agent", "POST", headers = agent).first)
        assertEquals(403, call("$path/agent", "DELETE", headers = agent).first)
        val hosts = """{"cmd":"hosts","allow":["example.com"]}""".toByteArray()
        val (refused, why) = call("$path/commands", "POST", hosts, headers = agent)
        assertEquals(422, refused)
        assertContains(why, "for the person")

        assertEquals(204, call("$path/agent", "DELETE", headers = owner).first)
        assertEquals(404, call(path, headers = agent).first)
        assertEquals(404, call("$path/commands", "POST", tap, headers = agent).first)
        assertEquals(200, call(path, headers = owner).first)
        // Shared again, it is another link.
        assertTrue(token != share(started).second)
        assertEquals(404, call(path, headers = agent).first)
      }

      test("an agent's scenario sees nothing once the person stops sharing") {
        start()
        registerPair()
        val started = startSession("phone").second
        awaitLive(started)
        val token = share(started).second
        val process = runtime.processes.last()
        val stopping = Thread {
          Thread.sleep(500)
          call(
            started.text("statusPath") + "/agent",
            "DELETE",
            headers = mapOf(SIMULATOR_SECRET_HEADER to started.text("secret")!!),
          )
          process.emit(
            SimulatorDevice.PHONE,
            json("""{"event":"http","method":"GET","url":"https://later.example/"}"""),
          )
        }
        stopping.start()
        val (ok, result) =
          scenario(
            JsonObject(started + ("secret" to JsonPrimitive(token))),
            """{"steps": [
             {"snapshot": "before"},
             {"sleep": 1500, "expect": {"events.0": null}},
             {"snapshot": "after"}
           ]}""",
          )
        stopping.join()
        assertEquals(200, ok, "$result")
        assertEquals(setOf("before"), result["snapshots"]!!.jsonObject.keys, "$result")
        assertContains(result.toString(), "stopped sharing")
        assertTrue("later.example" !in result.toString(), "$result")
      }

      test("a person and an agent see each other's input") {
        start()
        registerPair()
        val started = startSession("phone").second
        awaitLive(started)
        val token = share(started).second
        val (page, toPage) = socket(started, started.text("secret")!!)
        val (agent, toAgent) = socket(started, token)
        try {
          toPage.await("the page's lane") { it.text("type") == "lane" }
          toAgent.await("the agent's lane") { it.text("type") == "lane" }
          agent.send("""{"type":"hello","name":"Claude\u0007 "}""")
          toPage.await("the agent's name") {
            it.text("type") == "agents" &&
              it["agents"]!!.jsonArray.map { a -> a.jsonPrimitive.content } == listOf("Claude")
          }

          agent.send("""{"type":"command","id":1,"cmd":"tap","x":100,"y":200}""")
          val seen = toPage.await("the agent's tap") { it.input() != null }
          assertEquals("phone", seen.text("device"))
          assertEquals("agent", seen.input()!!.text("by"))
          assertEquals("Claude", seen.input()!!.text("name"))
          assertEquals("tap", seen.input()!!.text("cmd"))
          assertEquals("100", seen.input()!!.text("x"))

          // A person's touches are told as what they made; what they typed only as its length.
          page.send("""{"type":"command","cmd":"touch","action":"down","x":50,"y":500}""")
          page.send("""{"type":"command","cmd":"touch","action":"move","x":50,"y":300}""")
          page.send("""{"type":"command","cmd":"touch","action":"up","x":50,"y":100}""")
          page.send("""{"type":"command","cmd":"text","text":"hunter2"}""")
          page.send("""{"type":"command","cmd":"uimode"}""")
          page.send("""{"type":"command","cmd":"back"}""")
          val told =
            List(3) { toAgent.await("the person's input") { it.input() != null }.input()!! }
          assertEquals(listOf("swipe", "text", "back"), told.map { it.text("cmd") })
          assertTrue(told.all { it.text("by") == "person" })
          assertEquals("100.0", told[0].text("y2"))
          assertEquals("7", told[1].text("length"))
          assertFalse("hunter2" in told.toString())

          call(
            started.text("statusPath") + "/agent",
            "DELETE",
            headers = mapOf(SIMULATOR_SECRET_HEADER to started.text("secret")!!),
          )
          val ended = toAgent.await("the end") { it.text("type") == "ended" }
          assertEquals("simulator_share_stopped", ended.text("code"))
          toPage.await("nobody here") {
            it.text("type") == "agents" && it["agents"]!!.jsonArray.isEmpty()
          }
        } finally {
          page.cancel()
          agent.cancel()
        }
      }

      test("a view-only link shows the session and nothing it is sent reaches the app") {
        start()
        registerPair()
        signedIn = "github:octocat"
        val started = startSession("phone").second
        awaitLive(started)
        val path = started.text("statusPath")!!
        val token = watchLink(started)
        assertEquals(token, watchLink(started), "the same link until it is stopped")
        val (page, toPage) = socket(started, started.text("secret")!!)
        val (watch, toWatcher) = watcher(started, token)
        try {
          val lane = toWatcher.await("the lane") { it.text("type") == "lane" }
          assertFalse(started.text("secret")!! in lane.toString())
          toWatcher.await("a frame") { it.text("type") == "frame" && it.text("device") == "phone" }
          toPage.await("who is watching") {
            it.text("type") == "watchers" && "octocat" in it["watchers"].toString()
          }

          // Everything the session's own socket would act on.
          val before = runtime.commands.count { it.command.text("cmd") !in READS }
          for (message in
            listOf(
              """{"type":"command","id":1,"cmd":"tap","x":1,"y":2}""",
              """{"type":"command","cmd":"text","text":"hi"}""",
              """{"type":"record","action":"start"}""",
              """{"type":"view","device":"phone","display":1}""",
              """{"type":"wake"}""",
              """{"type":"audio","enabled":true}""",
            )) {
            watch.send(message)
          }
          // The person's own tap comes after them, and is shown where it landed; what they type is
          // not.
          page.send("""{"type":"command","cmd":"text","text":"hunter2"}""")
          page.send("""{"type":"command","cmd":"key","key":"ENTER"}""")
          page.send("""{"type":"command","id":2,"cmd":"tap","x":30,"y":40}""")
          val seen = toWatcher.await("the first input") { it.input() != null }.input()!!
          assertEquals("tap", seen.text("cmd"))
          assertEquals("30", seen.text("x"))
          assertEquals("person", seen.text("by"))
          val after = runtime.commands.filter { it.command.text("cmd") !in READS }.drop(before)
          assertEquals(listOf("text", "key", "tap"), after.map { it.command.text("cmd") })
          assertEquals("30.0", after.last().command.text("x"))

          // The token opens nothing else: not the session's socket, nor any of its routes.
          val holder = mapOf(SIMULATOR_SECRET_HEADER to token)
          val tap = """{"cmd":"tap","x":10,"y":20}""".toByteArray()
          assertEquals(404, call(path, headers = holder).first)
          assertEquals(404, call("$path/commands", "POST", tap, headers = holder).first)
          assertEquals(404, call("$path/screenshot", headers = holder).first)
          assertEquals(404, call("$path/agent", "POST", headers = holder).first)
          assertEquals(404, call("$path/watch", "POST", headers = holder).first)
          assertEquals(404, call(path, "DELETE", headers = holder).first)
          val (other, toOther) = socket(started, token)
          Thread.sleep(200)
          assertTrue(toOther.isEmpty(), "$toOther")
          other.cancel()

          // An agent may not make or stop the link; the person may, and it ends at once.
          val agent = mapOf(SIMULATOR_SECRET_HEADER to share(started).second)
          assertEquals(403, call("$path/watch", "POST", headers = agent).first)
          assertEquals(403, call("$path/watch", "DELETE", headers = agent).first)
          val owner = mapOf(SIMULATOR_SECRET_HEADER to started.text("secret")!!)
          assertEquals(204, call("$path/watch", "DELETE", headers = owner).first)
          val ended = toWatcher.await("the end") { it.text("type") == "ended" }
          assertEquals("simulator_share_stopped", ended.text("code"))
          assertTrue(token != watchLink(started), "another link once shared again")
          val (late, toLate) = watcher(started, token)
          assertEquals("simulator_session_unknown", toLate.await("no") { true }.text("code"))
          late.cancel()
          // Nor does the agent's token, or the session's own secret, open the watchers' socket.
          for (wrong in listOf(agent.values.single(), started.text("secret")!!)) {
            val (socket, told) = watcher(started, wrong)
            assertEquals("simulator_session_unknown", told.await("no") { true }.text("code"))
            socket.cancel()
          }
        } finally {
          page.cancel()
          watch.cancel()
        }
      }

      test("watching takes a sign-in, and does not keep the session going") {
        start()
        registerPair()
        signedIn = "github:octocat"
        val started = startSession("phone").second
        awaitLive(started)
        val token = watchLink(started)
        val session = assertNotNull(simulator!!.sessions.get(started.text("sessionId")!!))
        val (watch, toWatcher) = watcher(started, token)
        toWatcher.await("a frame") { it.text("type") == "frame" }
        assertEquals(0, session.sockets.get())
        assertNotNull(session.detachedSinceMillis)
        simulator!!.sessions.close(session.id)
        assertEquals(
          "simulator_session_ended",
          toWatcher.await("the end") { it.text("type") == "ended" }.text("code"),
        )
        watch.cancel()

        signedIn = null
        // Nobody could open a link here, so none is made.
        val other = startSession("phone").second
        val owner = mapOf(SIMULATOR_SECRET_HEADER to other.text("secret")!!)
        assertEquals(409, call(other.text("statusPath") + "/watch", "POST", headers = owner).first)
        // And one made before is no use to somebody signed out.
        signedIn = "github:octocat"
        val made = watchLink(other)
        signedIn = null
        val (out, toOut) = watcher(other, made)
        assertEquals("simulator_sign_in_required", toOut.await("no") { true }.text("code"))
        out.cancel()
      }

      test("the watch page asks a signed-out visitor to sign in and come back") {
        start(signIn = SimulatorSignIn("/auth/github/start", "/auth/github/logout"))
        val (code, out) = call("/watch")
        assertEquals(200, code)
        assertContains(out, "/auth/github/start?return=%2Fwatch")
        signedIn = "github:octocat"
        assertFalse("/auth/github/start" in call("/watch").second)
      }

      test(
        "a member reads their session's log and so does their agent, but an embed's visitor may not",
      ) {
        start()
        registerPair(
          config =
            """{"access":"signed-in","embed":{"enabled":true,"anonymous":true,"origins":["https://docs.example"]}}""",
        )
        signedIn = "github:octocat"
        val started = startSession("phone", admin = false).second
        awaitLive(started)
        val path = started.text("statusPath")!!
        val dump = """{"cmd":"logcat","op":"dump","tail":10}""".toByteArray()
        val clear = """{"cmd":"logcat","op":"clear"}""".toByteArray()
        for (secret in listOf(started.text("secret")!!, share(started).second)) {
          val headers = mapOf(SIMULATOR_SECRET_HEADER to secret)
          val (code, text) = call("$path/commands", "POST", dump, headers = headers)
          assertEquals(200, code, text)
          assertContains(
            call("$path/commands", "POST", clear, headers = headers).second,
            "operator",
          )
        }

        signedIn = null
        val embed = startSession("phone", admin = false, extra = ""","embed":true""").second
        awaitLive(embed)
        val headers = mapOf(SIMULATOR_SECRET_HEADER to embed.text("secret")!!)
        val (refused, why) =
          call(embed.text("statusPath") + "/commands", "POST", dump, headers = headers)
        assertEquals(422, refused, why)
        val (shareCode, _) = call(embed.text("statusPath") + "/agent", "POST", headers = headers)
        assertEquals(403, shareCode)
      }

      test("the link's page tells an agent how to use it") {
        start()
        val (code, text) = call("/agent")
        assertEquals(200, code)
        assertContains(text, "simulator_attach")
        assertContains(text, "API=\"\$HOST$SIMULATOR_API/sessions/")
      }

      test("adb takes an approval, and neither the operator's token nor a sign-in will do") {
        start()
        registerPair("""{"access":"signed-in","adb":true,"adbUsers":["octocat"]}""")
        assertNotApproved(startAdb(null, admin = true), "the operator")
        assertNotApproved(startAdb("nonsense", admin = true), "the operator, with a guess")
        signedIn = "github:octocat"
        assertNotApproved(startAdb(null), "signed in")
        signedIn = null

        val code = approveAdb()
        val (status, text) = startAdb(code)
        assertEquals(201, status, text)
        val session = simulator!!.sessions.get(json(text)["sessionId"]!!.jsonPrimitive.content)!!
        assertEquals("github:octocat", session.ownerKey)
        assertEquals(SimulatorControlPolicy.Tier.VIEWER, session.tier)
        assertNotApproved(startAdb(code), "used once already")
      }

      test(
        "an adb approval is for who asked, for its app, for two minutes, and spent by a wrong try",
      ) {
        start()
        registerPair(ADB_CONFIG)
        // Another app the same account may use adb with.
        val other = "/admin/simulator/apps/other"
        assertEquals(
          200,
          call("$other/apks/phone", "PUT", SimulatorFixtures.phoneApk(), true).first,
        )
        assertEquals(200, call(other, "PUT", ADB_CONFIG.toByteArray(), true).first)
        val stolen = approveAdb()
        assertNotApproved(startAdb(stolen, verifier = "w".repeat(43)), "another's verifier")
        assertNotApproved(startAdb(stolen), "after a wrong try")
        assertNotApproved(startAdb(approveAdb(), app = "other"), "another app")
        val late = approveAdb()
        adbClock.addAndGet(2 * 60_000L)
        assertNotApproved(startAdb(late), "expired")

        // Taken off the list between the click and the start.
        val removed = approveAdb()
        putConfig("""{"adb":true,"adbUsers":["someone-else"]}""")
        val (status, text) = startAdb(removed)
        assertEquals(403, status, text)
        assertContains(text, "simulator_adb_refused")
        assertTrue(runtime.launches.isEmpty())
      }

      test("only an account the app names is asked to allow adb, and allows it") {
        start()
        registerPair()
        val challenge = SimGithubAuth.challengeOf(adbVerifier)
        val page = "$SIMULATOR_ADB_APPROVAL_PATH?app=demo&port=5000&challenge=$challenge"
        fun refused() {
          assertEquals(403, call(page).first)
          assertEquals(403, call(SIMULATOR_ADB_APPROVAL_PATH, "POST", approval()).first)
        }
        refused() // Off by default.
        putConfig("""{"adb":true}""")
        refused() // On, for nobody.
        putConfig("""{"adbUsers":["octocat"]}""")
        refused() // Named, but off.
        putConfig("""{"adb":true,"adbUsers":["OctoCat"],"maxSessionMinutes":120}""")
        val (ok, text) = call(page)
        assertEquals(200, ok)
        assertContains(text, SimulatorAdbApprovals.checkCode(challenge))
        assertContains(text, "up to 30 minutes")
        approveAdb()
        adbAccount = SimSignedIn("octocat", guest = true)
        refused()
        adbAccount = SimSignedIn("mallory", guest = false)
        refused()

        // Signed out, or not lately: to GitHub and back; a click then is refused.
        adbAccount = null
        val noRedirects = client.newBuilder().followRedirects(false).build()
        noRedirects.newCall(Request.Builder().url(url(page)).build()).execute().use {
          assertEquals(302, it.code)
          val to = it.header("Location")!!
          assertTrue(to.startsWith("/auth/github/start?return=%2Fauth%2Fadb%3Fapp%3Ddemo"), to)
          assertEquals("DENY", it.header("X-Frame-Options"))
        }
        assertEquals(401, call(SIMULATOR_ADB_APPROVAL_PATH, "POST", approval()).first)

        // Nothing but a loopback port and a challenge is taken.
        for (bad in listOf("?app=demo", "?app=demo&port=80&challenge=$challenge")) {
          assertEquals(400, call(SIMULATOR_ADB_APPROVAL_PATH + bad).first)
        }
        assertEquals(
          400,
          call(SIMULATOR_ADB_APPROVAL_PATH, "POST", approval(challenge = "x\"><script>")).first,
        )
      }

      test("a service with no GitHub sign-in has no adb") {
        start(adbSignIn = null)
        registerPair(ADB_CONFIG)
        assertEquals(404, call(SIMULATOR_ADB_APPROVAL_PATH, "POST", approval()).first)
        assertNotApproved(startAdb(null, admin = true), "the operator")
      }

      test("the check code is the one the command line shows") {
        // BrowserCallbackTest has the same pair.
        assertEquals("66D3-4FBA", SimulatorAdbApprovals.checkCode("a".repeat(43)))
      }

      test(
        "an adb session's transport is a socket for who started it, and no agent they share with",
      ) {
        start()
        registerPair(ADB_CONFIG)
        val (code, text) = startAdb(approveAdb())
        assertEquals(201, code, text)
        val started = json(text)
        awaitLive(started)
        val path = started["adbPath"]!!.jsonPrimitive.content
        val secret = started["secret"]!!.jsonPrimitive.content

        val adb = AdbSocket(path, secret)
        val device =
          assertNotNull(runtime.processes.first { it.launch.adb }.adb.poll(10, TimeUnit.SECONDS))
        device.use {
          it.write(java.nio.ByteBuffer.wrap("CNXN".toByteArray()))
          assertEquals("CNXN", adb.received.poll(10, TimeUnit.SECONDS))
          adb.socket.send(okio.ByteString.of(*"OPEN".toByteArray()))
          assertEquals("OPEN", RunnerWire.input(it).readNBytes(4).decodeToString())
        }
        assertEquals("the device closed the connection", adb.closed.poll(10, TimeUnit.SECONDS))

        val statusPath = started["statusPath"]!!.jsonPrimitive.content
        val (_, link) =
          call(
            "$statusPath/agent",
            "POST",
            ByteArray(0),
            headers = mapOf(SIMULATOR_SECRET_HEADER to secret),
          )
        val token = json(link)["path"]!!.jsonPrimitive.content.substringAfter('.')
        assertEquals("no such session", AdbSocket(path, token).closed.poll(10, TimeUnit.SECONDS))

        // A session not started for adb has no transport, whoever asks.
        val (_, plain) = startSession("phone")
        assertTrue("adbPath" !in plain || plain["adbPath"].toString() == "null", "$plain")
        awaitLive(plain)
        val plainPath = plain["statusPath"]!!.jsonPrimitive.content + "/adb"
        assertEquals(
          "this session is not an adb device",
          AdbSocket(plainPath, plain["secret"]!!.jsonPrimitive.content)
            .closed
            .poll(10, TimeUnit.SECONDS),
        )
      }
    }
}

private class ServeSimulatorRoutesFixture {
  val dir: Path = createTempDirectory()

  /** The GitHub account the browser lately signed in as, for adb. */
  var adbAccount: SimSignedIn? = SimSignedIn("octocat", guest = false)

  val adbClock = java.util.concurrent.atomic.AtomicLong(1_000)

  val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

  val runtime = FakeSimulatorRuntime()

  var server: EmbeddedServer<*, *>? = null

  var simulator: ServeSimulator? = null

  var port = 0

  var signedIn: String? = null

  /** acme/app's releases: each tag's `app-{tag}.apk`, a phone app whose package names the tag. */
  val releaseTags = mutableListOf<String>()

  val releaseHost =
    object : SimulatorReleaseHost {
      override fun releases(repository: String) =
        if (repository != "acme/app") throw java.io.IOException("GitHub answered 404")
        else
          releaseTags.mapIndexed { i, tag ->
            SimulatorRelease(
              tag,
              publishedAtEpochMillis = 1_000L * (i + 1),
              prerelease = false,
              assets = listOf(SimulatorRelease.Asset("app-$tag.apk", 1, null)),
            )
          }

      override fun download(
        repository: String,
        tag: String,
        asset: String,
        maxBytes: Long,
        target: java.io.File,
      ) = target.writeBytes(SimulatorFixtures.phoneApk("com.example.r" + tag.filter(Char::isDigit)))
    }

  fun tearDown() {
    simulator?.close()
    server?.stop(100, 500)
  }

  fun start(
    enabled: Boolean = true,
    maxSessions: Int = 4,
    maxQueued: Int = 8,
    signIn: SimulatorSignIn? = null,
    adbSignIn: SimulatorAdbSignIn? = SimulatorAdbSignIn({ adbAccount }, "/auth/github/start"),
    maxApkBytes: Long = SimulatorAppRegistry.MAX_APK_BYTES,
    kept: SimulatorKeptData? = null,
    account: (() -> SimSignedIn?)? = null,
  ) {
    val registry = SimulatorAppRegistry(File(dir.toFile(), "apps"), onLog = {})
    val sim =
      ServeSimulator(
        registry = registry,
        sessions =
          SimulatorSessions(
            registry,
            runtime,
            capacity =
              SimulatorSessions.Capacity(
                maxSessions = maxSessions,
                memoryBudgetMb = 100_000,
                maxConcurrentBoots = 4,
                maxQueued = maxQueued,
                maxPerOwner = 8,
              ),
            frameIntervalMillis = 20,
            onLog = {},
            kept = kept,
          ),
        embedTokens = SimulatorEmbedTokens("k".repeat(32).toByteArray()),
        releases = SimulatorReleaseSync(registry, releaseHost, onLog = {}),
        startupShots = SimulatorStartupShots(File(dir.toFile(), "shots"), onLog = {}),
        maxApkBytes = maxApkBytes,
        adbApprovals = SimulatorAdbApprovals(clock = adbClock::get),
      )
    simulator = sim
    val engine =
      embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        install(WebSockets)
        routing {
          installSimulatorRoutes(
            sim,
            isOperator = { it.request.headers[SIMULATOR_ADMIN_HEADER] == TOKEN },
            signedInActor = { signedIn },
            enabled = enabled,
            signIn = signIn,
            adbSignIn = adbSignIn,
            signedInAccount = {
              account?.invoke() ?: signedIn?.let { SimSignedIn(it.substringAfter(':')) }
            },
          )
        }
      }
    engine.start(wait = false)
    server = engine
    port = runBlocking { engine.engine.resolvedConnectors().first().port }
  }

  fun url(path: String) = "http://127.0.0.1:$port$path"

  fun call(
    path: String,
    method: String = "GET",
    body: ByteArray? = null,
    admin: Boolean = false,
    headers: Map<String, String> = emptyMap(),
  ): Pair<Int, String> {
    val builder = Request.Builder().url(url(path))
    if (admin) builder.header(SIMULATOR_ADMIN_HEADER, TOKEN)
    headers.forEach { (k, v) -> builder.header(k, v) }
    val requestBody = body?.toRequestBody("application/octet-stream".toMediaType())
    builder.method(
      method,
      requestBody ?: if (method in setOf("POST", "PUT")) ByteArray(0).toRequestBody() else null,
    )
    client.newCall(builder.build()).execute().use {
      return it.code to it.body.string()
    }
  }

  fun response(path: String): Response =
    client.newCall(Request.Builder().url(url(path)).build()).execute()

  fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

  fun putConfig(config: String) =
    assertEquals(
      200,
      call("/admin/simulator/apps/demo", "PUT", config.toByteArray(), admin = true).first,
    )

  fun registerPair(config: String? = null) {
    assertEquals(
      200,
      call(
          "/admin/simulator/apps/demo/apks/phone",
          "PUT",
          SimulatorFixtures.phoneApk(),
          admin = true,
        )
        .first,
    )
    assertEquals(
      200,
      call(
          "/admin/simulator/apps/demo/apks/watch",
          "PUT",
          SimulatorFixtures.watchApk(),
          admin = true,
        )
        .first,
    )
    if (config != null) {
      val (code, text) =
        call("/admin/simulator/apps/demo", "PUT", config.toByteArray(), admin = true)
      assertEquals(200, code, text)
    }
  }

  fun startSession(
    mode: String,
    admin: Boolean = true,
    extra: String = "",
  ): Pair<Int, JsonObject> {
    val (code, text) =
      call(
        "$SIMULATOR_API/apps/demo/sessions",
        "POST",
        """{"mode":"$mode"$extra}""".toByteArray(),
        admin = admin,
      )
    return code to json(text)
  }

  fun awaitLive(started: JsonObject): JsonObject {
    val path =
      started["statusPath"]!!.jsonPrimitive.content +
        "?secret=" +
        started["secret"]!!.jsonPrimitive.content
    repeat(200) {
      val status = json(call(path).second)
      if (status["stage"]?.jsonPrimitive?.content == "live") return status
      Thread.sleep(25)
    }
    error("never live")
  }

  fun command(started: JsonObject, body: String): Pair<Int, JsonObject> {
    val (code, text) =
      call(
        started["commandPath"]!!.jsonPrimitive.content,
        "POST",
        body.toByteArray(),
        headers = mapOf(SIMULATOR_SECRET_HEADER to started["secret"]!!.jsonPrimitive.content),
      )
    return code to json(text)
  }

  fun stagedApks(): List<String> =
    File(dir.toFile(), "apps/.staging").listFiles().orEmpty().map { it.name }

  fun scenario(started: JsonObject, body: String): Pair<Int, JsonObject> {
    val (code, text) =
      call(
        started["commandPath"]!!.jsonPrimitive.content.replace("/commands", "/scenario"),
        "POST",
        body.toByteArray(),
        headers = mapOf(SIMULATOR_SECRET_HEADER to started["secret"]!!.jsonPrimitive.content),
      )
    return code to json(text)
  }

  /** A socket to [started]'s session, by its secret or an agent's token, and what it is sent. */
  fun socket(
    started: JsonObject,
    secret: String,
  ): Pair<WebSocket, LinkedBlockingQueue<JsonObject>> {
    val messages = LinkedBlockingQueue<JsonObject>()
    val path = started["socketPath"]!!.jsonPrimitive.content
    val socket =
      client.newWebSocket(
        Request.Builder().url("ws://127.0.0.1:$port$path?secret=$secret").build(),
        object : WebSocketListener() {
          override fun onMessage(webSocket: WebSocket, text: String) {
            messages += json(text)
          }
        },
      )
    return socket to messages
  }

  fun LinkedBlockingQueue<JsonObject>.await(
    what: String,
    matches: (JsonObject) -> Boolean,
  ): JsonObject {
    val until = System.currentTimeMillis() + 10_000
    while (System.currentTimeMillis() < until) {
      poll(100, TimeUnit.MILLISECONDS)?.takeIf(matches)?.let {
        return it
      }
    }
    error("never saw $what")
  }

  fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.content

  fun JsonObject.input() = (this["event"] as? JsonObject)?.takeIf { it.text("event") == "input" }

  /** The person's link for an agent: its session's id and token. */
  fun share(started: JsonObject): Pair<String, String> {
    val (code, text) =
      call(
        started.text("statusPath") + "/agent",
        "POST",
        headers = mapOf(SIMULATOR_SECRET_HEADER to started.text("secret")!!),
      )
    assertEquals(200, code, text)
    val (id, token) = json(text).text("path")!!.removePrefix("/agent#").split('.')
    return id to token
  }

  /** The person's view-only link: its token. */
  fun watchLink(started: JsonObject): String {
    val (code, text) =
      call(
        started.text("statusPath") + "/watch",
        "POST",
        headers = mapOf(SIMULATOR_SECRET_HEADER to started.text("secret")!!),
      )
    assertEquals(200, code, text)
    val (id, token) = json(text).text("path")!!.removePrefix("/watch#").split('.')
    assertEquals(started.text("sessionId"), id)
    return token
  }

  /** A watcher's socket and what it is sent, a frame as its header. */
  fun watcher(
    started: JsonObject,
    token: String,
  ): Pair<WebSocket, LinkedBlockingQueue<JsonObject>> {
    val messages = LinkedBlockingQueue<JsonObject>()
    val path = started.text("statusPath")
    val socket =
      client.newWebSocket(
        Request.Builder().url("ws://127.0.0.1:$port$path/watch/ws?token=$token").build(),
        object : WebSocketListener() {
          override fun onMessage(webSocket: WebSocket, text: String) {
            messages += json(text)
          }

          override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            val length = bytes.asByteBuffer().short.toInt()
            messages +=
              JsonObject(
                json(bytes.substring(2, 2 + length).utf8()) + ("type" to JsonPrimitive("frame")),
              )
          }
        },
      )
    return socket to messages
  }

  /** Opens a session's adb socket: what it is sent, and why it closed. */
  inner class AdbSocket(path: String, secret: String) {
    val received = LinkedBlockingQueue<String>()
    val closed = LinkedBlockingQueue<String>()
    val socket: WebSocket =
      client.newWebSocket(
        Request.Builder()
          .url("ws://127.0.0.1:$port$path")
          .header(SIMULATOR_SECRET_HEADER, secret)
          .build(),
        object : WebSocketListener() {
          override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            received += bytes.utf8()
          }

          override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            closed += reason
          }
        },
      )
  }

  val adbVerifier = "v".repeat(43)

  fun approval(
    app: String = "demo",
    port: Int = 5000,
    challenge: String = SimGithubAuth.challengeOf(adbVerifier),
  ) = """{"app":"$app","port":$port,"challenge":"$challenge"}""".toByteArray()

  /** Allows one adb session in the browser: the code its command line gets. */
  fun approveAdb(app: String = "demo"): String {
    val (status, text) = call(SIMULATOR_ADB_APPROVAL_PATH, "POST", approval(app))
    assertEquals(200, status, text)
    val callback = json(text)["callback"]!!.jsonPrimitive.content
    assertTrue(callback.startsWith("http://127.0.0.1:5000/callback?code="), callback)
    return callback.substringAfter("code=")
  }

  fun startAdb(
    code: String?,
    verifier: String = adbVerifier,
    app: String = "demo",
    admin: Boolean = false,
  ): Pair<Int, String> {
    val approval =
      code?.let { ""","adbApproval":{"code":"$it","verifier":"$verifier"}""" }.orEmpty()
    return call(
      "$SIMULATOR_API/apps/$app/sessions",
      "POST",
      """{"mode":"phone","adb":true$approval}""".toByteArray(),
      admin = admin,
    )
  }

  fun assertNotApproved(answer: Pair<Int, String>, why: String) {
    assertEquals(403, answer.first, why)
    assertContains(answer.second, "simulator_adb_approval_required")
  }
}

private const val TOKEN = "operator-token"

/** What the service itself asks the simulator to show a session. */
private val READS = setOf("screenshot", "audio", "info", "display")

private const val ADB_CONFIG = """{"adb":true,"adbUsers":["octocat"]}"""

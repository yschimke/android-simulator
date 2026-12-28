package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The service's configuration fails closed: what it was not told, it does not do. */
val SimulatorServiceConfigTest by testSuite {
  testFixture { SimulatorServiceConfigFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("the defaults are a jailed simulator with no network and no sign-in") {
        val c = config("SIM_ADMIN_TOKEN" to token)
        assertTrue(c.sandboxed)
        assertNull(c.allowHosts, "no network at all")
        assertNull(c.github, "only the operator, and embeds")
        assertEquals(8080, c.port)
        assertEquals(dir.toFile(), c.stateDir)
        assertTrue(token !in c.toString(), "the token is never printed")
      }

      test("app data is kept two weeks unless told otherwise, and not at all for 0 days") {
        fun kept(vararg env: Pair<String, String>) =
          config("SIM_ADMIN_TOKEN" to token, *env).keptData
        assertEquals(14, kept()?.days)
        val told = kept("SIM_KEEP_DATA_DAYS" to "3", "SIM_KEEP_DATA_MB" to "5")
        assertEquals(3 to 5L * 1024 * 1024, told?.let { it.days to it.maxBytes })
        assertNull(kept("SIM_KEEP_DATA_DAYS" to "0"))
        assertTrue(
          "SIM_KEEP_DATA_DAYS" in refused("SIM_ADMIN_TOKEN" to token, "SIM_KEEP_DATA_DAYS" to "-1"),
        )
      }

      test("no admin token, or a short one, is refused") {
        assertTrue("SIM_ADMIN_TOKEN" in refused())
        assertTrue("at least" in refused("SIM_ADMIN_TOKEN" to "short"))
      }

      test("the admin token may come from a file, out of the environment") {
        val file = File(dir.toFile(), "admin").apply { writeText("$token\n") }
        assertEquals(token, config("SIM_ADMIN_TOKEN_FILE" to file.path).adminToken)
      }

      test("a sign-in token is long, not the admin's, and instead of GitHub") {
        val signIn = "s".repeat(SimulatorServiceConfig.MIN_ADMIN_TOKEN_CHARS)
        val c = config("SIM_ADMIN_TOKEN" to token, "SIM_SIGN_IN_TOKEN" to signIn)
        assertEquals(signIn, c.signInToken)
        assertTrue(signIn !in c.toString(), "the token is never printed")
        assertTrue(
          "at least" in refused("SIM_ADMIN_TOKEN" to token, "SIM_SIGN_IN_TOKEN" to "short"),
        )
        assertTrue(
          "must not be" in refused("SIM_ADMIN_TOKEN" to token, "SIM_SIGN_IN_TOKEN" to token),
        )
        assertTrue(
          "SIM_GITHUB_CLIENT_ID" in
            refused(
              "SIM_ADMIN_TOKEN" to token,
              "SIM_SIGN_IN_TOKEN" to signIn,
              "SIM_GITHUB_CLIENT_ID" to "id",
              "SIM_GITHUB_CLIENT_SECRET" to "secret",
              "SIM_GITHUB_COOKIE_SECRET" to "c".repeat(32),
              "SIM_GITHUB_ALLOWED_USERS" to "octocat",
              "SIM_PUBLIC_URL" to "https://sim.example",
            ),
        )
      }

      test("running apps unsandboxed takes saying so twice") {
        assertTrue(
          "SIM_ALLOW_UNSANDBOXED" in refused("SIM_ADMIN_TOKEN" to token, "SIM_SANDBOX" to "none"),
        )
        val c =
          config(
            "SIM_ADMIN_TOKEN" to token,
            "SIM_SANDBOX" to "none",
            "SIM_ALLOW_UNSANDBOXED" to "1",
          )
        assertTrue(!c.sandboxed)
        refused("SIM_ADMIN_TOKEN" to token, "SIM_SANDBOX" to "unshare")
      }

      test("host natives are an operator's directory, named absolutely") {
        assertNull(config("SIM_ADMIN_TOKEN" to token).hostNativesDir)
        assertEquals(
          File("/opt/host-natives"),
          config("SIM_ADMIN_TOKEN" to token, "SIM_HOST_NATIVES_DIR" to "/opt/host-natives")
            .hostNativesDir,
        )
        assertTrue(
          "absolute" in
            refused("SIM_ADMIN_TOKEN" to token, "SIM_HOST_NATIVES_DIR" to "host-natives"),
        )
      }

      test("a phone and a watch JVM are kept prepared unless told otherwise") {
        assertEquals(mapOf("phone" to 1, "watch" to 1), config("SIM_ADMIN_TOKEN" to token).pool)
        assertEquals(emptyMap(), config("SIM_ADMIN_TOKEN" to token, "SIM_POOL" to "none").pool)
        assertEquals(
          mapOf("phone" to 2, "watch" to 1),
          config("SIM_ADMIN_TOKEN" to token, "SIM_POOL" to "phone:2, watch").pool,
        )
        assertEquals(
          mapOf("watch" to 1),
          config("SIM_ADMIN_TOKEN" to token, "SIM_POOL" to "phone:0,watch:1").pool,
        )
        assertTrue("names devices" in refused("SIM_ADMIN_TOKEN" to token, "SIM_POOL" to "tablet"))
        assertTrue("0..8" in refused("SIM_ADMIN_TOKEN" to token, "SIM_POOL" to "phone:99"))
      }

      test("the DWF runtime is an operator's file, named absolutely") {
        assertNull(config("SIM_ADMIN_TOKEN" to token).dwfRuntimeApk)
        val apk = File(dir.toFile(), "DeclarativeWatchFaceRuntime.apk").apply { writeText("apk") }
        assertEquals(
          apk,
          config("SIM_ADMIN_TOKEN" to token, "SIM_DWF_RUNTIME_APK" to apk.path).dwfRuntimeApk,
        )
        assertTrue(
          "absolute" in refused("SIM_ADMIN_TOKEN" to token, "SIM_DWF_RUNTIME_APK" to "runtime.apk"),
        )
        assertTrue(
          "no file" in
            refused("SIM_ADMIN_TOKEN" to token, "SIM_DWF_RUNTIME_APK" to "${dir}/missing.apk"),
        )
      }

      test("apksim's Android CLI is an absolute directory") {
        assertNull(config("SIM_ADMIN_TOKEN" to token).apksimHome)
        assertEquals(
          File("/opt/android-cli"),
          config("SIM_ADMIN_TOKEN" to token, "SIM_APKSIM_HOME" to "/opt/android-cli").apksimHome,
        )
        assertTrue(
          "absolute" in refused("SIM_ADMIN_TOKEN" to token, "SIM_APKSIM_HOME" to "android-cli"),
        )
      }

      test("aglose's apksim is an absolute directory") {
        assertNull(config("SIM_ADMIN_TOKEN" to token).agloseApksim)
        assertEquals(
          File("/opt/apksim"),
          config("SIM_ADMIN_TOKEN" to token, "SIM_AGLOSE_APKSIM" to "/opt/apksim").agloseApksim,
        )
        assertTrue(
          "absolute" in refused("SIM_ADMIN_TOKEN" to token, "SIM_AGLOSE_APKSIM" to "apksim"),
        )
      }

      test("the default backend is one it knows, and none unless set") {
        assertEquals(null, config("SIM_ADMIN_TOKEN" to token).defaultBackend)
        assertEquals(
          "aglose",
          config("SIM_ADMIN_TOKEN" to token, "SIM_DEFAULT_BACKEND" to "aglose").defaultBackend,
        )
        assertTrue(
          "one of" in refused("SIM_ADMIN_TOKEN" to token, "SIM_DEFAULT_BACKEND" to "other"),
        )
      }

      test("a proxy network names its hosts, never every host") {
        assertTrue(
          "SIM_ALLOW_HOSTS" in refused("SIM_ADMIN_TOKEN" to token, "SIM_NETWORK" to "proxy"),
        )
        assertEquals(
          setOf("api.example.com", "cdn.example.com"),
          config(
              "SIM_ADMIN_TOKEN" to token,
              "SIM_NETWORK" to "proxy",
              "SIM_ALLOW_HOSTS" to "API.example.com, cdn.example.com",
            )
            .allowHosts,
        )
        refused(
          "SIM_ADMIN_TOKEN" to token,
          "SIM_NETWORK" to "proxy",
          "SIM_ALLOW_HOSTS" to "http://x.example.com/",
        )
        refused("SIM_ADMIN_TOKEN" to token, "SIM_ALLOW_HOSTS" to "api.example.com")
      }

      test("sign-in needs its own secrets and its public URL") {
        assertTrue(
          "SIM_GITHUB_COOKIE_SECRET" in
            refused(
              "SIM_ADMIN_TOKEN" to token,
              "SIM_GITHUB_CLIENT_ID" to "id",
              "SIM_GITHUB_CLIENT_SECRET" to "secret",
            ),
        )
        assertTrue(
          "SIM_PUBLIC_URL" in
            refused(
              "SIM_ADMIN_TOKEN" to token,
              "SIM_GITHUB_CLIENT_ID" to "id",
              "SIM_GITHUB_CLIENT_SECRET" to "secret",
              "SIM_GITHUB_COOKIE_SECRET" to "c".repeat(40),
            ),
        )
        val github =
          config(
              "SIM_ADMIN_TOKEN" to token,
              "SIM_GITHUB_CLIENT_ID" to "id",
              "SIM_GITHUB_CLIENT_SECRET" to "secret",
              "SIM_GITHUB_COOKIE_SECRET" to "c".repeat(40),
              "SIM_GITHUB_ALLOWED_USERS" to "yschimke",
              "SIM_PUBLIC_URL" to "https://sim.coo.ee",
            )
            .github!!
        assertEquals("https://sim.coo.ee", github.publicUrl)
        assertEquals(setOf("yschimke"), github.allowedUsers)
      }

      test("sign-in admits by a list or by repository access, never everyone") {
        assertTrue("every GitHub account" in refused(*signIn))
        assertEquals(
          setOf("acme"),
          config(*signIn, "SIM_GITHUB_ALLOWED_ORGS" to "acme").github!!.allowedOrgs,
        )
        val repo = "SIM_GITHUB_REPOSITORY" to "yschimke/android-simulator"
        val byRepo = config(*signIn, repo, "SIM_GITHUB_ACCESS" to "repository").github!!
        assertEquals("yschimke/android-simulator", byRepo.repository)
        assertTrue(byRepo.allowedUsers.isEmpty())
        // As deployed: the repository always named, consulted only in `repository` mode.
        val byList = config(*signIn, repo, "SIM_GITHUB_ALLOWED_USERS" to "yschimke").github!!
        assertEquals(null, byList.repository)
        assertTrue("every GitHub account" in refused(*signIn, repo))
        assertTrue("SIM_GITHUB_REPOSITORY" in refused(*signIn, "SIM_GITHUB_ACCESS" to "repository"))
        assertTrue("allowlist or repository" in refused(*signIn, "SIM_GITHUB_ACCESS" to "anyone"))
        assertTrue(
          "owner/name" in
            refused(*signIn, "SIM_GITHUB_ACCESS" to "repository", "SIM_GITHUB_REPOSITORY" to "no"),
        )
      }

      test("guests are off unless switched on, with sign-in, and their limits are bounded") {
        val signIn =
          arrayOf(
            "SIM_ADMIN_TOKEN" to token,
            "SIM_GITHUB_CLIENT_ID" to "id",
            "SIM_GITHUB_CLIENT_SECRET" to "secret",
            "SIM_GITHUB_COOKIE_SECRET" to "c".repeat(40),
            "SIM_PUBLIC_URL" to "https://sim.coo.ee",
            "SIM_GITHUB_ACCESS" to "repository",
            "SIM_GITHUB_REPOSITORY" to "yschimke/compose-ai-tools",
          )
        assertNull(config(*signIn).guests)
        assertNull(config(*signIn, "SIM_GUESTS" to "off").guests)
        assertEquals(SimulatorGuestPolicy(), config(*signIn, "SIM_GUESTS" to "on").guests)
        val tuned =
          config(
              *signIn,
              "SIM_GUESTS" to "on",
              "SIM_GUEST_MAX_USERS" to "2",
              "SIM_GUEST_SESSION_MINUTES" to "10",
              "SIM_GUEST_STARTS_PER_HOUR" to "4",
              "SIM_GUEST_MIN_ACCOUNT_DAYS" to "0",
            )
            .guests
        assertEquals(SimulatorGuestPolicy(2, 10, 4, 0), tuned)
        assertTrue("on or off" in refused(*signIn, "SIM_GUESTS" to "yes"))
        assertTrue(
          "SIM_GUEST_MAX_USERS" in
            refused(*signIn, "SIM_GUESTS" to "on", "SIM_GUEST_MAX_USERS" to "0"),
        )
        assertTrue("sign-in" in refused("SIM_ADMIN_TOKEN" to token, "SIM_GUESTS" to "on"))
      }

      test("default location is read from SIM_LOCATION when set") {
        assertNull(config("SIM_ADMIN_TOKEN" to token).defaultLocation)
        assertNull(config("SIM_ADMIN_TOKEN" to token, "SIM_LOCATION" to "   ").defaultLocation)
        assertEquals(
          "London",
          config("SIM_ADMIN_TOKEN" to token, "SIM_LOCATION" to " London ").defaultLocation,
        )
      }

      test("the shared on-device model is a server's address, or none") {
        assertNull(config("SIM_ADMIN_TOKEN" to token).genAiUrl)
        assertEquals(
          "http://nano:8080/v1",
          config("SIM_ADMIN_TOKEN" to token, "SIM_GENAI_URL" to "http://nano:8080/v1").genAiUrl,
        )
        assertTrue(
          "SIM_GENAI_URL" in refused("SIM_ADMIN_TOKEN" to token, "SIM_GENAI_URL" to "file:///etc"),
        )
      }
    }
}

private class SimulatorServiceConfigFixture {
  val dir: Path = createTempDirectory()

  val token = "t".repeat(SimulatorServiceConfig.MIN_ADMIN_TOKEN_CHARS)

  fun config(vararg env: Pair<String, String>) =
    SimulatorServiceConfig.fromEnv(mapOf(*env), defaultStateDir = { dir.toFile() })

  fun refused(vararg env: Pair<String, String>): String =
    assertFailsWith<IllegalArgumentException> { config(*env) }.message!!

  val signIn =
    arrayOf(
      "SIM_ADMIN_TOKEN" to token,
      "SIM_GITHUB_CLIENT_ID" to "id",
      "SIM_GITHUB_CLIENT_SECRET" to "secret",
      "SIM_GITHUB_COOKIE_SECRET" to "c".repeat(40),
      "SIM_PUBLIC_URL" to "https://sim.coo.ee",
    )
}

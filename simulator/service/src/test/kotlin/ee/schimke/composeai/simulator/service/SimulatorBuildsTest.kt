package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

val SimulatorBuildsTest by testSuite {
  testFixture { SimulatorBuildsFixture() } closeWith
    {
      dir.deleteRecursively()
    } asContextForEach
    {
      test("oidc verifier accepts valid reusable workflow jwt and rejects replay") {
        var now = 1_700_000_000_000L
        val verifier =
          GithubOidcVerifier(
            expectedAudience = "https://sim.coo.ee",
            jwksFetcher = { jwksJson("kid-1", keyPair.public as RSAPublicKey) },
            clock = { now },
          )
        val jwt =
          signJwt(
            kid = "kid-1",
            nowSec = now / 1000L,
            claims = {
              put("jti", "unique-jti-1")
              put("repository", "yschimke/homeassistant-remotecompose")
              put("repository_id", "1216284989")
              put("repository_owner_id", "231923")
              put("actor", "yschimke")
              put("event_name", "issue_comment")
              put(
                "workflow_ref",
                "yschimke/homeassistant-remotecompose/.github/workflows/sim-publish.yml@refs/heads/main",
              )
              put(
                "job_workflow_ref",
                "yschimke/android-simulator/.github/workflows/sim-publish.yml@refs/tags/v0.14.0",
              )
              put("environment", "sim-publish")
              put("runner_environment", "github-hosted")
              put("run_attempt", "1")
              put("run_id", "99999")
            },
          )

        val ok = verifier.verify(jwt, projectConfig, "yschimke/homeassistant-remotecompose")
        assertIs<GithubOidcVerifier.Result.Ok>(ok)
        assertEquals("yschimke", ok.claims.actor)
        assertEquals(
          "https://github.com/yschimke/homeassistant-remotecompose/actions/runs/99999",
          ok.claims.runUrl,
        )

        // Replaying the same jti is refused.
        val replay = verifier.verify(jwt, projectConfig, "yschimke/homeassistant-remotecompose")
        assertIs<GithubOidcVerifier.Result.Rejected>(replay)
        assertTrue(replay.reason.contains("jti"))
      }

      test("oidc verifier rejects pull_request event, re-runs, wrong env, and wrong workflow") {
        val now = 1_700_000_000_000L
        val verifier =
          GithubOidcVerifier(
            expectedAudience = "https://sim.coo.ee",
            jwksFetcher = { jwksJson("kid-1", keyPair.public as RSAPublicKey) },
            clock = { now },
          )

        fun checkRejected(expectedFragment: String, overrides: Map<String, String>) {
          val base =
            mutableMapOf(
              "jti" to "jti-${overrides.hashCode()}",
              "repository" to "yschimke/cadence",
              "repository_id" to "1216284989",
              "repository_owner_id" to "231923",
              "actor" to "yschimke",
              "event_name" to "workflow_dispatch",
              "workflow_ref" to
                "yschimke/cadence/.github/workflows/sim-publish.yml@refs/heads/main",
              "job_workflow_ref" to
                "yschimke/android-simulator/.github/workflows/sim-publish.yml@refs/tags/v0.14.0",
              "environment" to "sim-publish",
              "runner_environment" to "github-hosted",
              "run_attempt" to "1",
            )
          base.putAll(overrides)
          val jwt = signJwt("kid-1", now / 1000L) { base.forEach { (k, v) -> put(k, v) } }
          val result = verifier.verify(jwt, projectConfig, "yschimke/cadence")
          assertIs<GithubOidcVerifier.Result.Rejected>(result)
          assertTrue(
            result.reason.contains(expectedFragment, ignoreCase = true),
            "expected '$expectedFragment' in '${result.reason}'",
          )
        }

        checkRejected("event_name", mapOf("event_name" to "pull_request"))
        checkRejected("run_attempt", mapOf("run_attempt" to "2"))
        checkRejected("runner_environment", mapOf("runner_environment" to "self-hosted"))
        checkRejected("environment", mapOf("environment" to "other-env"))
        checkRejected(
          "workflow_ref",
          mapOf(
            "workflow_ref" to
              "yschimke/cadence/.github/workflows/sim-publish.yml@refs/pull/1/merge",
          ),
        )
        checkRejected(
          "job_workflow_ref",
          mapOf(
            "job_workflow_ref" to "evil/repo/.github/workflows/sim-publish.yml@refs/heads/main",
          ),
        )
        checkRejected(
          "workflow_ref",
          mapOf(
            "workflow_ref" to "yschimke/cadence/.github/workflows/Sim-Publish.yml@refs/heads/main",
          ),
        )
        checkRejected(
          "workflow_ref",
          mapOf(
            "workflow_ref" to "yschimke/cadence/.github/workflows/sim-publish.yml@refs/heads/Main",
          ),
        )
      }

      test("oidc verifier matches repository owner and name case-insensitively in workflow_ref") {
        val now = 1_700_000_000_000L
        val verifier =
          GithubOidcVerifier(
            expectedAudience = "https://sim.coo.ee",
            jwksFetcher = { jwksJson("kid-1", keyPair.public as RSAPublicKey) },
            clock = { now },
          )
        val reusableJwt =
          signJwt(
            kid = "kid-1",
            nowSec = now / 1000L,
            claims = {
              put("jti", "unique-jti-mixed-case-1")
              put("repository", "Yschimke/Confetti")
              put("repository_id", "1216284989")
              put("repository_owner_id", "231923")
              put("actor", "yschimke")
              put("event_name", "issue_comment")
              put(
                "workflow_ref",
                "Yschimke/Confetti/.github/workflows/sim-publish.yml@refs/heads/main",
              )
              put(
                "job_workflow_ref",
                "yschimke/android-simulator/.github/workflows/sim-publish.yml@refs/tags/v0.14.0",
              )
              put("environment", "sim-publish")
              put("runner_environment", "github-hosted")
              put("run_attempt", "1")
            },
          )
        assertIs<GithubOidcVerifier.Result.Ok>(
          verifier.verify(reusableJwt, projectConfig, "yschimke/confetti"),
        )

        // Own-workflow publish also matches mixed-case owner/repo in job_workflow_ref.
        val ownWorkflowJwt =
          signJwt(
            kid = "kid-1",
            nowSec = now / 1000L,
            claims = {
              put("jti", "unique-jti-mixed-case-2")
              put("repository", "Yschimke/Confetti")
              put("repository_id", "1216284989")
              put("repository_owner_id", "231923")
              put("actor", "yschimke")
              put("event_name", "workflow_dispatch")
              put(
                "workflow_ref",
                "Yschimke/Confetti/.github/workflows/sim-publish.yml@refs/heads/main",
              )
              put(
                "job_workflow_ref",
                "Yschimke/Confetti/.github/workflows/sim-publish.yml@refs/heads/main",
              )
              put("environment", "sim-publish")
              put("runner_environment", "github-hosted")
              put("run_attempt", "1")
            },
          )
        assertIs<GithubOidcVerifier.Result.Ok>(
          verifier.verify(ownWorkflowJwt, projectConfig, "yschimke/confetti"),
        )
      }

      test("end-to-end pr build publishing, viewing, session start, and webhook expiry") {
        testApplication {
          var now = 1_700_000_000_000L
          val adminToken = "a".repeat(40)
          val webhookSecret = "webhook-secret-value"
          val fakeGithub =
            object : SimulatorGithubClient {
              val perms =
                mutableMapOf(
                  "yschimke" to RepoPermission.ADMIN,
                  "reviewer" to RepoPermission.WRITE,
                  "outsider" to RepoPermission.NONE,
                )
              var prState = "open"
              var prHead = headSha
              var prFork = false

              override fun repositoryPermission(
                owner: String,
                repo: String,
                login: String,
              ): RepoPermission? = perms[login]

              override fun pullRequest(owner: String, repo: String, number: Int): PullRequestInfo =
                PullRequestInfo(
                  number = number,
                  state = prState,
                  headSha = prHead,
                  closedAtEpochMillis = if (prState == "closed") now else null,
                  isFork = prFork,
                )
            }
          val registry = SimulatorAppRegistry(File(dir, "apps"))
          val runtime = FakeSimulatorRuntime()
          val sessions = SimulatorSessions(registry, runtime, clock = { now })
          val builds =
            SimulatorBuildRegistry(File(dir, "sim-builds"), github = fakeGithub, clock = { now })
              .also {
                it.onBuildExpired = { id -> sessions.closeByAppId("build:$id", "build expired") }
              }
          val verifier =
            GithubOidcVerifier(
              expectedAudience = "https://sim.coo.ee",
              jwksFetcher = { jwksJson("kid-1", keyPair.public as RSAPublicKey) },
              clock = { now },
            )
          val simulator =
            ServeSimulator(
              registry = registry,
              sessions = sessions,
              embedTokens = SimulatorEmbedTokens.fromFile(File(dir, "embed-key")),
              builds = builds,
            )

          application {
            install(WebSockets)
            routing {
              val operator: (io.ktor.server.application.ApplicationCall) -> Boolean = { call ->
                call.request.headers[SIMULATOR_ADMIN_HEADER] == adminToken
              }
              val signedIn: suspend (io.ktor.server.application.ApplicationCall) -> String? =
                { call ->
                  call.request.headers["X-Test-User"]
                }
              installSimulatorRoutes(
                simulator = simulator,
                isOperator = operator,
                signedInActor = { call -> signedIn(call)?.let { "github:$it" } },
                signIn = SimulatorSignIn("/auth/github/start", "/auth/logout"),
              )
              installSimulatorBuildRoutes(
                simulator = simulator,
                builds = builds,
                oidcVerifier = verifier,
                github = fakeGithub,
                publicUrl = "https://sim.coo.ee",
                webhookSecret = webhookSecret,
                isOperator = operator,
                signedInLogin = signedIn,
                signIn = SimulatorSignIn("/auth/github/start", "/auth/logout"),
              )
            }
          }

          // 1. Register project as operator.
          val regResp =
            client.put("/admin/sim/projects/yschimke/cadence") {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
              contentType(ContentType.Application.Json)
              setBody(
                """{"repositoryId":1216284989,"ownerId":231923,"defaultBranch":"main","publishWorkflow":".github/workflows/sim-publish.yml","publishEnvironment":"sim-publish"}""",
              )
            }
          assertEquals(HttpStatusCode.OK, regResp.status)

          // 2. Public info advertises audience and buildsEnabled.
          val infoResp = client.get("/api/sim/v1/info")
          assertEquals(HttpStatusCode.OK, infoResp.status)
          assertTrue(infoResp.bodyAsText().contains("https://sim.coo.ee"))

          // 3. Exchange GitHub OIDC JWT for a single-use cpsim_ upload token.
          val jwt =
            signJwt("kid-1", now / 1000L) {
              put("jti", "jti-e2e-1")
              put("repository", "yschimke/cadence")
              put("repository_id", "1216284989")
              put("repository_owner_id", "231923")
              put("actor", "yschimke")
              put("event_name", "issue_comment")
              put(
                "workflow_ref",
                "yschimke/cadence/.github/workflows/sim-publish.yml@refs/heads/main",
              )
              put(
                "job_workflow_ref",
                "yschimke/android-simulator/.github/workflows/sim-publish.yml@refs/tags/v0.14.0",
              )
              put("environment", "sim-publish")
              put("runner_environment", "github-hosted")
              put("run_attempt", "1")
            }
          val tokResp =
            client.post("/api/sim/v1/token") {
              header(HttpHeaders.Authorization, "Bearer $jwt")
              contentType(ContentType.Application.Json)
              setBody("""{"project":"yschimke/cadence","pr":42,"headSha":"$headSha"}""")
            }
          assertEquals(HttpStatusCode.OK, tokResp.status, tokResp.bodyAsText())
          val uploadToken =
            Json.parseToJsonElement(tokResp.bodyAsText())
              .jsonObject["token"]!!
              .jsonPrimitive
              .content
          assertTrue(uploadToken.startsWith("cpsim_"))

          // 4. Upload paired phone + watch simbuild zip with the cpsim_ token.
          val zipBytes =
            simbuildZip(
              "phone.apk" to SimulatorFixtures.phoneApk("ee.schimke.cadence"),
              "watch.apk" to SimulatorFixtures.watchApk("ee.schimke.cadence"),
            )
          val createResp =
            client.post(
              "/api/sim/v1/builds?visibility=write&start=cadence%3A%2F%2Fscreen%2Fsettings",
            ) {
              header(HttpHeaders.Authorization, "Bearer $uploadToken")
              setBody(zipBytes)
            }
          assertEquals(HttpStatusCode.Created, createResp.status, createResp.bodyAsText())
          val created = Json.parseToJsonElement(createResp.bodyAsText()).jsonObject
          val buildId = created["buildId"]!!.jsonPrimitive.content
          assertEquals("cadence://screen/settings", created["startLink"]!!.jsonPrimitive.content)
          assertEquals("https://sim.coo.ee/b/$buildId", created["url"]!!.jsonPrimitive.content)
          assertEquals(
            listOf("phone", "watch", "paired"),
            created["modes"]!!.jsonArray.map { it.jsonPrimitive.content },
          )

          // Single-use token cannot be reused.
          val reuseResp =
            client.post("/api/sim/v1/builds") {
              header(HttpHeaders.Authorization, "Bearer $uploadToken")
              setBody(zipBytes)
            }
          assertEquals(HttpStatusCode.Unauthorized, reuseResp.status)

          // The publish workflow's readiness poll: no sign-in, a bare `ready`, 404 for an unknown
          // build.
          val readyResp = client.get("/api/sim/v1/builds/$buildId/ready")
          assertEquals(HttpStatusCode.OK, readyResp.status, readyResp.bodyAsText())
          assertEquals("""{"ready":true}""", readyResp.bodyAsText())
          assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/sim/v1/builds/AAAAAAAAAAAAAAAAAAAAAA/ready").status,
          )

          // 5. /b/{id} access control: signed-out 401, outsider 403, write-reviewer 200.
          assertEquals(HttpStatusCode.Unauthorized, client.get("/b/$buildId").status)
          assertEquals(
            HttpStatusCode.Forbidden,
            client.get("/b/$buildId") { header("X-Test-User", "outsider") }.status,
          )
          val pageResp = client.get("/b/$buildId") { header("X-Test-User", "reviewer") }
          assertEquals(HttpStatusCode.OK, pageResp.status)
          val pageHtml = pageResp.bodyAsText()
          assertTrue(pageHtml.contains("yschimke/cadence #42"))
          assertTrue(pageHtml.contains("/api/sim/v1/builds/$buildId/sessions"))

          // A start link override must be an app link, not a launch intent.
          val badStart =
            client.post("/api/sim/v1/builds/$buildId/sessions") {
              header("X-Test-User", "reviewer")
              contentType(ContentType.Application.Json)
              setBody("""{"mode":"paired","start":"intent://x#Intent;end"}""")
            }
          assertEquals(HttpStatusCode.BadRequest, badStart.status)
          assertTrue(badStart.bodyAsText().contains("sim_start_invalid"))

          // 6. Start a session for the build as a write reviewer (VIEWER tier).
          val startResp =
            client.post("/api/sim/v1/builds/$buildId/sessions") {
              header("X-Test-User", "reviewer")
              contentType(ContentType.Application.Json)
              setBody("""{"mode":"paired"}""")
            }
          assertEquals(HttpStatusCode.Created, startResp.status, startResp.bodyAsText())
          val started = Json.parseToJsonElement(startResp.bodyAsText()).jsonObject
          assertEquals("viewer", started["tier"]!!.jsonPrimitive.content)
          assertEquals("build:$buildId", started["appId"]!!.jsonPrimitive.content)
          val sessionId = started["sessionId"]!!.jsonPrimitive.content
          val commandPath = started["commandPath"]!!.jsonPrimitive.content
          assertEquals("/api/simulator/v1/sessions/$sessionId/commands", commandPath)
          val cmdResp =
            client.post(commandPath) {
              header(SIMULATOR_SECRET_HEADER, started["secret"]!!.jsonPrimitive.content)
              contentType(ContentType.Application.Json)
              setBody("""{"op":"snapshot"}""")
            }
          assertTrue(
            cmdResp.status != HttpStatusCode.NotFound,
            "expected $commandPath to match the session commands route, got ${cmdResp.status}",
          )

          // 7. pull_request.closed webhook shortens expiry to closed_at + 1h.
          val closedIso = Instant.ofEpochMilli(now).toString()
          val webhookPayload =
            """{"action":"closed","repository":{"full_name":"yschimke/cadence"},"pull_request":{"number":42,"closed_at":"$closedIso"}}"""
              .toByteArray()
          val whResp =
            client.post("/github/webhook") {
              header("X-GitHub-Event", "pull_request")
              header("X-Hub-Signature-256", hmacSha256(webhookSecret, webhookPayload))
              setBody(webhookPayload)
            }
          assertEquals(HttpStatusCode.OK, whResp.status)
          assertEquals(
            1,
            Json.parseToJsonElement(whResp.bodyAsText())
              .jsonObject["updated"]!!
              .jsonPrimitive
              .content
              .toInt(),
          )

          // Advance clock past 1 hour: build expires to tombstone (410 Gone) and closes sessions.
          now += 61 * 60_000L
          val expiredResp = client.get("/b/$buildId") { header("X-Test-User", "reviewer") }
          assertEquals(HttpStatusCode.Gone, expiredResp.status)
          assertTrue(expiredResp.bodyAsText().contains("expired"))

          // Operator delete on another build works cleanly.
          val opCreate =
            client.post("/api/sim/v1/builds?project=yschimke/cadence&pr=43&headSha=$headSha") {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
              setBody(SimulatorFixtures.phoneApk("ee.schimke.cadence"))
            }
          assertEquals(HttpStatusCode.Created, opCreate.status)
          val opBuildId =
            Json.parseToJsonElement(opCreate.bodyAsText())
              .jsonObject["buildId"]!!
              .jsonPrimitive
              .content
          val delResp =
            client.delete("/api/sim/v1/builds/$opBuildId") {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
            }
          assertEquals(HttpStatusCode.NoContent, delResp.status)
          assertEquals(
            HttpStatusCode.Gone,
            client.get("/b/$opBuildId") { header("X-Test-User", "yschimke") }.status,
          )

          simulator.close()
        }
      }

      test(
        "link-visibility builds require link possession and are not listed to unauthorized users",
      ) {
        testApplication {
          val now = 1_700_000_000_000L
          val adminToken = "b".repeat(40)
          val fakeGithub =
            object : SimulatorGithubClient {
              val perms =
                mapOf(
                  "yschimke" to RepoPermission.ADMIN,
                  "maintainer" to RepoPermission.MAINTAIN,
                  "reviewer" to RepoPermission.WRITE,
                  "reader" to RepoPermission.READ,
                  "outsider" to RepoPermission.NONE,
                )

              override fun repositoryPermission(
                owner: String,
                repo: String,
                login: String,
              ): RepoPermission? = perms[login]

              override fun pullRequest(owner: String, repo: String, number: Int): PullRequestInfo =
                PullRequestInfo(
                  number = number,
                  state = "open",
                  headSha = headSha,
                  closedAtEpochMillis = null,
                  isFork = false,
                )
            }
          val registry = SimulatorAppRegistry(File(dir, "apps"))
          val sessions = SimulatorSessions(registry, FakeSimulatorRuntime(), clock = { now })
          val builds =
            SimulatorBuildRegistry(File(dir, "sim-builds"), github = fakeGithub, clock = { now })
          val simulator =
            ServeSimulator(
              registry = registry,
              sessions = sessions,
              embedTokens = SimulatorEmbedTokens.fromFile(File(dir, "embed-key")),
              builds = builds,
            )

          application {
            install(WebSockets)
            routing {
              val operator: (io.ktor.server.application.ApplicationCall) -> Boolean = { call ->
                call.request.headers[SIMULATOR_ADMIN_HEADER] == adminToken
              }
              val signedIn: suspend (io.ktor.server.application.ApplicationCall) -> String? =
                { call ->
                  call.request.headers["X-Test-User"]
                }
              installSimulatorRoutes(
                simulator = simulator,
                isOperator = operator,
                signedInActor = { call -> signedIn(call)?.let { "github:$it" } },
                signIn = SimulatorSignIn("/auth/github/start", "/auth/logout"),
              )
              installSimulatorBuildRoutes(
                simulator = simulator,
                builds = builds,
                oidcVerifier = null,
                github = fakeGithub,
                publicUrl = "https://sim.coo.ee",
                webhookSecret = null,
                isOperator = operator,
                signedInLogin = signedIn,
                signIn = SimulatorSignIn("/auth/github/start", "/auth/logout"),
              )
            }
          }

          val regResp =
            client.put("/admin/sim/projects/yschimke/cadence") {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
              contentType(ContentType.Application.Json)
              setBody(
                """{"repositoryId":1216284989,"ownerId":231923,"viewers":"link","allowPublicLinks":true}""",
              )
            }
          assertEquals(HttpStatusCode.OK, regResp.status)
          // The repository's app, which signed-in visitors may run: its version menu offers the
          // builds
          // each may list.
          val appResp =
            client.put("/admin/simulator/apps/cadence") {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
              contentType(ContentType.Application.Json)
              setBody(
                """{"label":"Cadence","repository":"yschimke/cadence","access":"signed-in"}""",
              )
            }
          assertEquals(HttpStatusCode.OK, appResp.status, appResp.bodyAsText())
          val apkResp =
            client.put("/admin/simulator/apps/cadence/apks/phone") {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
              setBody(SimulatorFixtures.phoneApk("ee.schimke.cadence"))
            }
          assertEquals(HttpStatusCode.OK, apkResp.status, apkResp.bodyAsText())
          suspend fun menuBuilds(user: String): List<String> =
            Json.parseToJsonElement(
                client.get("$SIMULATOR_API/apps") { header("X-Test-User", user) }.bodyAsText(),
              )
              .jsonArray
              .single { it.jsonObject["appId"]!!.jsonPrimitive.content == "cadence" }
              .jsonObject["builds"]
              ?.jsonArray
              .orEmpty()
              .map { it.jsonObject["buildId"]!!.jsonPrimitive.content }

          val createResp =
            client.post(
              "/api/sim/v1/builds?project=yschimke/cadence&pr=7&headSha=$headSha&visibility=link",
            ) {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
              setBody(SimulatorFixtures.phoneApk("ee.schimke.cadence"))
            }
          assertEquals(HttpStatusCode.Created, createResp.status, createResp.bodyAsText())
          val buildId =
            Json.parseToJsonElement(createResp.bodyAsText())
              .jsonObject["buildId"]!!
              .jsonPrimitive
              .content

          // Direct access works by link possession (anonymous and unrelated signed-in accounts).
          assertEquals(HttpStatusCode.OK, client.get("/b/$buildId").status)
          assertEquals(
            HttpStatusCode.OK,
            client.get("/b/$buildId") { header("X-Test-User", "outsider") }.status,
          )
          assertEquals(
            HttpStatusCode.Created,
            client
              .post("/api/sim/v1/builds/$buildId/sessions") {
                header("X-Test-User", "outsider")
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"phone"}""")
              }
              .status,
          )

          // Discovery routes (GET /api/sim/v1/builds and the app's version menu) hide link-only
          // builds
          // from accounts
          // without publisher authorization (including READ, which GitHub returns for public
          // repos).
          for (unauthorized in listOf("outsider", "reader", "reviewer")) {
            val apiList = client.get("/api/sim/v1/builds") { header("X-Test-User", unauthorized) }
            assertEquals(HttpStatusCode.OK, apiList.status)
            assertEquals(
              0,
              Json.parseToJsonElement(apiList.bodyAsText()).jsonArray.size,
              "$unauthorized must not discover link-only builds via /api/sim/v1/builds",
            )
            assertEquals(
              emptyList(),
              menuBuilds(unauthorized),
              "$unauthorized must not discover link-only builds via the app's version menu",
            )
          }

          // Maintainers/admins (project publishers) and operators can still discover the build.
          for (authorized in listOf("maintainer", "yschimke")) {
            val apiList = client.get("/api/sim/v1/builds") { header("X-Test-User", authorized) }
            assertEquals(HttpStatusCode.OK, apiList.status)
            assertEquals(1, Json.parseToJsonElement(apiList.bodyAsText()).jsonArray.size)
            assertEquals(listOf(buildId), menuBuilds(authorized))
            // The index lists apps only: builds are offered in their app's version menu.
            val indexHtml = client.get("/") { header("X-Test-User", authorized) }.bodyAsText()
            assertTrue(!indexHtml.contains(buildId))
          }
          // The operator, by the admin header alone, is offered the link build: its page opens by
          // the
          // link. A build that only signed-in writers can open is not offered there, as its page
          // would refuse a browser that the header does not follow; a maintainer signed in is
          // offered it.
          val restricted =
            client.post(
              "/api/sim/v1/builds?project=yschimke/cadence&pr=8&headSha=$headSha&visibility=write",
            ) {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
              setBody(SimulatorFixtures.phoneApk("ee.schimke.cadence"))
            }
          assertEquals(HttpStatusCode.Created, restricted.status, restricted.bodyAsText())
          val restrictedId =
            Json.parseToJsonElement(restricted.bodyAsText())
              .jsonObject["buildId"]!!
              .jsonPrimitive
              .content
          val operatorMenu =
            Json.parseToJsonElement(
                client
                  .get("$SIMULATOR_API/apps") { header(SIMULATOR_ADMIN_HEADER, adminToken) }
                  .bodyAsText(),
              )
              .jsonArray
              .single { it.jsonObject["appId"]!!.jsonPrimitive.content == "cadence" }
              .jsonObject["builds"]!!
              .jsonArray
              .map { it.jsonObject["buildId"]!!.jsonPrimitive.content }
          assertEquals(listOf(buildId), operatorMenu)
          assertTrue(restrictedId in menuBuilds("maintainer"))

          val opList =
            client.get("/api/sim/v1/builds") { header(SIMULATOR_ADMIN_HEADER, adminToken) }
          assertEquals(HttpStatusCode.OK, opList.status)
          assertEquals(2, Json.parseToJsonElement(opList.bodyAsText()).jsonArray.size)

          simulator.close()
        }
      }

      test("oidc verifier takes a push to a listed branch only for that branch's build") {
        val now = 1_700_000_000_000L
        val verifier =
          GithubOidcVerifier(
            expectedAudience = "https://sim.coo.ee",
            jwksFetcher = { jwksJson("kid-1", keyPair.public as RSAPublicKey) },
            clock = { now },
          )
        val config =
          projectConfig.copy(
            branches = listOf("main", "livery/*"),
            branchPublishEnvironment = "sim-branch",
          )
        var n = 0

        fun jwt(ref: String, event: String = "push", env: String = "sim-branch") =
          signJwt("kid-1", now / 1000L) {
            put("jti", "branch-jti-${n++}")
            put("repository", "yschimke/confetti")
            put("repository_id", "1216284989")
            put("repository_owner_id", "231923")
            put("actor", "yschimke")
            put("event_name", event)
            put("ref", ref)
            put("workflow_ref", "yschimke/confetti/.github/workflows/sim-publish.yml@$ref")
            put("environment", env)
            put("runner_environment", "github-hosted")
            put("run_attempt", "1")
          }

        fun verify(token: String, branch: String?) =
          verifier.verify(token, config, "yschimke/confetti", branch)

        assertIs<GithubOidcVerifier.Result.Ok>(verify(jwt("refs/heads/livery/wear"), "livery/wear"))
        assertIs<GithubOidcVerifier.Result.Ok>(verify(jwt("refs/heads/main"), "main"))
        // The push must be of the branch the build names.
        val other = verify(jwt("refs/heads/livery/wear"), "main")
        assertIs<GithubOidcVerifier.Result.Rejected>(other)
        assertTrue(other.reason.contains("refs/heads/main"), other.reason)
        // A push never makes a PR build, and a branch build needs the branch environment.
        assertIs<GithubOidcVerifier.Result.Rejected>(verify(jwt("refs/heads/main"), null))
        assertIs<GithubOidcVerifier.Result.Rejected>(
          verify(jwt("refs/heads/main", env = "sim-publish"), "main"),
        )
        // Dispatched from the default branch for another branch: the default branch's workflow.
        assertIs<GithubOidcVerifier.Result.Ok>(
          verify(jwt("refs/heads/main", event = "workflow_dispatch"), "livery/wear"),
        )
        assertIs<GithubOidcVerifier.Result.Rejected>(
          verify(jwt("refs/heads/livery/wear", event = "workflow_dispatch"), "livery/wear"),
        )
      }

      test("project branches accept exact names and star prefixes only") {
        val config = projectConfig.copy(branches = listOf("main", "release/*"))
        assertEquals(null, config.problem())
        assertTrue(config.allowsBranch("main"))
        assertTrue(config.allowsBranch("release/1.2"))
        assertTrue(!config.allowsBranch("mainline"))
        assertTrue(!config.allowsBranch("release/../main"))
        assertTrue(projectConfig.copy(branches = listOf("ma*in")).problem() != null)
        assertTrue(projectConfig.copy(branches = listOf("../x")).problem() != null)
        assertTrue(projectConfig.copy(branchTtlDays = 91).problem() != null)
        assertTrue(SimulatorProjectConfig.isVariantName("sduiDebug"))
        assertTrue(!SimulatorProjectConfig.isVariantName("sdui Debug"))
      }

      test("publishers may be write, for a personal account's repository") {
        assertEquals(null, projectConfig.copy(publishers = "write").problem())
        assertTrue(projectConfig.copy(publishers = "read").problem() != null)
        assertTrue(RepoPermission.WRITE.meets("write"))
        assertTrue(!RepoPermission.WRITE.meets("maintain"))
        assertTrue(!RepoPermission.READ.meets("write"))
      }

      test("an owner's default covers its repositories, and a registered project replaces it") {
        val builds = SimulatorBuildRegistry(File(dir, "sim-builds"))
        val default = SimulatorProjectConfig(ownerId = 231923L, publishers = "write")
        assertEquals(null, builds.putOwner("Yschimke", default))
        assertEquals(listOf("yschimke"), builds.listOwners().map { it.owner })
        assertEquals(default, builds.getProject("yschimke", "Livery")!!.config)
        assertEquals("yschimke/livery", builds.getProject("yschimke", "Livery")!!.project)
        assertEquals(null, builds.getProject("yschimke-other", "livery"))
        assertTrue(builds.listProjects().isEmpty())

        // A registered project's config wins whole, and an unreadable one does not fall back.
        assertEquals(null, builds.putProject("yschimke", "cadence", projectConfig))
        assertEquals(projectConfig, builds.getProject("yschimke", "cadence")!!.config)
        File(dir, "sim-builds/projects/yschimke_cadence.json").writeText("{")
        assertEquals(null, builds.getProject("yschimke", "cadence"))

        // An owner pins no repository; a project must.
        assertTrue(builds.putOwner("yschimke", projectConfig) != null)
        assertTrue(builds.putProject("yschimke", "livery", default) != null)
        assertTrue(builds.putOwner("yschimke", default.copy(ownerId = 0)) != null)
        assertTrue(builds.putOwner("..", default) != null)

        fun publish(project: String): String {
          val result =
            builds.createBuild(
              project = SimulatorProjectV1(project, default),
              pr = 1,
              headSha = headSha,
              publisher = "yschimke",
              runUrl = null,
              requestedVisibility = null,
              body = SimulatorFixtures.phoneApk("dev.example").inputStream(),
            )
          return assertIs<SimulatorBuildRegistry.CreateResult.Ok>(result).build.buildId
        }
        val covered = publish("yschimke/livery")
        val registered = publish("yschimke/cadence")
        assertTrue(builds.deleteOwner("yschimke"))
        assertTrue(!builds.deleteOwner("yschimke"))
        assertEquals(null, builds.getProject("yschimke", "livery"))
        assertEquals(listOf(registered), builds.listLiveBuilds().map { it.buildId })
        assertTrue(builds.getBuild(covered)!!.expired)
      }

      test("oidc verifier takes any repository of a pinned owner, and only as itself") {
        val now = 1_700_000_000_000L
        val verifier =
          GithubOidcVerifier(
            expectedAudience = "https://sim.coo.ee",
            jwksFetcher = { jwksJson("kid-1", keyPair.public as RSAPublicKey) },
            clock = { now },
          )
        val default = SimulatorProjectConfig(ownerId = 231923L)
        var n = 0

        fun jwt(repository: String, ownerId: String = "231923") =
          signJwt("kid-1", now / 1000L) {
            put("jti", "owner-jti-${n++}")
            put("repository", repository)
            put("repository_id", "42")
            put("repository_owner_id", ownerId)
            put("actor", "yschimke")
            put("event_name", "issue_comment")
            put("workflow_ref", "$repository/.github/workflows/sim-publish.yml@refs/heads/main")
            put("environment", "sim-publish")
            put("runner_environment", "github-hosted")
            put("run_attempt", "1")
          }

        assertIs<GithubOidcVerifier.Result.Ok>(
          verifier.verify(jwt("yschimke/livery"), default, "yschimke/livery"),
        )
        // Another account that took over the name.
        val renamed = verifier.verify(jwt("yschimke/livery", "666"), default, "yschimke/livery")
        assertIs<GithubOidcVerifier.Result.Rejected>(renamed)
        assertTrue(renamed.reason.contains("owner_id"), renamed.reason)
        // One repository's token never publishes as another of the same owner.
        val other = verifier.verify(jwt("yschimke/livery"), default, "yschimke/cadence")
        assertIs<GithubOidcVerifier.Result.Rejected>(other)
        assertTrue(other.reason.contains("workflow_ref"), other.reason)
      }

      test("branch builds keep a stable link, replace each other per variant, and end on delete") {
        testApplication {
          var now = 1_700_000_000_000L
          val adminToken = "a".repeat(40)
          val webhookSecret = "webhook-secret-value"
          var mainHead = headSha
          val fakeGithub =
            object : SimulatorGithubClient {
              var branchGone = false

              override fun repositoryPermission(
                owner: String,
                repo: String,
                login: String,
              ): RepoPermission? =
                mapOf("yschimke" to RepoPermission.ADMIN, "reviewer" to RepoPermission.WRITE)[login]
                  ?: RepoPermission.NONE

              override fun pullRequest(owner: String, repo: String, number: Int): PullRequestInfo? =
                null

              override fun branch(owner: String, repo: String, branch: String): BranchLookup =
                if (branchGone) BranchLookup.Missing else BranchLookup.Found(mainHead)
            }
          val registry = SimulatorAppRegistry(File(dir, "apps"))
          val sessions = SimulatorSessions(registry, FakeSimulatorRuntime(), clock = { now })
          val builds =
            SimulatorBuildRegistry(File(dir, "sim-builds"), github = fakeGithub, clock = { now })
          val verifier =
            GithubOidcVerifier(
              expectedAudience = "https://sim.coo.ee",
              jwksFetcher = { jwksJson("kid-1", keyPair.public as RSAPublicKey) },
              clock = { now },
            )
          val simulator =
            ServeSimulator(
              registry = registry,
              sessions = sessions,
              embedTokens = SimulatorEmbedTokens.fromFile(File(dir, "embed-key")),
              builds = builds,
            )
          application {
            install(WebSockets)
            routing {
              val operator: (io.ktor.server.application.ApplicationCall) -> Boolean = { call ->
                call.request.headers[SIMULATOR_ADMIN_HEADER] == adminToken
              }
              installSimulatorBuildRoutes(
                simulator = simulator,
                builds = builds,
                oidcVerifier = verifier,
                github = fakeGithub,
                publicUrl = "https://sim.coo.ee",
                webhookSecret = webhookSecret,
                isOperator = operator,
                signedInLogin = { call -> call.request.headers["X-Test-User"] },
                signIn = SimulatorSignIn("/auth/github/start", "/auth/logout"),
              )
            }
          }
          val noRedirects = createClient { followRedirects = false }

          val reg =
            client.put("/admin/sim/projects/yschimke/confetti") {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
              contentType(ContentType.Application.Json)
              setBody(
                """{"repositoryId":1216284989,"ownerId":231923,"branches":["main"],""" +
                  """"branchPublishEnvironment":"sim-branch","maxLiveBuilds":2}""",
              )
            }
          assertEquals(HttpStatusCode.OK, reg.status, reg.bodyAsText())

          var n = 0

          suspend fun publish(
            variant: String?,
            sha: String = mainHead,
          ): io.ktor.client.statement.HttpResponse {
            val jwt =
              signJwt("kid-1", now / 1000L) {
                put("jti", "push-${n++}")
                put("repository", "yschimke/confetti")
                put("repository_id", "1216284989")
                put("repository_owner_id", "231923")
                put("actor", "yschimke")
                put("event_name", "push")
                put("ref", "refs/heads/main")
                put(
                  "workflow_ref",
                  "yschimke/confetti/.github/workflows/sim-publish.yml@refs/heads/main",
                )
                put("environment", "sim-branch")
                put("runner_environment", "github-hosted")
                put("run_attempt", "1")
              }
            val variantJson = variant?.let { ""","variant":"$it"""" } ?: ""
            val tok =
              client.post("/api/sim/v1/token") {
                header(HttpHeaders.Authorization, "Bearer $jwt")
                contentType(ContentType.Application.Json)
                setBody(
                  """{"project":"yschimke/confetti","branch":"main","headSha":"$sha"$variantJson}""",
                )
              }
            if (tok.status != HttpStatusCode.OK) return tok
            val token =
              Json.parseToJsonElement(tok.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
            return client.post("/api/sim/v1/builds") {
              header(HttpHeaders.Authorization, "Bearer $token")
              setBody(SimulatorFixtures.phoneApk("dev.johnoreilly.confetti"))
            }
          }

          fun id(resp: String) =
            Json.parseToJsonElement(resp).jsonObject["buildId"]!!.jsonPrimitive.content

          val debug = publish(null)
          assertEquals(HttpStatusCode.Created, debug.status, debug.bodyAsText())
          val debugBody = Json.parseToJsonElement(debug.bodyAsText()).jsonObject
          assertEquals(
            "https://sim.coo.ee/p/yschimke/confetti/main",
            debugBody["stableUrl"]!!.jsonPrimitive.content,
          )
          val sdui = publish("sduiDebug")
          assertEquals(HttpStatusCode.Created, sdui.status, sdui.bodyAsText())
          assertEquals(
            "https://sim.coo.ee/p/yschimke/confetti/main?variant=sduiDebug",
            Json.parseToJsonElement(sdui.bodyAsText())
              .jsonObject["stableUrl"]!!
              .jsonPrimitive
              .content,
          )
          val branchBuild = builds.getBuild(id(sdui.bodyAsText()))!!
          assertEquals("yschimke/confetti @main · sduiDebug (a1b2c3d)", branchBuild.label())
          // Branch builds live for branchTtlDays (30 by default), not a PR's hard ceiling.
          assertEquals(now + 30L * 24 * 60 * 60_000L, branchBuild.expiresAtEpochMillis)

          // A stale SHA is refused: the newer push publishes instead.
          val stale = publish("sduiDebug", sha = "f".repeat(40))
          assertEquals(HttpStatusCode.Conflict, stale.status)
          assertTrue(stale.bodyAsText().contains("sim_branch_head_moved"))

          // A branch outside the project's list is refused before the OIDC token is spent.
          val notListed =
            client.post("/api/sim/v1/token") {
              header(HttpHeaders.Authorization, "Bearer x.y.z")
              contentType(ContentType.Application.Json)
              setBody("""{"project":"yschimke/confetti","branch":"feature","headSha":"$headSha"}""")
            }
          assertEquals(HttpStatusCode.Forbidden, notListed.status)

          // The stable link: sign-in first, then the newest build of that variant, ?start= kept.
          assertEquals(
            HttpStatusCode.Unauthorized,
            noRedirects.get("/p/yschimke/confetti/main").status,
          )
          val toDebug =
            noRedirects.get("/p/yschimke/confetti/main") { header("X-Test-User", "reviewer") }
          assertEquals(HttpStatusCode.Found, toDebug.status)
          assertEquals("/b/${id(debug.bodyAsText())}", toDebug.headers[HttpHeaders.Location])
          assertEquals(
            HttpStatusCode.NotFound,
            noRedirects
              .get("/p/yschimke/confetti/main") { header("X-Test-User", "outsider") }
              .status,
          )
          assertEquals(
            HttpStatusCode.NotFound,
            noRedirects
              .get("/p/yschimke/confetti/main?variant=release") {
                header("X-Test-User", "reviewer")
              }
              .status,
          )

          // A new push replaces the variant's build, even at maxLiveBuilds; the old one has an hour
          // left.
          now += 60_000L
          mainHead = "b".repeat(40)
          val sdui2 = publish("sduiDebug")
          assertEquals(HttpStatusCode.Created, sdui2.status, sdui2.bodyAsText())
          assertEquals(
            now + 60 * 60_000L,
            builds.getBuild(id(sdui.bodyAsText()))!!.expiresAtEpochMillis,
          )
          val toSdui =
            noRedirects.get(
              "/p/yschimke/confetti/main?variant=sduiDebug&start=confetti%3A%2F%2Fs",
            ) {
              header("X-Test-User", "reviewer")
            }
          assertEquals(
            "/b/${id(sdui2.bodyAsText())}?start=confetti%3A%2F%2Fs",
            toSdui.headers[HttpHeaders.Location],
          )
          // At maxLiveBuilds (2) with sduiDebug's replaced build finishing its hour, a push of
          // debug
          // still replaces debug's: a replaced build of another variant does not count.
          val debug2 = publish(null)
          assertEquals(HttpStatusCode.Created, debug2.status, debug2.bodyAsText())
          // The first debug build has its hour left; the stable link moved to the new one.
          assertEquals(
            now + 60 * 60_000L,
            builds.getBuild(id(debug.bodyAsText()))!!.expiresAtEpochMillis,
          )
          assertEquals(
            "/b/${id(debug2.bodyAsText())}",
            noRedirects
              .get("/p/yschimke/confetti/main") { header("X-Test-User", "reviewer") }
              .headers[HttpHeaders.Location],
          )
          // The sduiDebug build was not touched by debug's push.
          assertEquals(
            now + 30L * 24 * 60 * 60_000L,
            builds.getBuild(id(sdui2.bodyAsText()))!!.expiresAtEpochMillis,
          )

          // Listing filters by branch and variant.
          val listed =
            client.get("/api/sim/v1/builds?branch=main&variant=sduiDebug") {
              header(SIMULATOR_ADMIN_HEADER, adminToken)
            }
          assertEquals(2, Json.parseToJsonElement(listed.bodyAsText()).jsonArray.size)

          // Deleting the branch ends its builds an hour later.
          val payload =
            """{"ref":"main","ref_type":"branch","repository":{"full_name":"yschimke/confetti"}}"""
              .toByteArray()
          val hook =
            client.post("/github/webhook") {
              header("X-GitHub-Event", "delete")
              header("X-Hub-Signature-256", hmacSha256(webhookSecret, payload))
              setBody(payload)
            }
          assertEquals(HttpStatusCode.OK, hook.status)
          assertEquals(
            """{"updated":2}""",
            hook.bodyAsText(),
            "the replaced builds already end sooner",
          )
          now += 61 * 60_000L
          assertEquals(emptyList(), builds.listLiveBuilds("yschimke/confetti"))

          // The hourly sweep does the same when the webhook was missed.
          mainHead = "c".repeat(40)
          now += 1_000L
          assertEquals(HttpStatusCode.Created, publish(null).status)
          fakeGithub.branchGone = true
          builds.sweepDeletedBranches()
          now += 61 * 60_000L
          assertEquals(emptyList(), builds.listLiveBuilds("yschimke/confetti"))

          simulator.close()
        }
      }
    }
}

private class SimulatorBuildsFixture {
  val keyPair: KeyPair =
    KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

  val projectConfig =
    SimulatorProjectConfig(
      repositoryId = 1216284989L,
      ownerId = 231923L,
      defaultBranch = "main",
      publishWorkflow = ".github/workflows/sim-publish.yml",
      publishEnvironment = "sim-publish",
      publishers = "maintain",
      viewers = "write",
    )

  val headSha = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"

  val dir: File = createTempDirectory().toFile()

  fun simbuildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      for ((name, bytes) in entries) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
      }
    }
    return out.toByteArray()
  }

  fun signJwt(kid: String, nowSec: Long, claims: JsonObjectBuilder.() -> Unit): String {
    val header =
      b64Url(
        buildJsonObject {
          put("alg", "RS256")
          put("typ", "JWT")
          put("kid", kid)
        }
          .toString()
          .toByteArray(),
      )
    val payload =
      b64Url(
        buildJsonObject {
          put("iss", GithubOidcVerifier.GITHUB_OIDC_ISSUER)
          put("aud", "https://sim.coo.ee")
          put("iat", nowSec)
          put("nbf", nowSec)
          put("exp", nowSec + 300L)
          claims()
        }
          .toString()
          .toByteArray(),
      )
    val signingInput = "$header.$payload"
    val sig =
      Signature.getInstance("SHA256withRSA").run {
        initSign(keyPair.private)
        update(signingInput.toByteArray(Charsets.US_ASCII))
        sign()
      }
    return "$signingInput.${b64Url(sig)}"
  }

  fun jwksJson(kid: String, pub: RSAPublicKey): String {
    val n = b64Url(pub.modulus.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
    val e = b64Url(pub.publicExponent.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
    return """{"keys":[{"kty":"RSA","kid":"$kid","use":"sig","alg":"RS256","n":"$n","e":"$e"}]}"""
  }

  fun b64Url(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

  fun hmacSha256(secret: String, payload: ByteArray): String {
    val mac =
      Mac.getInstance("HmacSHA256").apply {
        init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
      }
    return "sha256=" + mac.doFinal(payload).joinToString("") { "%02x".format(it) }
  }
}

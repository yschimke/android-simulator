package ee.schimke.composeai.simulator.service

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal const val SIM_BUILDS_API = "/api/sim/v1"

@Serializable
internal data class SimInfoV1(
  val buildsEnabled: Boolean,
  val maxBytes: Long,
  val oidcAudience: String? = null,
)

@Serializable
internal data class SimTokenRequestV1(
  val project: String,
  /** The PR a PR build is of; or [branch], never both. */
  val pr: Int? = null,
  val headSha: String,
  /** The branch a branch build is of ([SimulatorProjectConfig.branches]). */
  val branch: String? = null,
  /** The build variant (`sduiDebug`), where the project publishes more than one. */
  val variant: String? = null,
)

@Serializable
internal data class SimTokenResponseV1(
  val token: String,
  val expiresIn: Long,
  val project: String,
  val pr: Int? = null,
  val branch: String? = null,
  val variant: String? = null,
)

@Serializable
internal data class SimBuildCreatedV1(
  val buildId: String,
  val url: String,
  val project: String,
  val pr: Int? = null,
  val headSha: String? = null,
  val publisher: String,
  val modes: List<String>,
  val totalBytes: Long,
  val sha256: String,
  val visibility: String,
  val expiresAtEpochMillis: Long,
  val expiresAt: String,
  /** The deep link its sessions open at ([SimulatorStartLink]); absent for the launcher. */
  val startLink: String? = null,
  val branch: String? = null,
  val variant: String? = null,
  /** A branch build's link that always opens the newest build of its branch and variant. */
  val stableUrl: String? = null,
)

private val BUILD_JSON = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
  explicitNulls = false
}

/**
 * Installs PR build publishing routes beside the operator-registered simulator routes:
 *
 * - `GET /api/sim/v1/info`
 * - `POST /api/sim/v1/token` (GitHub OIDC JWT -> single-use `cpsim_` upload token)
 * - `POST /api/sim/v1/builds` (`cpsim_` token or admin token -> creates build; `?start=` deep link)
 * - `GET /api/sim/v1/builds` (signed-in or operator -> visible live builds)
 * - `GET /api/sim/v1/builds/{buildId}/ready` (anyone -> whether its APKs are converted yet)
 * - `DELETE /api/sim/v1/builds/{buildId}` (operator, publisher, or project publisher)
 * - `POST /api/sim/v1/builds/{buildId}/sessions` (authorized viewer -> starts session in pool)
 * - `GET /b/{buildId}` (build viewer page, or 410 tombstone when expired)
 * - `GET /p/{owner}/{repo}/{branch...}?variant=` (redirects to a branch's newest build)
 * - `GET/PUT/DELETE /admin/sim/projects/{owner}/{repo}` & `GET /admin/sim/projects`
 * - `GET/PUT/DELETE /admin/sim/owners/{owner}` & `GET /admin/sim/owners`: the default for an
 *   owner's repositories that are not registered themselves
 * - `POST /github/webhook` (HMAC-SHA256 verified `pull_request.closed` and branch `delete`)
 */
internal fun Route.installSimulatorBuildRoutes(
  simulator: ServeSimulator,
  builds: SimulatorBuildRegistry,
  oidcVerifier: GithubOidcVerifier?,
  github: SimulatorGithubClient?,
  publicUrl: String?,
  webhookSecret: String?,
  isOperator: (ApplicationCall) -> Boolean,
  signedInLogin: suspend (ApplicationCall) -> String?,
  /**
   * The signed-in account and whether it is a guest, read once: a guest's build session has the
   * guest limits. Defaults to [signedInLogin], with no guests.
   */
  signedInAccount: suspend (ApplicationCall) -> SimSignedIn? = { call ->
    signedInLogin(call)?.let { SimSignedIn(it) }
  },
  page: (title: String, body: String) -> String = ::simulatorPlainPage,
  signIn: SimulatorSignIn? = null,
  /**
   * Whether a build's APKs are converted, so opening its link goes straight to booting; null for an
   * unknown or expired build. Defaults to always ready, for a runtime with nothing to convert.
   */
  buildReady: (String) -> Boolean? = { id ->
    builds.getBuild(id)?.takeIf { !it.expired }?.let { true }
  },
  /** Now, for a build page's "published 3 hours ago" and "expires in 9 days". */
  clock: () -> Long = System::currentTimeMillis,
) {
  val sessions = simulator.sessions

  suspend fun ApplicationCall.json(status: HttpStatusCode, text: String) {
    response.headers.append(HttpHeaders.CacheControl, "no-store")
    respondText(text, ContentType.Application.Json, status)
  }

  suspend fun ApplicationCall.problem(status: HttpStatusCode, code: String, reason: String) =
    json(
      status,
      buildJsonObject {
        put("code", code)
        put("reason", reason)
      }
        .toString(),
    )

  suspend fun ApplicationCall.rejectNonOperator(): Boolean {
    if (isOperator(this)) return false
    respondText("not found", status = HttpStatusCode.NotFound)
    return true
  }

  fun buildUrl(buildId: String): String =
    publicUrl?.trimEnd('/')?.let { "$it/b/$buildId" } ?: "/b/$buildId"

  fun absolute(path: String): String = (publicUrl?.trimEnd('/') ?: "") + path

  // --- Admin: project registry ---------------------------------------------------------------

  get("/admin/sim/projects") {
    if (call.rejectNonOperator()) return@get
    val list = withContext(Dispatchers.IO) { builds.listProjects() }
    call.json(
      HttpStatusCode.OK,
      BUILD_JSON.encodeToString(ListSerializer(SimulatorProjectV1.serializer()), list),
    )
  }

  get("/admin/sim/projects/{owner}/{repo}") {
    if (call.rejectNonOperator()) return@get
    val owner = call.parameters["owner"].orEmpty()
    val repo = call.parameters["repo"].orEmpty()
    val project = withContext(Dispatchers.IO) { builds.getProject(owner, repo) }
    if (project == null) {
      call.problem(HttpStatusCode.NotFound, "sim_project_unknown", "no project $owner/$repo")
    } else {
      call.json(
        HttpStatusCode.OK,
        BUILD_JSON.encodeToString(SimulatorProjectV1.serializer(), project),
      )
    }
  }

  put("/admin/sim/projects/{owner}/{repo}") {
    if (call.rejectNonOperator()) return@put
    val owner = call.parameters["owner"].orEmpty()
    val repo = call.parameters["repo"].orEmpty()
    val raw =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCappedBytes(it, 256 * 1024L) } }
        ?: return@put call.problem(
          HttpStatusCode.PayloadTooLarge,
          "sim_project_too_large",
          "project config too large",
        )
    val config = runCatching {
      BUILD_JSON.decodeFromString(SimulatorProjectConfig.serializer(), raw.decodeToString())
    }
      .getOrElse {
        return@put call.problem(
          HttpStatusCode.BadRequest,
          "sim_project_invalid",
          "invalid project config: ${it.message}",
        )
      }
    val err = withContext(Dispatchers.IO) { builds.putProject(owner, repo, config) }
    if (err != null) {
      call.problem(HttpStatusCode.BadRequest, "sim_project_invalid", err)
    } else {
      val saved = withContext(Dispatchers.IO) { builds.getProject(owner, repo) }!!
      call.json(
        HttpStatusCode.OK,
        BUILD_JSON.encodeToString(SimulatorProjectV1.serializer(), saved),
      )
    }
  }

  delete("/admin/sim/projects/{owner}/{repo}") {
    if (call.rejectNonOperator()) return@delete
    val owner = call.parameters["owner"].orEmpty()
    val repo = call.parameters["repo"].orEmpty()
    val deleted = withContext(Dispatchers.IO) { builds.deleteProject(owner, repo) }
    if (!deleted) {
      call.problem(HttpStatusCode.NotFound, "sim_project_unknown", "no project $owner/$repo")
    } else {
      call.respond(HttpStatusCode.NoContent)
    }
  }

  get("/admin/sim/owners") {
    if (call.rejectNonOperator()) return@get
    val list = withContext(Dispatchers.IO) { builds.listOwners() }
    call.json(
      HttpStatusCode.OK,
      BUILD_JSON.encodeToString(ListSerializer(SimulatorOwnerV1.serializer()), list),
    )
  }

  get("/admin/sim/owners/{owner}") {
    if (call.rejectNonOperator()) return@get
    val name = call.parameters["owner"].orEmpty()
    val owner = withContext(Dispatchers.IO) { builds.getOwner(name) }
    if (owner == null) {
      call.problem(HttpStatusCode.NotFound, "sim_owner_unknown", "no owner $name")
    } else {
      call.json(
        HttpStatusCode.OK,
        BUILD_JSON.encodeToString(SimulatorOwnerV1.serializer(), owner),
      )
    }
  }

  put("/admin/sim/owners/{owner}") {
    if (call.rejectNonOperator()) return@put
    val name = call.parameters["owner"].orEmpty()
    val raw =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCappedBytes(it, 256 * 1024L) } }
        ?: return@put call.problem(
          HttpStatusCode.PayloadTooLarge,
          "sim_owner_too_large",
          "owner config too large",
        )
    val config = runCatching {
      BUILD_JSON.decodeFromString(SimulatorProjectConfig.serializer(), raw.decodeToString())
    }
      .getOrElse {
        return@put call.problem(
          HttpStatusCode.BadRequest,
          "sim_owner_invalid",
          "invalid owner config: ${it.message}",
        )
      }
    val err = withContext(Dispatchers.IO) { builds.putOwner(name, config) }
    if (err != null) {
      call.problem(HttpStatusCode.BadRequest, "sim_owner_invalid", err)
    } else {
      val saved = withContext(Dispatchers.IO) { builds.getOwner(name) }!!
      call.json(
        HttpStatusCode.OK,
        BUILD_JSON.encodeToString(SimulatorOwnerV1.serializer(), saved),
      )
    }
  }

  delete("/admin/sim/owners/{owner}") {
    if (call.rejectNonOperator()) return@delete
    val name = call.parameters["owner"].orEmpty()
    if (withContext(Dispatchers.IO) { builds.deleteOwner(name) }) {
      call.respond(HttpStatusCode.NoContent)
    } else {
      call.problem(HttpStatusCode.NotFound, "sim_owner_unknown", "no owner $name")
    }
  }

  // --- Public info ---------------------------------------------------------------------------

  get("$SIM_BUILDS_API/info") {
    call.json(
      HttpStatusCode.OK,
      BUILD_JSON.encodeToString(
        SimInfoV1.serializer(),
        SimInfoV1(
          buildsEnabled = oidcVerifier != null,
          maxBytes = SimulatorAppRegistry.MAX_APK_BYTES,
          oidcAudience = publicUrl,
        ),
      ),
    )
  }

  // --- Lane 1: OIDC token exchange -----------------------------------------------------------

  post("$SIM_BUILDS_API/token") {
    val verifier =
      oidcVerifier
        ?: return@post call.problem(
          HttpStatusCode.ServiceUnavailable,
          "sim_builds_disabled",
          "OIDC build publishing is not configured on this server",
        )
    val bearer =
      call.request.headers[HttpHeaders.Authorization]
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.substring(7)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return@post call.problem(
          HttpStatusCode.Unauthorized,
          "sim_oidc_missing",
          "Authorization: Bearer <GitHub OIDC JWT> is required",
        )
    val raw =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCappedBytes(it, 16 * 1024L) } }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "sim_request_too_large",
          "body too large",
        )
    val req = runCatching {
      BUILD_JSON.decodeFromString(SimTokenRequestV1.serializer(), raw.decodeToString())
    }
      .getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "sim_token_request_invalid",
          "expected JSON {project, pr or branch, headSha, variant?}: ${it.message}",
        )
      }
    if ((req.pr == null) == (req.branch == null)) {
      return@post call.problem(
        HttpStatusCode.BadRequest,
        "sim_token_request_invalid",
        "name the build's pr or its branch, not both",
      )
    }
    if ((req.pr != null && req.pr <= 0) || !SHA_HEX.matches(req.headSha)) {
      return@post call.problem(
        HttpStatusCode.BadRequest,
        "sim_token_request_invalid",
        "pr must be positive and headSha must be a 40-char git commit SHA",
      )
    }
    if (req.branch != null && !SimulatorProjectConfig.isBranchName(req.branch)) {
      return@post call.problem(
        HttpStatusCode.BadRequest,
        "sim_token_request_invalid",
        "branch '${req.branch}' is not a branch name",
      )
    }
    if (req.variant != null && !SimulatorProjectConfig.isVariantName(req.variant)) {
      return@post call.problem(
        HttpStatusCode.BadRequest,
        "sim_build_variant_invalid",
        "variant must be a letter then up to 39 letters, digits, '_' or '-'",
      )
    }
    val parts = req.project.split('/', limit = 2)
    val project =
      if (parts.size == 2) withContext(Dispatchers.IO) { builds.getProject(parts[0], parts[1]) }
      else null
    if (project == null) {
      return@post call.problem(
        HttpStatusCode.Forbidden,
        "sim_project_unregistered",
        "project '${req.project}' is not registered on this server",
      )
    }
    if (req.branch != null && !project.config.allowsBranch(req.branch)) {
      return@post call.problem(
        HttpStatusCode.Forbidden,
        "sim_branch_forbidden",
        "branch '${req.branch}' is not one of ${project.project}'s branches " +
          "${project.config.branches}",
      )
    }
    val claims =
      when (
        val result =
          withContext(Dispatchers.IO) {
            verifier.verify(bearer, project.config, project.project, req.branch)
          }
      ) {
        is GithubOidcVerifier.Result.Ok -> result.claims
        is GithubOidcVerifier.Result.Rejected ->
          return@post call.problem(HttpStatusCode.Forbidden, "sim_oidc_rejected", result.reason)
      }

    // Live GitHub verification: actor permission and PR head SHA at exchange time.
    val gh =
      github
        ?: return@post call.problem(
          HttpStatusCode.ServiceUnavailable,
          "sim_github_app_unconfigured",
          "GitHub App credentials are required to verify publisher permissions and PR head SHA",
        )
    val actorPerm =
      withContext(Dispatchers.IO) { gh.repositoryPermission(parts[0], parts[1], claims.actor) }
    if (actorPerm == null || !actorPerm.meets(project.config.publishers)) {
      return@post call.problem(
        HttpStatusCode.Forbidden,
        "sim_publisher_forbidden",
        "@${claims.actor} does not hold '${project.config.publishers}' permission on ${project.project}",
      )
    }
    if (req.branch != null) {
      // A branch build: the branch's head at exchange time must be the commit that was built.
      when (val head = withContext(Dispatchers.IO) { gh.branch(parts[0], parts[1], req.branch) }) {
        is BranchLookup.Found ->
          if (!head.headSha.equals(req.headSha, ignoreCase = true)) {
            return@post call.problem(
              HttpStatusCode.Conflict,
              "sim_branch_head_moved",
              "${req.branch} moved from ${req.headSha.take(7)} to ${head.headSha.take(7)}; " +
                "its newer push publishes in its place",
            )
          }
        BranchLookup.Missing ->
          return@post call.problem(
            HttpStatusCode.NotFound,
            "sim_branch_unknown",
            "branch ${req.branch} was not found in ${project.project}",
          )
        BranchLookup.Unknown ->
          return@post call.problem(
            HttpStatusCode.ServiceUnavailable,
            "sim_github_unavailable",
            "GitHub could not confirm ${req.branch}'s head; try again",
          )
      }
      val issued =
        builds.issueUploadToken(
          project = project.project,
          pr = null,
          headSha = req.headSha.lowercase(),
          publisher = claims.actor,
          runUrl = claims.runUrl,
          branch = req.branch,
          variant = req.variant,
        )
      return@post call.json(
        HttpStatusCode.OK,
        BUILD_JSON.encodeToString(
          SimTokenResponseV1.serializer(),
          SimTokenResponseV1(
            token = issued.token,
            expiresIn = SimulatorBuildRegistry.UPLOAD_TOKEN_TTL_MILLIS / 1000L,
            project = project.project,
            branch = req.branch,
            variant = req.variant,
          ),
        ),
      )
    }
    val prNumber = req.pr!!
    val prInfo =
      withContext(Dispatchers.IO) { gh.pullRequest(parts[0], parts[1], prNumber) }
        ?: return@post call.problem(
          HttpStatusCode.NotFound,
          "sim_pr_unknown",
          "PR #${prNumber} was not found in ${project.project}",
        )
    if (!prInfo.state.equals("open", ignoreCase = true)) {
      return@post call.problem(
        HttpStatusCode.Conflict,
        "sim_pr_closed",
        "PR #${prNumber} is ${prInfo.state}; only open PRs may be published",
      )
    }
    if (prInfo.isFork && !project.config.allowForks) {
      return@post call.problem(
        HttpStatusCode.Forbidden,
        "sim_fork_pr_forbidden",
        "fork PRs are disabled for ${project.project}",
      )
    }
    if (!prInfo.headSha.equals(req.headSha, ignoreCase = true)) {
      return@post call.problem(
        HttpStatusCode.Conflict,
        "sim_pr_head_moved",
        "PR #${prNumber} head moved from ${req.headSha.take(7)} to ${prInfo.headSha.take(7)}; ask again",
      )
    }

    val issued =
      builds.issueUploadToken(
        project = project.project,
        pr = prNumber,
        headSha = prInfo.headSha,
        publisher = claims.actor,
        runUrl = claims.runUrl,
        variant = req.variant,
        prTitle = prInfo.title,
      )
    call.json(
      HttpStatusCode.OK,
      BUILD_JSON.encodeToString(
        SimTokenResponseV1.serializer(),
        SimTokenResponseV1(
          token = issued.token,
          expiresIn = SimulatorBuildRegistry.UPLOAD_TOKEN_TTL_MILLIS / 1000L,
          project = project.project,
          pr = prNumber,
          variant = req.variant,
        ),
      ),
    )
  }

  // --- Upload & list builds ------------------------------------------------------------------

  post("$SIM_BUILDS_API/builds") {
    // Checked before the upload token is spent, so a publisher can retry without the link.
    val startLink =
      SimulatorStartLink.parse(call.request.queryParameters["start"]).getOrElse {
        return@post call.problem(HttpStatusCode.BadRequest, "sim_start_invalid", "${it.message}")
      }
    val bearer =
      call.request.headers[HttpHeaders.Authorization]
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.substring(7)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    val (project, pr, headSha, publisher, runUrl, branch, variant, prTitle) =
      if (bearer != null && bearer.startsWith("cpsim_")) {
        val tok =
          builds.consumeUploadToken(bearer)
            ?: return@post call.problem(
              HttpStatusCode.Unauthorized,
              "sim_upload_token_invalid",
              "upload token is missing, expired, or already used",
            )
        val proj =
          withContext(Dispatchers.IO) { builds.getProject(tok.project) }
            ?: return@post call.problem(
              HttpStatusCode.NotFound,
              "sim_project_unknown",
              "project ${tok.project} is no longer registered",
            )
        UploadAuth(
          proj,
          tok.pr,
          tok.headSha,
          tok.publisher,
          tok.runUrl,
          tok.branch,
          tok.variant,
          tok.prTitle,
        )
      } else if (isOperator(call)) {
        val projParam = call.request.queryParameters["project"]?.trim().orEmpty()
        val parts = projParam.split('/', limit = 2)
        val proj =
          if (parts.size == 2) withContext(Dispatchers.IO) { builds.getProject(parts[0], parts[1]) }
          else null
        if (proj == null) {
          return@post call.problem(
            HttpStatusCode.BadRequest,
            "sim_project_unknown",
            "pass ?project=owner/repo for a registered project",
          )
        }
        UploadAuth(
          project = proj,
          pr = call.request.queryParameters["pr"]?.toIntOrNull(),
          headSha = call.request.queryParameters["headSha"]?.takeIf { SHA_HEX.matches(it) },
          publisher = "operator",
          runUrl = null,
          branch = call.request.queryParameters["branch"]?.trim()?.ifEmpty { null },
          variant = call.request.queryParameters["variant"]?.trim()?.ifEmpty { null },
        )
      } else {
        return@post call.problem(
          HttpStatusCode.Unauthorized,
          "sim_upload_unauthorized",
          "a cpsim_ upload token or operator admin token is required",
        )
      }

    val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (contentLength != null && contentLength > project.config.maxBuildBytes) {
      return@post call.problem(
        HttpStatusCode.PayloadTooLarge,
        "sim_build_too_large",
        "Content-Length ($contentLength) exceeds maxBuildBytes (${project.config.maxBuildBytes})",
      )
    }

    val requestedVisibility = call.request.queryParameters["visibility"]
    val created =
      withContext(Dispatchers.IO) {
        call.receiveStream().use { stream ->
          builds.createBuild(
            project = project,
            pr = pr,
            headSha = headSha,
            publisher = publisher,
            runUrl = runUrl,
            requestedVisibility = requestedVisibility,
            body = stream,
            startLink = startLink,
            branch = branch,
            variant = variant,
            prTitle = prTitle,
          )
        }
      }
    when (created) {
      is SimulatorBuildRegistry.CreateResult.Ok -> {
        val b = created.build
        call.json(
          HttpStatusCode.Created,
          BUILD_JSON.encodeToString(
            SimBuildCreatedV1.serializer(),
            SimBuildCreatedV1(
              buildId = b.buildId,
              url = buildUrl(b.buildId),
              project = b.project,
              pr = b.pr,
              headSha = b.headSha,
              publisher = b.publisher,
              modes = b.modes,
              totalBytes = b.totalBytes,
              sha256 = b.archiveSha256,
              visibility = b.visibility,
              expiresAtEpochMillis = b.expiresAtEpochMillis,
              expiresAt = Instant.ofEpochMilli(b.expiresAtEpochMillis).toString(),
              startLink = b.startLink,
              branch = b.branch,
              variant = b.variant,
              stableUrl = b.stablePath()?.let(::absolute),
            ),
          ),
        )
      }
      is SimulatorBuildRegistry.CreateResult.Invalid ->
        call.problem(HttpStatusCode.fromValue(created.status), created.code, created.reason)
    }
  }

  get("$SIM_BUILDS_API/builds") {
    val operator = isOperator(call)
    val login = signedInLogin(call)
    if (!operator && login == null) {
      return@get call.problem(
        HttpStatusCode.Unauthorized,
        "simulator_sign_in_required",
        "sign in to list builds",
      )
    }
    val query = call.request.queryParameters
    val projectFilter = query["project"]?.trim()?.takeIf { it.isNotEmpty() }
    val branchFilter = query["branch"]?.trim()?.takeIf { it.isNotEmpty() }
    val variantFilter = query["variant"]?.trim()?.takeIf { it.isNotEmpty() }
    val prFilter = query["pr"]?.trim()?.toIntOrNull()
    val visible =
      withContext(Dispatchers.IO) {
        builds
          .listLiveBuilds(projectFilter)
          .filter { branchFilter == null || it.branch == branchFilter }
          .filter { variantFilter == null || it.variant == variantFilter }
          .filter { prFilter == null || it.pr == prFilter }
          .filter { builds.canList(it, login, operator) }
      }
    call.json(
      HttpStatusCode.OK,
      BUILD_JSON.encodeToString(ListSerializer(SimulatorBuildRecord.serializer()), visible),
    )
  }

  // Whether opening the build's link boots at once or first converts its APKs. The publish
  // workflow polls this before posting the link on the PR. It answers only `ready`, which says
  // nothing about the build's contents, so it needs no sign-in.
  get("$SIM_BUILDS_API/builds/{buildId}/ready") {
    val buildId = call.parameters["buildId"].orEmpty()
    val ready =
      withContext(Dispatchers.IO) { buildReady(buildId) }
        ?: return@get call.problem(HttpStatusCode.NotFound, "sim_build_unknown", "no such build")
    call.json(HttpStatusCode.OK, buildJsonObject { put("ready", ready) }.toString())
  }

  delete("$SIM_BUILDS_API/builds/{buildId}") {
    val buildId = call.parameters["buildId"].orEmpty()
    val build =
      withContext(Dispatchers.IO) { builds.getBuild(buildId) }
        ?: return@delete call.problem(HttpStatusCode.NotFound, "sim_build_unknown", "no such build")
    val operator = isOperator(call)
    val login = signedInLogin(call)
    val allowed =
      operator ||
        (login != null &&
          (build.publisher.equals(login, ignoreCase = true) ||
            withContext(Dispatchers.IO) {
              val parts = build.project.split('/', limit = 2)
              val proj = builds.getProject(build.project)
              parts.size == 2 &&
                proj != null &&
                github
                  ?.repositoryPermission(parts[0], parts[1], login)
                  ?.meets(proj.config.publishers) == true
            }))
    if (!allowed) {
      return@delete call.problem(
        HttpStatusCode.Forbidden,
        "sim_build_delete_forbidden",
        "not allowed",
      )
    }
    withContext(Dispatchers.IO) { builds.expireBuild(buildId, "deleted") }
    call.respond(HttpStatusCode.NoContent)
  }

  // --- Start a session for a build -----------------------------------------------------------

  post("$SIM_BUILDS_API/builds/{buildId}/sessions") {
    val buildId = call.parameters["buildId"].orEmpty()
    val build =
      withContext(Dispatchers.IO) { builds.getBuild(buildId) }
        ?: return@post call.problem(HttpStatusCode.NotFound, "sim_build_unknown", "no such build")
    if (build.expired) {
      return@post call.problem(
        HttpStatusCode.Gone,
        "sim_build_expired",
        "this build expired (${build.expiredReason ?: "expired"}); ask a maintainer to publish again",
      )
    }
    val operator = isOperator(call)
    val account = signedInAccount(call)
    val login = account?.login
    val guestAccount = account?.takeIf { it.guest && !operator }
    if (!operator && login == null && build.visibility != "link") {
      return@post call.problem(
        HttpStatusCode.Unauthorized,
        "simulator_sign_in_required",
        "sign in to run ${build.label()}",
      )
    }
    val canView = withContext(Dispatchers.IO) { builds.canView(build, login, operator) }
    if (!canView) {
      return@post call.problem(
        HttpStatusCode.Forbidden,
        "sim_build_forbidden",
        "you do not have permission to run ${build.label()}",
      )
    }
    val project =
      withContext(Dispatchers.IO) { builds.getProject(build.project) }
        ?: return@post call.problem(
          HttpStatusCode.NotFound,
          "sim_project_unknown",
          "project ${build.project} is no longer registered",
        )
    val rawBody =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCappedBytes(it, 16 * 1024L) } }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "simulator_request_too_large",
          "body too large",
        )
    val request = runCatching {
      BUILD_JSON.decodeFromString(
        SimulatorStartRequestV1.serializer(),
        rawBody.decodeToString().ifBlank { "{}" },
      )
    }
      .getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_request_invalid",
          "invalid body",
        )
      }
    if (request.keep) {
      return@post call.problem(
        HttpStatusCode.UnprocessableEntity,
        "simulator_keep_refused",
        "app data is kept for a registered app's sessions, not a build's",
      )
    }
    // `?start=` on the build's link opens that screen instead of the one the PR named.
    val startLink =
      SimulatorStartLink.parse(request.start).getOrElse {
        return@post call.problem(HttpStatusCode.BadRequest, "sim_start_invalid", "${it.message}")
      } ?: build.startLink
    val asked =
      startDevices(request).getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_devices_invalid",
          "${it.message}",
        )
      }
    val mode =
      asked.mode
        ?: (request.mode?.let {
          SimulatorMode.of(it)
            ?: return@post call.problem(
              HttpStatusCode.BadRequest,
              "simulator_mode_unknown",
              "mode is one of ${SimulatorMode.entries.map { m -> m.id }}",
            )
        })
        ?: build.modes.firstNotNullOfOrNull { SimulatorMode.of(it) }
        ?: return@post call.problem(
          HttpStatusCode.UnprocessableEntity,
          "simulator_mode_unavailable",
          "build $buildId has no APK",
        )
    val apks =
      withContext(Dispatchers.IO) {
        mode.devices.associateWith { device -> builds.apkFile(buildId, device) }
      }
    if (apks.values.any { it == null }) {
      return@post call.problem(
        HttpStatusCode.UnprocessableEntity,
        "simulator_mode_unavailable",
        "build $buildId is missing an APK for ${mode.id}",
      )
    }
    if (guestAccount != null && simulator.guests?.admitStart(guestAccount.login) != true) {
      call.response.headers.append(HttpHeaders.RetryAfter, "600")
      return@post call.problem(
        HttpStatusCode.TooManyRequests,
        "simulator_rate_limited",
        "guests start at most ${simulator.guests?.policy?.startsPerHour ?: 0} sessions an hour; " +
          "try again later",
      )
    }
    val tier = withContext(Dispatchers.IO) { builds.sessionTier(build, login, operator) }
    val ownerKey = if (operator) "operator" else login?.let { "github:$it" }
    when (
      val started =
        withContext(Dispatchers.IO) {
            sessions.startBuild(
              build = build,
              project = project.config,
              mode = mode,
              apks = apks.mapValues { it.value!! },
              tier = tier,
              ownerKey = ownerKey,
              guest = guestAccount != null,
              setups = asked.setups,
              deferred = asked.deferred,
              startLink = startLink,
              backend = request.backend,
            )
          }
          .also { simulator.settleGuestStart(guestAccount, it) }
    ) {
      is SimulatorSessions.Started.Ok -> {
        val s = started.session
        call.json(
          HttpStatusCode.Created,
          BUILD_JSON.encodeToString(
            SimulatorStartedV1.serializer(),
            SimulatorStartedV1(
              sessionId = s.id,
              secret = s.secret,
              appId = s.appId,
              mode = s.mode.id,
              devices = s.devices.map { it.id },
              tier = s.tier.id,
              socketPath = "$SIMULATOR_API/sessions/${s.id}/ws",
              statusPath = "$SIMULATOR_API/sessions/${s.id}",
              commandPath = "$SIMULATOR_API/sessions/${s.id}/commands",
              screenshotPath = "$SIMULATOR_API/sessions/${s.id}/screenshot",
              expiresAtEpochMillis = s.deadlineMillis,
              version = s.version,
              pending = s.launch.deferred.map { it.id },
              backend = s.backend,
            ),
          ),
        )
      }
      is SimulatorSessions.Started.Invalid ->
        call.problem(HttpStatusCode.fromValue(started.status), started.code, started.reason)
      is SimulatorSessions.Started.Busy ->
        call.problem(HttpStatusCode.TooManyRequests, "simulator_busy", started.reason)
      is SimulatorSessions.Started.Unavailable ->
        call.problem(HttpStatusCode.ServiceUnavailable, started.code, started.reason)
    }
  }

  // --- Viewer page: /b/{buildId} -------------------------------------------------------------

  get("/b/{buildId}") {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    val buildId = call.parameters["buildId"].orEmpty()
    val build = withContext(Dispatchers.IO) { builds.getBuild(buildId) }
    if (build == null) {
      call.respondText(
        page(
          "Build not found",
          """<main class="sim page"><p class="message">No such build.</p></main>""",
        ),
        ContentType.Text.Html,
        HttpStatusCode.NotFound,
      )
      return@get
    }
    if (build.expired) {
      call.respondText(
        page("${build.label()} (expired)", simulatorBuildExpiredBody(build)),
        ContentType.Text.Html,
        HttpStatusCode.Gone,
      )
      return@get
    }
    val operator = isOperator(call)
    val login = signedInLogin(call)
    if (!operator && login == null && build.visibility != "link") {
      val returnPath = URLEncoder.encode("/b/$buildId", Charsets.UTF_8)
      val signInLink =
        signIn
          ?.let {
            """<p><a class="button primary" href="${it.startPath}?return=$returnPath">${html(it.label)}</a></p>"""
          }
          .orEmpty()
      call.respondText(
        page(
          "Sign in — ${build.label()}",
          """<main class="sim page"><header class="bar"><a class="muted" href="/">All apps</a><strong>${build.label()}</strong></header><p class="message">Sign in with GitHub to run this build.</p>$signInLink</main>""",
        ),
        ContentType.Text.Html,
        HttpStatusCode.Unauthorized,
      )
      return@get
    }
    val canView = withContext(Dispatchers.IO) { builds.canView(build, login, operator) }
    if (!canView) {
      call.respondText(
        page(
          "Access denied",
          """<main class="sim page"><header class="bar"><a class="muted" href="/">All apps</a><strong>${build.label()}</strong></header><p class="message">Your GitHub account does not have access to this build.</p></main>""",
        ),
        ContentType.Text.Html,
        HttpStatusCode.Forbidden,
      )
      return@get
    }
    call.respondText(
      page(
        build.label(),
        simulatorViewerBody(
          appId = "build:${build.buildId}",
          embed = false,
          allowedParents = emptyList(),
          sdks = withContext(Dispatchers.IO) { sessions.runtime.sdks() },
          backends = withContext(Dispatchers.IO) { sessions.runtime.backends() },
          automaticBackend =
            withContext(Dispatchers.IO) {
              sessions.choosesBackend(builds.getProject(build.project)?.config?.backend)
            },
          label = build.label(),
          modes = build.modes,
          signInPath = signIn?.startPath,
          startPath = "$SIM_BUILDS_API/builds/${build.buildId}/sessions",
          bannerHtml = simulatorBuildBanner(build, clock()),
          repository = build.project,
          packages = build.apks.map { it.packageName }.distinct(),
        ),
      ),
      ContentType.Text.Html,
      HttpStatusCode.OK,
    )
  }

  // --- Stable link: /p/{owner}/{repo}/{branch...} ------------------------------------------

  // A branch build's lasting address: it redirects to the newest live build of that branch (and
  // `?variant=`), so a link in a README or a bookmark follows every push. It answers only those who
  // may list the build, never a `link` build's secret id to someone without it, and says nothing
  // else: an unknown project, branch or variant and a forbidden one look the same.
  get("/p/{owner}/{repo}/{branch...}") {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    val owner = call.parameters["owner"].orEmpty()
    val repo = call.parameters["repo"].orEmpty()
    val branch = call.parameters.getAll("branch").orEmpty().joinToString("/")
    val variant = call.request.queryParameters["variant"]?.trim()?.ifEmpty { null }
    val project = SimulatorBuildRegistry.normalizeProject(owner, repo)
    val title = "$owner/$repo @$branch" + (variant?.let { " · $it" } ?: "")
    val operator = isOperator(call)
    val login = signedInLogin(call)
    if (!operator && login == null) {
      val here = call.request.local.uri
      val returnPath = URLEncoder.encode(here, Charsets.UTF_8)
      val signInLink =
        signIn
          ?.let {
            """<p><a class="button primary" href="${it.startPath}?return=$returnPath">${html(it.label)}</a></p>"""
          }
          .orEmpty()
      call.respondText(
        page(
          "Sign in — $title",
          """<main class="sim page"><header class="bar"><a class="muted" href="/">All apps</a><strong>${html(title)}</strong></header><p class="message">Sign in with GitHub to run this branch's newest build.</p>$signInLink</main>""",
        ),
        ContentType.Text.Html,
        HttpStatusCode.Unauthorized,
      )
      return@get
    }
    val build =
      if (project == null || !SimulatorProjectConfig.isBranchName(branch)) null
      else
        withContext(Dispatchers.IO) {
          builds.latestBranchBuild(project, branch, variant)?.takeIf {
            builds.canList(it, login, operator)
          }
        }
    if (build == null) {
      call.respondText(
        page(
          "No build — $title",
          """<main class="sim page"><header class="bar"><a class="muted" href="/">All apps</a><strong>${html(title)}</strong></header><p class="message">There is no build of this branch you can run. A push to it publishes one, if the project publishes this branch.</p></main>""",
        ),
        ContentType.Text.Html,
        HttpStatusCode.NotFound,
      )
      return@get
    }
    // `?start=` passes through, as on the build's own link.
    val start =
      call.request.queryParameters["start"]?.let {
        "?start=" + URLEncoder.encode(it, Charsets.UTF_8)
      }
    call.respondRedirect("/b/${build.buildId}" + start.orEmpty(), permanent = false)
  }

  // --- GitHub webhook: pull_request.closed, delete -------------------------------------------

  post("/github/webhook") {
    val secret =
      webhookSecret
        ?: return@post call.problem(
          HttpStatusCode.NotFound,
          "sim_webhook_disabled",
          "webhook not configured",
        )
    val sigHeader = call.request.headers["X-Hub-Signature-256"]
    val raw =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCappedBytes(it, 1024 * 1024L) } }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "sim_webhook_too_large",
          "payload too large",
        )
    if (sigHeader == null || !verifyGithubWebhookSignature(secret, raw, sigHeader)) {
      return@post call.problem(
        HttpStatusCode.Unauthorized,
        "sim_webhook_signature_invalid",
        "invalid signature",
      )
    }
    val event = call.request.headers["X-GitHub-Event"].orEmpty()
    if (event == "delete") {
      // A branch deleted: its branch builds end an hour later, as a closed PR's do.
      val payload =
        runCatching { Json.parseToJsonElement(raw.decodeToString()).jsonObject }.getOrNull()
          ?: return@post call.problem(
            HttpStatusCode.BadRequest,
            "sim_webhook_invalid",
            "invalid json",
          )
      val refType = (payload["ref_type"] as? JsonPrimitive)?.contentOrNull
      val ref = (payload["ref"] as? JsonPrimitive)?.contentOrNull
      val repoFullName =
        ((payload["repository"] as? JsonObject)?.get("full_name") as? JsonPrimitive)?.contentOrNull
      val updated =
        if (refType == "branch" && ref != null && repoFullName != null) {
          withContext(Dispatchers.IO) { builds.markBranchDeleted(repoFullName.lowercase(), ref) }
        } else 0
      call.json(HttpStatusCode.OK, buildJsonObject { put("updated", updated) }.toString())
      return@post
    }
    if (event != "pull_request") {
      call.json(HttpStatusCode.OK, """{"ignored":true}""")
      return@post
    }
    val payload =
      runCatching { Json.parseToJsonElement(raw.decodeToString()).jsonObject }.getOrNull()
        ?: return@post call.problem(
          HttpStatusCode.BadRequest,
          "sim_webhook_invalid",
          "invalid json",
        )
    val action = (payload["action"] as? JsonPrimitive)?.contentOrNull
    if (action != "closed") {
      call.json(HttpStatusCode.OK, """{"ignored":true}""")
      return@post
    }
    val repoFullName =
      ((payload["repository"] as? JsonObject)?.get("full_name") as? JsonPrimitive)?.contentOrNull
    val prObj = payload["pull_request"] as? JsonObject
    val prNumber = (prObj?.get("number") as? JsonPrimitive)?.intOrNull
    val closedAt =
      (prObj?.get("closed_at") as? JsonPrimitive)?.contentOrNull?.let {
        runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
      } ?: System.currentTimeMillis()
    val updated =
      if (repoFullName != null && prNumber != null) {
        withContext(Dispatchers.IO) { builds.markPrClosed(repoFullName, prNumber, closedAt) }
      } else 0
    call.json(HttpStatusCode.OK, buildJsonObject { put("updated", updated) }.toString())
  }
}

private data class UploadAuth(
  val project: SimulatorProjectV1,
  val pr: Int?,
  val headSha: String?,
  val publisher: String,
  val runUrl: String?,
  val branch: String? = null,
  val variant: String? = null,
  val prTitle: String? = null,
)

private val SHA_HEX = Regex("[0-9a-fA-F]{40}")

private fun readCappedBytes(stream: java.io.InputStream, maxBytes: Long): ByteArray? {
  val out = java.io.ByteArrayOutputStream()
  val buf = ByteArray(8192)
  var total = 0L
  while (true) {
    val n = stream.read(buf)
    if (n < 0) break
    total += n
    if (total > maxBytes) return null
    out.write(buf, 0, n)
  }
  return out.toByteArray()
}

internal fun verifyGithubWebhookSignature(
  secret: String,
  payload: ByteArray,
  signatureHeader: String,
): Boolean {
  if (!signatureHeader.startsWith("sha256=")) return false
  val mac =
    Mac.getInstance("HmacSHA256").apply {
      init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    }
  val expected = "sha256=" + mac.doFinal(payload).joinToString("") { "%02x".format(it) }
  return MessageDigest.isEqual(
    expected.toByteArray(Charsets.US_ASCII),
    signatureHeader.toByteArray(Charsets.US_ASCII),
  )
}

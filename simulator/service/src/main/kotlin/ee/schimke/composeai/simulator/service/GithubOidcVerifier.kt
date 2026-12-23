package ee.schimke.composeai.simulator.service

import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Verified claims from a GitHub Actions OIDC JWT ([GithubOidcVerifier]). Every security check
 * (signature, issuer, audience, expiry, replay `jti`, repository/owner IDs, default-branch workflow
 * ref, reusable workflow ref, environment, runner environment, first attempt) has passed before
 * this value is constructed.
 */
data class VerifiedOidcClaims(
  val jti: String,
  val repository: String,
  val repositoryId: Long,
  val ownerId: Long,
  val actor: String,
  val actorId: Long?,
  val eventName: String,
  val workflowRef: String,
  val jobWorkflowRef: String,
  val jobWorkflowSha: String?,
  val environment: String?,
  val runId: String?,
  val runUrl: String?,
  val expiresAtEpochSeconds: Long,
)

/**
 * Verifies GitHub Actions OIDC RS256 JWTs for `POST /api/sim/v1/token`.
 *
 * Uses standard JCA (`SHA256withRSA`) against GitHub's JWKS endpoint with no external JWT library,
 * keeping `:simulator-service` free of extra runtime dependencies.
 */
class GithubOidcVerifier(
  private val expectedAudience: String,
  private val expectedIssuer: String = GITHUB_OIDC_ISSUER,
  /**
   * Allowed prefixes for `job_workflow_ref` when calling a reusable workflow from another
   * repository (for example
   * `yschimke/android-simulator/.github/workflows/sim-publish.yml@refs/tags/v`).
   */
  private val allowedReusableWorkflowPrefixes: List<String> = DEFAULT_REUSABLE_WORKFLOW_PREFIXES,
  /**
   * Optional pinned commit SHAs for reusable workflows (`job_workflow_sha`). Empty skips SHA pin.
   */
  private val allowedReusableWorkflowShas: Set<String> = emptySet(),
  private val jwksFetcher: () -> String = { fetchJwks(GITHUB_OIDC_JWKS_URL) },
  private val clock: () -> Long = System::currentTimeMillis,
) {
  sealed interface Result {
    data class Ok(val claims: VerifiedOidcClaims) : Result

    data class Rejected(val reason: String) : Result
  }

  private val jwksLock = Any()
  @Volatile private var cachedKeys: Map<String, PublicKey> = emptyMap()
  @Volatile private var jwksFetchedAtMillis: Long = 0L

  /** Remembered `jti` -> `exp` epoch seconds so an OIDC token replays at most once. */
  private val seenJtis = ConcurrentHashMap<String, Long>()

  /**
   * Verifies [jwt] structurally, cryptographically, and against [project]'s policy.
   *
   * Does not mark `jti` as consumed until every check passes, except when all checks pass (in which
   * case a second call with the same `jti` is rejected as a replay).
   */
  fun verify(
    jwt: String,
    project: SimulatorProjectConfig,
    projectName: String,
    /**
     * The branch a branch build is of, or null for a PR build. A branch build may also come from a
     * `push` to that branch, running the workflow as that branch defines it (see
     * [SimulatorProjectConfig.branches]), and from the project's branch environment.
     */
    branch: String? = null,
  ): Result {
    val parts = jwt.trim().split('.')
    if (parts.size != 3) return Result.Rejected("OIDC token is not a three-part JWT")
    val headerJson =
      decodeJsonObject(parts[0]) ?: return Result.Rejected("OIDC token header is not valid JSON")
    val payloadJson =
      decodeJsonObject(parts[1]) ?: return Result.Rejected("OIDC token payload is not valid JSON")
    val signatureBytes =
      decodeBase64Url(parts[2]) ?: return Result.Rejected("OIDC token signature is not base64url")

    val alg = headerJson.string("alg")
    if (alg != "RS256")
      return Result.Rejected("OIDC token alg must be RS256, not ${alg ?: "missing"}")
    val kid = headerJson.string("kid") ?: return Result.Rejected("OIDC token header is missing kid")

    val publicKey = resolveKey(kid) ?: return Result.Rejected("unknown OIDC signing key '$kid'")
    val signingInput = "${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII)
    val verified = runCatching {
      Signature.getInstance("SHA256withRSA").run {
        initVerify(publicKey)
        update(signingInput)
        verify(signatureBytes)
      }
    }
      .getOrDefault(false)
    if (!verified) return Result.Rejected("OIDC token signature verification failed")

    val nowSec = clock() / 1000L
    val iss = payloadJson.string("iss")
    if (iss != expectedIssuer) {
      return Result.Rejected("OIDC issuer '$iss' does not match '$expectedIssuer'")
    }
    if (!matchesAudience(payloadJson["aud"], expectedAudience)) {
      return Result.Rejected("OIDC audience does not match '$expectedAudience'")
    }
    val exp = payloadJson.long("exp") ?: return Result.Rejected("OIDC token is missing exp")
    if (nowSec > exp + CLOCK_SKEW_SECONDS) return Result.Rejected("OIDC token has expired")
    val nbf = payloadJson.long("nbf")
    if (nbf != null && nowSec + CLOCK_SKEW_SECONDS < nbf) {
      return Result.Rejected("OIDC token is not valid yet (nbf)")
    }
    val iat = payloadJson.long("iat")
    if (iat != null && iat > nowSec + CLOCK_SKEW_SECONDS) {
      return Result.Rejected("OIDC token iat is in the future")
    }
    val jti = payloadJson.string("jti") ?: return Result.Rejected("OIDC token is missing jti")

    val repoId =
      payloadJson.long("repository_id")
        ?: return Result.Rejected("OIDC token is missing repository_id")
    val ownerId =
      payloadJson.long("repository_owner_id")
        ?: return Result.Rejected("OIDC token is missing repository_owner_id")
    // An owner's default pins the owner only; workflow_ref, below, ties the token to projectName.
    val repositoryMatches =
      project.repositoryId == SimulatorProjectConfig.ANY_REPOSITORY ||
        repoId == project.repositoryId
    if (!repositoryMatches || ownerId != project.ownerId) {
      return Result.Rejected(
        "OIDC repository_id/owner_id ($repoId/$ownerId) do not match project $projectName",
      )
    }

    val eventName = payloadJson.string("event_name") ?: ""
    val allowedEvents = if (branch == null) ALLOWED_EVENTS else ALLOWED_BRANCH_EVENTS
    if (eventName !in allowedEvents) {
      return Result.Rejected(
        "OIDC event_name '$eventName' is not allowed (must be one of $allowedEvents)",
      )
    }

    val runAttempt =
      payloadJson.string("run_attempt") ?: payloadJson.long("run_attempt")?.toString()
    if (runAttempt != "1") {
      return Result.Rejected("OIDC run_attempt must be 1 (re-runs are refused), got '$runAttempt'")
    }

    val runnerEnv = payloadJson.string("runner_environment")
    if (runnerEnv != "github-hosted") {
      return Result.Rejected("OIDC runner_environment must be github-hosted, got '$runnerEnv'")
    }

    val environment = payloadJson.string("environment")
    val expectedEnvironment =
      if (branch == null) project.publishEnvironment else project.branchEnvironment()
    if (expectedEnvironment.isNotBlank() && environment != expectedEnvironment) {
      return Result.Rejected(
        "OIDC environment '${environment ?: ""}' does not match '$expectedEnvironment'",
      )
    }

    // The workflow as the default branch defines it; for a branch build pushed to, also as that
    // branch defines it, and then only from a push of that very branch.
    val defaultSuffix = "/${project.publishWorkflow}@refs/heads/${project.defaultBranch}"
    val acceptedSuffixes = buildList {
      add(defaultSuffix)
      if (branch != null && eventName == "push") {
        if (payloadJson.string("ref") != "refs/heads/$branch") {
          return Result.Rejected(
            "OIDC ref '${payloadJson.string("ref") ?: ""}' is not refs/heads/$branch",
          )
        }
        add("/${project.publishWorkflow}@refs/heads/$branch")
      }
    }
    val expectedWorkflowRef = "$projectName${acceptedSuffixes.last()}"
    val workflowRef = payloadJson.string("workflow_ref")
    if (
      workflowRef == null ||
        acceptedSuffixes.none { matchesProjectWorkflowRef(workflowRef, projectName, it) }
    ) {
      return Result.Rejected(
        "OIDC workflow_ref '${workflowRef ?: ""}' does not match '$expectedWorkflowRef'",
      )
    }

    // An absent job_workflow_ref is read as workflow_ref (whose check above stays mandatory).
    val jobWorkflowRef = payloadJson.string("job_workflow_ref") ?: workflowRef
    val jobWorkflowSha = payloadJson.string("job_workflow_sha")
    val usesOwnWorkflow = acceptedSuffixes.any {
      matchesProjectWorkflowRef(jobWorkflowRef, projectName, it)
    }
    val usesAllowedReusable = allowedReusableWorkflowPrefixes.any { prefix ->
      jobWorkflowRef.startsWith(prefix)
    }
    if (!usesOwnWorkflow && !usesAllowedReusable) {
      return Result.Rejected("OIDC job_workflow_ref '$jobWorkflowRef' is not allowed")
    }
    if (usesAllowedReusable && allowedReusableWorkflowShas.isNotEmpty()) {
      if (jobWorkflowSha == null || jobWorkflowSha !in allowedReusableWorkflowShas) {
        return Result.Rejected("OIDC job_workflow_sha '${jobWorkflowSha ?: ""}' is not pinned")
      }
    }

    val actor =
      payloadJson.string("actor")?.takeIf { it.isNotBlank() }
        ?: return Result.Rejected("OIDC token is missing actor")
    val actorId = payloadJson.long("actor_id")
    val repository = payloadJson.string("repository") ?: projectName
    val runId = payloadJson.string("run_id") ?: payloadJson.long("run_id")?.toString()
    val runUrl = runId?.let { "https://github.com/$repository/actions/runs/$it" }

    // Replay protection: consume jti once every check above has succeeded.
    pruneSeenJtis(nowSec)
    val previous = seenJtis.putIfAbsent(jti, exp)
    if (previous != null) return Result.Rejected("OIDC token jti has already been used")

    return Result.Ok(
      VerifiedOidcClaims(
        jti = jti,
        repository = repository,
        repositoryId = repoId,
        ownerId = ownerId,
        actor = actor,
        actorId = actorId,
        eventName = eventName,
        workflowRef = workflowRef,
        jobWorkflowRef = jobWorkflowRef,
        jobWorkflowSha = jobWorkflowSha,
        environment = environment,
        runId = runId,
        runUrl = runUrl,
        expiresAtEpochSeconds = exp,
      ),
    )
  }

  private fun pruneSeenJtis(nowSec: Long) {
    seenJtis.entries.removeIf { (_, exp) -> exp + CLOCK_SKEW_SECONDS < nowSec }
  }

  private fun resolveKey(kid: String): PublicKey? {
    cachedKeys[kid]?.let {
      return it
    }
    synchronized(jwksLock) {
      cachedKeys[kid]?.let {
        return it
      }
      val now = clock()
      if (cachedKeys.isNotEmpty() && now - jwksFetchedAtMillis < MIN_JWKS_REFRESH_MILLIS) {
        return null
      }
      val fetched = runCatching { parseJwks(jwksFetcher()) }.getOrNull() ?: return null
      cachedKeys = fetched
      jwksFetchedAtMillis = now
      return fetched[kid]
    }
  }

  companion object {
    const val GITHUB_OIDC_ISSUER = "https://token.actions.githubusercontent.com"
    const val GITHUB_OIDC_JWKS_URL = "https://token.actions.githubusercontent.com/.well-known/jwks"
    const val CLOCK_SKEW_SECONDS = 60L
    const val MIN_JWKS_REFRESH_MILLIS = 30_000L

    val ALLOWED_EVENTS = setOf("workflow_dispatch", "issue_comment")

    /** A branch build's: dispatched from the default branch, or a push to the branch itself. */
    val ALLOWED_BRANCH_EVENTS = setOf("workflow_dispatch", "push")

    val DEFAULT_REUSABLE_WORKFLOW_PREFIXES =
      listOf("yschimke/android-simulator/.github/workflows/sim-publish.yml@refs/tags/v")

    private val http: HttpClient =
      HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    internal fun fetchJwks(url: String): String {
      val response =
        http.send(
          HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofSeconds(15))
            .header("Accept", "application/json")
            .GET()
            .build(),
          HttpResponse.BodyHandlers.ofString(),
        )
      check(response.statusCode() == 200) { "JWKS fetch returned ${response.statusCode()}" }
      return response.body()
    }

    internal fun parseJwks(json: String): Map<String, PublicKey> {
      val root = Json.parseToJsonElement(json).jsonObject
      val keys = root["keys"]?.jsonArray ?: return emptyMap()
      val keyFactory = KeyFactory.getInstance("RSA")
      val result = LinkedHashMap<String, PublicKey>()
      for (entry in keys) {
        val obj = entry as? JsonObject ?: continue
        if (obj.string("kty") != "RSA") continue
        val kid = obj.string("kid") ?: continue
        val n = obj.string("n")?.let(::decodeBase64Url) ?: continue
        val e = obj.string("e")?.let(::decodeBase64Url) ?: continue
        val spec = RSAPublicKeySpec(BigInteger(1, n), BigInteger(1, e))
        runCatching { keyFactory.generatePublic(spec) }.getOrNull()?.let { result[kid] = it }
      }
      return result
    }

    private fun decodeBase64Url(encoded: String): ByteArray? = runCatching {
      Base64.getUrlDecoder().decode(encoded)
    }
      .getOrNull()

    private fun decodeJsonObject(encoded: String): JsonObject? {
      val bytes = decodeBase64Url(encoded) ?: return null
      return runCatching { Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject }
        .getOrNull()
    }

    private fun matchesProjectWorkflowRef(
      actual: String,
      expectedProject: String,
      expectedSuffix: String,
    ): Boolean {
      if (actual.length != expectedProject.length + expectedSuffix.length) return false
      return actual.regionMatches(
        0,
        expectedProject,
        0,
        expectedProject.length,
        ignoreCase = true,
      ) &&
        actual.regionMatches(
          expectedProject.length,
          expectedSuffix,
          0,
          expectedSuffix.length,
          ignoreCase = false,
        )
    }

    private fun matchesAudience(aud: Any?, expected: String): Boolean =
      when (aud) {
        is JsonPrimitive -> aud.contentOrNull == expected
        is JsonArray -> aud.any { (it as? JsonPrimitive)?.contentOrNull == expected }
        else -> false
      }

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.long(key: String): Long? {
      val p = this[key] as? JsonPrimitive ?: return null
      return p.longOrNull ?: p.contentOrNull?.toLongOrNull()
    }
  }
}

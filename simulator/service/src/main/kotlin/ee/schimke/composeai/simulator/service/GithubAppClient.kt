package ee.schimke.composeai.simulator.service

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Repository permission level as reported by GitHub's collaborator permission API. */
enum class RepoPermission(val id: String, val rank: Int) {
  NONE("none", 0),
  READ("read", 1),
  WRITE("write", 2),
  MAINTAIN("maintain", 3),
  ADMIN("admin", 4);

  fun meets(required: String): Boolean {
    val needed = of(required) ?: return false
    return rank >= needed.rank
  }

  companion object {
    fun of(raw: String?): RepoPermission? =
      when (raw?.trim()?.lowercase()) {
        "admin" -> ADMIN
        "maintain" -> MAINTAIN
        "write",
        "push" -> WRITE
        "read",
        "triage",
        "pull" -> READ
        "none" -> NONE
        else -> null
      }
  }
}

/** Live pull request metadata read from GitHub at token-exchange or sweep time. */
data class PullRequestInfo(
  val number: Int,
  val state: String,
  val headSha: String,
  val closedAtEpochMillis: Long?,
  val isFork: Boolean,
  val title: String? = null,
  val htmlUrl: String? = null,
)

/** A branch as GitHub reports it: its head, gone, or not known right now. */
sealed interface BranchLookup {
  data class Found(val headSha: String) : BranchLookup

  /** GitHub answered 404: the branch (or the App's access to the repository) is gone. */
  data object Missing : BranchLookup

  /** GitHub could not be asked, or answered something else: decide nothing on it. */
  data object Unknown : BranchLookup
}

/**
 * Live GitHub queries used by PR build publishing: checking who may publish or view a build,
 * confirming a PR's head SHA at token-exchange time, and sweeping closed/merged PRs.
 */
interface SimulatorGithubClient {
  /** Returns [login]'s permission on `owner/repo`, or null when GitHub could not be reached. */
  fun repositoryPermission(owner: String, repo: String, login: String): RepoPermission?

  /** Returns live PR metadata for `owner/repo#number`, or null when missing/unreachable. */
  fun pullRequest(owner: String, repo: String, number: Int): PullRequestInfo?

  /** [branch] of `owner/repo` and its head commit, for a branch build's token and sweep. */
  fun branch(owner: String, repo: String, branch: String): BranchLookup = BranchLookup.Unknown
}

/**
 * GitHub App installation client using only standard JDK crypto (`RS256` App JWT -> installation
 * access token). Supports both PKCS#1 (`BEGIN RSA PRIVATE KEY`, GitHub's default download format)
 * and PKCS#8 (`BEGIN PRIVATE KEY`) PEM keys.
 */
class GithubAppClient(
  private val appId: String,
  privateKeyPem: String,
  private val githubApi: String = "https://api.github.com",
  private val permissionCacheMillis: Long = 5 * 60_000L,
  private val clock: () -> Long = System::currentTimeMillis,
  private val http: HttpClient =
    HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build(),
) : SimulatorGithubClient {
  private val privateKey: PrivateKey = parseRsaPrivateKey(privateKeyPem)

  private data class CachedToken(val token: String, val expiresAtMillis: Long)

  private data class CachedPermission(val permission: RepoPermission, val expiresAtMillis: Long)

  private val installationTokens = ConcurrentHashMap<String, CachedToken>()
  private val permissionCache = ConcurrentHashMap<String, CachedPermission>()

  override fun repositoryPermission(owner: String, repo: String, login: String): RepoPermission? {
    val key = "${owner.lowercase()}/${repo.lowercase()}:${login.lowercase()}"
    val now = clock()
    permissionCache[key]
      ?.takeIf { it.expiresAtMillis > now }
      ?.let {
        return it.permission
      }
    val token = installationToken(owner, repo) ?: return null
    val encodedLogin = URLEncoder.encode(login, Charsets.UTF_8)
    val response =
      get("/repos/$owner/$repo/collaborators/$encodedLogin/permission", token) ?: return null
    val perm =
      when (response.statusCode()) {
        200 -> {
          val obj =
            runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
              ?: return null
          // Prefer `role_name` (which distinguishes `maintain` from `write`), fall back to
          // `permission`.
          val roleName = (obj["role_name"] as? JsonPrimitive)?.contentOrNull
          val permission = (obj["permission"] as? JsonPrimitive)?.contentOrNull
          RepoPermission.of(roleName) ?: RepoPermission.of(permission) ?: RepoPermission.NONE
        }
        404 -> RepoPermission.NONE
        else -> return null
      }
    permissionCache[key] = CachedPermission(perm, now + permissionCacheMillis)
    return perm
  }

  override fun pullRequest(owner: String, repo: String, number: Int): PullRequestInfo? {
    val token = installationToken(owner, repo) ?: return null
    val response = get("/repos/$owner/$repo/pulls/$number", token) ?: return null
    if (response.statusCode() != 200) return null
    val obj =
      runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull() ?: return null
    val state = (obj["state"] as? JsonPrimitive)?.contentOrNull ?: return null
    val head = obj["head"] as? JsonObject ?: return null
    val headSha = (head["sha"] as? JsonPrimitive)?.contentOrNull ?: return null
    val headRepo = (head["repo"] as? JsonObject)?.get("full_name") as? JsonPrimitive
    val baseRepo =
      ((obj["base"] as? JsonObject)?.get("repo") as? JsonObject)?.get("full_name") as? JsonPrimitive
    val isFork =
      headRepo?.contentOrNull == null ||
        baseRepo?.contentOrNull == null ||
        !headRepo.contentOrNull.equals(baseRepo.contentOrNull, ignoreCase = true)
    val closedAt =
      (obj["closed_at"] as? JsonPrimitive)?.contentOrNull?.let {
        runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
      }
    return PullRequestInfo(
      number = number,
      state = state,
      headSha = headSha,
      closedAtEpochMillis = closedAt,
      isFork = isFork,
      title = (obj["title"] as? JsonPrimitive)?.contentOrNull,
      htmlUrl = (obj["html_url"] as? JsonPrimitive)?.contentOrNull,
    )
  }

  override fun branch(owner: String, repo: String, branch: String): BranchLookup {
    val token = installationToken(owner, repo) ?: return BranchLookup.Unknown
    val encoded = URLEncoder.encode(branch, Charsets.UTF_8)
    val response =
      get("/repos/$owner/$repo/branches/$encoded", token) ?: return BranchLookup.Unknown
    return when (response.statusCode()) {
      200 -> {
        val obj =
          runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
            ?: return BranchLookup.Unknown
        val sha =
          ((obj["commit"] as? JsonObject)?.get("sha") as? JsonPrimitive)?.contentOrNull
            ?: return BranchLookup.Unknown
        BranchLookup.Found(sha)
      }
      404 -> BranchLookup.Missing
      else -> BranchLookup.Unknown
    }
  }

  private fun installationToken(owner: String, repo: String): String? {
    val repoKey = "${owner.lowercase()}/${repo.lowercase()}"
    val now = clock()
    installationTokens[repoKey]
      ?.takeIf { it.expiresAtMillis - TOKEN_REFRESH_MARGIN_MILLIS > now }
      ?.let {
        return it.token
      }
    val jwt = signAppJwt(now)
    val instResp = get("/repos/$owner/$repo/installation", jwt) ?: return null
    if (instResp.statusCode() != 200) return null
    val instObj =
      runCatching { Json.parseToJsonElement(instResp.body()).jsonObject }.getOrNull() ?: return null
    val installationId = (instObj["id"] as? JsonPrimitive)?.longOrNull ?: return null
    val tokenResp =
      runCatching {
        http.send(
          HttpRequest.newBuilder(URI("$githubApi/app/installations/$installationId/access_tokens"))
            .timeout(TIMEOUT)
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $jwt")
            .header("User-Agent", "android-simulator-service")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
          HttpResponse.BodyHandlers.ofString(),
        )
      }
        .getOrNull() ?: return null
    if (tokenResp.statusCode() !in 200..299) return null
    val tokenObj =
      runCatching { Json.parseToJsonElement(tokenResp.body()).jsonObject }.getOrNull()
        ?: return null
    val token = (tokenObj["token"] as? JsonPrimitive)?.contentOrNull ?: return null
    val expiresAt =
      (tokenObj["expires_at"] as? JsonPrimitive)?.contentOrNull?.let {
        runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
      } ?: (now + 50 * 60_000L)
    installationTokens[repoKey] = CachedToken(token, expiresAt)
    return token
  }

  private fun get(path: String, bearer: String): HttpResponse<String>? = runCatching {
    http.send(
      HttpRequest.newBuilder(URI("$githubApi$path"))
        .timeout(TIMEOUT)
        .header("Accept", "application/vnd.github+json")
        .header("Authorization", "Bearer $bearer")
        .header("User-Agent", "android-simulator-service")
        .GET()
        .build(),
      HttpResponse.BodyHandlers.ofString(),
    )
  }
    .getOrNull()

  internal fun signAppJwt(nowMillis: Long = clock()): String {
    val nowSec = nowMillis / 1000L
    val header =
      b64Url(
        buildJsonObject {
            put("alg", "RS256")
            put("typ", "JWT")
          }
          .toString()
          .toByteArray(Charsets.UTF_8),
      )
    val payload =
      b64Url(
        buildJsonObject {
            put("iat", nowSec - 60L)
            put("exp", nowSec + 540L)
            put("iss", appId)
          }
          .toString()
          .toByteArray(Charsets.UTF_8),
      )
    val signingInput = "$header.$payload"
    val sig =
      Signature.getInstance("SHA256withRSA").run {
        initSign(privateKey)
        update(signingInput.toByteArray(Charsets.US_ASCII))
        sign()
      }
    return "$signingInput.${b64Url(sig)}"
  }

  companion object {
    private val TIMEOUT = Duration.ofSeconds(15)
    private const val TOKEN_REFRESH_MARGIN_MILLIS = 5 * 60_000L

    private fun b64Url(bytes: ByteArray): String =
      Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    internal fun parseRsaPrivateKey(pem: String): PrivateKey {
      val trimmed = pem.trim()
      val isPkcs1 = trimmed.contains("BEGIN RSA PRIVATE KEY")
      val base64 =
        trimmed
          .lineSequence()
          .filter { !it.startsWith("-----") }
          .joinToString("")
          .replace(Regex("\\s+"), "")
      val der = Base64.getDecoder().decode(base64)
      val pkcs8 = if (isPkcs1) wrapPkcs1InPkcs8(der) else der
      return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
    }

    /** Wraps an ASN.1 PKCS#1 RSAPrivateKey DER sequence inside a PKCS#8 PrivateKeyInfo. */
    private fun wrapPkcs1InPkcs8(pkcs1: ByteArray): ByteArray {
      // Version (INTEGER 0) + AlgorithmIdentifier (rsaEncryption OID + NULL)
      val algId =
        byteArrayOf(
          0x02,
          0x01,
          0x00, // INTEGER 0
          0x30,
          0x0D, // SEQUENCE (13 bytes)
          0x06,
          0x09,
          0x2A,
          0x86.toByte(),
          0x48,
          0x86.toByte(),
          0xF7.toByte(),
          0x0D,
          0x01,
          0x01,
          0x01, // 1.2.840.113549.1.1.1
          0x05,
          0x00, // NULL
        )
      val octetString = byteArrayOf(0x04) + derLength(pkcs1.size) + pkcs1
      val inner = algId + octetString
      return byteArrayOf(0x30) + derLength(inner.size) + inner
    }

    private fun derLength(len: Int): ByteArray =
      when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
        len < 0x10000 -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
        else ->
          byteArrayOf(
            0x83.toByte(),
            (len shr 16).toByte(),
            (len shr 8).toByte(),
            len.toByte(),
          )
      }
  }
}

package ee.schimke.composeai.simulator.service

import java.io.File
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Operator-registered project policy for PR build publishing (`PUT
 * /admin/sim/projects/{owner}/{repo}`).
 *
 * Pinning [repositoryId] and [ownerId] ensures a deleted-and-recreated or transferred repository
 * never inherits publishing rights. An owner's default ([SimulatorOwnerV1]) has no [repositoryId].
 */
@Serializable
data class SimulatorProjectConfig(
  val repositoryId: Long = ANY_REPOSITORY,
  val ownerId: Long,
  val defaultBranch: String = "main",
  val publishWorkflow: String = ".github/workflows/sim-publish.yml",
  val publishEnvironment: String = "sim-publish",
  /**
   * Minimum repository role allowed to publish: `"maintain"` (default), `"admin"`, or `"write"`
   * (for a repository owned by a personal account, whose collaborators can hold only write).
   */
  val publishers: String = "maintain",
  /**
   * Maximum visibility a build of this project may request: `"private"`, `"write"`, `"read"`, or
   * `"link"`.
   */
  val viewers: String = "write",
  /** Whether `"link"` visibility is allowed on this project (off by default). */
  val allowPublicLinks: Boolean = false,
  /** Whether fork PRs may be published (off by default while co-hosted). */
  val allowForks: Boolean = false,
  val maxLiveBuilds: Int = 10,
  val maxBuildBytes: Long = SimulatorAppRegistry.MAX_APK_BYTES,
  val hardTtlDays: Int = 14,
  val network: String = "offline",
  val allowHosts: List<String> = emptyList(),
  /**
   * `--launcher`, as [SimulatorAppConfig.launcher]: the system UI around the app, on by default.
   */
  val launcher: Boolean = true,
  val maxSessionMinutes: Int = 15,
  val fixture: JsonObject? = null,
  val responders: JsonArray? = null,
  /**
   * As [SimulatorAppConfig.builtInFirebaseAuth]: the builds' Firebase Auth starts on the
   * simulator's own Auth emulator, which an app that signs in with Google through Firebase needs.
   */
  val builtInFirebaseAuth: Boolean = true,
  /**
   * Branches whose builds may be published as **branch builds**: long-lived, reached at a stable
   * link (`/p/{owner}/{repo}/{branch}`), replaced by the next push and ended when the branch is
   * deleted. Exact names, or a prefix ending in `*`, such as `release/` then `*`. Empty: no branch
   * builds. List only protected branches: a push to one runs that branch's copy of
   * [publishWorkflow].
   */
  val branches: List<String> = emptyList(),
  /** How long a branch build lives when no newer push replaces it: 1..[MAX_BRANCH_TTL_DAYS]. */
  val branchTtlDays: Int = 30,
  /**
   * The environment a branch build's publish job runs in; null is [publishEnvironment]. A separate
   * one lets pushes to the listed branches publish without the reviewers' click a PR build needs.
   */
  val branchPublishEnvironment: String? = null,
  /** As [SimulatorAppConfig.backend], for the project's builds. */
  val backend: String? = null,
) {
  /** Whether [branch] is one of [branches]. */
  fun allowsBranch(branch: String): Boolean =
    isBranchName(branch) &&
      branches.any { pattern ->
        if (pattern.endsWith("*")) branch.startsWith(pattern.dropLast(1)) else branch == pattern
      }

  /** The environment a branch build's OIDC token must come from. */
  fun branchEnvironment(): String = branchPublishEnvironment ?: publishEnvironment

  fun problem(): String? {
    if (repositoryId <= 0) return "repositoryId must be a positive GitHub repository ID"
    return policyProblem()
  }

  /** What is wrong with this as an owner's default, for every repository of [ownerId]. */
  fun ownerProblem(): String? {
    if (repositoryId != ANY_REPOSITORY) return "an owner's default takes no repositoryId"
    return policyProblem()
  }

  private fun policyProblem(): String? {
    if (ownerId <= 0) return "ownerId must be a positive GitHub owner ID"
    if (defaultBranch.isBlank() || defaultBranch.any { it.isWhitespace() }) {
      return "defaultBranch must be a non-empty branch name"
    }
    if (!publishWorkflow.startsWith(".github/workflows/") || publishWorkflow.contains("..")) {
      return "publishWorkflow must be a path under .github/workflows/"
    }
    if (publishEnvironment.length > 100) return "publishEnvironment is too long"
    if (publishers !in PUBLISHER_ROLES) return "publishers must be one of $PUBLISHER_ROLES"
    if (viewers !in VISIBILITIES) return "viewers must be one of $VISIBILITIES"
    if (maxLiveBuilds !in 1..100) return "maxLiveBuilds must be 1..100"
    if (maxBuildBytes !in 1L..SimulatorAppRegistry.MAX_APK_BYTES) {
      return "maxBuildBytes must be 1..${SimulatorAppRegistry.MAX_APK_BYTES}"
    }
    if (hardTtlDays !in 1..30) return "hardTtlDays must be 1..30"
    if (backend != null && backend !in SimulatorBackends.DEFAULTS) {
      return "backend must be one of ${SimulatorBackends.DEFAULTS}"
    }
    if (network !in SimulatorAppConfig.NETWORK_MODES) {
      return "network must be one of ${SimulatorAppConfig.NETWORK_MODES}"
    }
    if (allowHosts.size > SimulatorAppConfig.MAX_ALLOW_HOSTS) {
      return "allowHosts lists more than ${SimulatorAppConfig.MAX_ALLOW_HOSTS} hosts"
    }
    allowHosts
      .firstOrNull {
        !SimulatorAppConfig.ALLOW_HOST.matches(it) ||
          it.substringAfterLast('.').none(Char::isLetter)
      }
      ?.let {
        return "allowHosts entry '$it' is not a lower-case host name"
      }
    if (allowHosts.isNotEmpty() && network == "offline") {
      return "allowHosts needs a network other than offline"
    }
    if (maxSessionMinutes !in 1..SimulatorAppConfig.MAX_SESSION_MINUTES) {
      return "maxSessionMinutes must be 1..${SimulatorAppConfig.MAX_SESSION_MINUTES}"
    }
    fixture?.let(SimulatorFixture::problem)?.let {
      return "fixture: $it"
    }
    responders?.let(SimulatorResponders::problem)?.let {
      return "responders: $it"
    }
    if (branches.size > MAX_BRANCH_PATTERNS) {
      return "branches lists more than $MAX_BRANCH_PATTERNS entries"
    }
    branches
      .firstOrNull { pattern ->
        val prefix = pattern.removeSuffix("*")
        when {
          prefix.contains('*') -> true
          pattern.endsWith("*") -> !BRANCH.matches(prefix) || ".." in prefix
          else -> !isBranchName(pattern)
        }
      }
      ?.let {
        return "branches entry '$it' is not a branch name (or a prefix ending in *)"
      }
    if (branchTtlDays !in 1..MAX_BRANCH_TTL_DAYS) {
      return "branchTtlDays must be 1..$MAX_BRANCH_TTL_DAYS"
    }
    if (branchPublishEnvironment != null && branchPublishEnvironment.length > 100) {
      return "branchPublishEnvironment is too long"
    }
    return null
  }

  companion object {
    /** [repositoryId] of an owner's default: any repository of the pinned [ownerId]. */
    const val ANY_REPOSITORY = 0L
    const val MAX_BRANCH_PATTERNS = 20
    const val MAX_BRANCH_TTL_DAYS = 90
    private val BRANCH = Regex("[A-Za-z0-9._/-]{1,200}")
    private val VARIANT = Regex("[A-Za-z][A-Za-z0-9_-]{0,39}")

    /** A git branch name this service accepts: no `..`, `//`, leading `-` or `/`, or `.lock`. */
    fun isBranchName(name: String): Boolean =
      BRANCH.matches(name) &&
        !name.startsWith("/") &&
        !name.startsWith("-") &&
        !name.endsWith("/") &&
        !name.endsWith(".") &&
        !name.endsWith(".lock") &&
        ".." !in name &&
        "//" !in name &&
        "/." !in name

    /** A build variant's name, as Gradle's (`debug`, `sduiDebug`): a letter, then up to 39 more. */
    fun isVariantName(name: String): Boolean = VARIANT.matches(name)

    val PUBLISHER_ROLES = listOf("write", "maintain", "admin")
    val VISIBILITIES = listOf("private", "write", "read", "link")
    private val VISIBILITY_RANK = mapOf("private" to 0, "write" to 1, "read" to 2, "link" to 3)

    fun visibilityAllowed(requested: String, ceiling: String, allowPublicLinks: Boolean): Boolean {
      val req = VISIBILITY_RANK[requested] ?: return false
      val max = VISIBILITY_RANK[ceiling] ?: return false
      if (requested == "link" && !allowPublicLinks) return false
      return req <= max
    }
  }
}

@Serializable data class SimulatorProjectV1(val project: String, val config: SimulatorProjectConfig)

/**
 * The policy for every repository of a GitHub account or organisation that is not registered itself
 * (`PUT /admin/sim/owners/{owner}`). A registered project's own config replaces it whole.
 */
@Serializable data class SimulatorOwnerV1(val owner: String, val config: SimulatorProjectConfig)

@Serializable
data class SimulatorBuildRecord(
  val buildId: String,
  val project: String,
  val pr: Int? = null,
  val headSha: String? = null,
  val publisher: String,
  val runUrl: String? = null,
  val visibility: String,
  val createdAtEpochMillis: Long,
  val expiresAtEpochMillis: Long,
  val apks: List<SimulatorApkV1> = emptyList(),
  val modes: List<String> = emptyList(),
  val totalBytes: Long = 0L,
  val archiveSha256: String,
  val expired: Boolean = false,
  val expiredAtEpochMillis: Long? = null,
  val expiredReason: String? = null,
  /** Where a session of it opens ([SimulatorStartLink]): a deep link into the app, or null. */
  val startLink: String? = null,
  /** The branch a branch build is of ([SimulatorProjectConfig.branches]); null for a PR build. */
  val branch: String? = null,
  /** The build variant it is (`sduiDebug`), where the project publishes more than one. */
  val variant: String? = null,
  /** The PR's title when it was published, as GitHub gave it; null for a branch build. */
  val prTitle: String? = null,
) {
  fun shortSha(): String? = headSha?.take(7)

  /** The PR on GitHub; null for a branch build. */
  fun prUrl(): String? = pr?.let { "https://github.com/$project/pull/$it" }

  /** The commit it was built from on GitHub, where it is known. */
  fun commitUrl(): String? = headSha?.let { "https://github.com/$project/commit/$it" }

  fun label(): String = buildString {
    append(project)
    pr?.let { append(" #$it") }
    branch?.let { append(" @$it") }
    variant?.let { append(" · $it") }
    shortSha()?.let { append(" ($it)") }
  }

  /** The link that always opens the newest build of this branch and variant; null for a PR's. */
  fun stablePath(): String? = branch?.let { b ->
    "/p/$project/$b" + (variant?.let { "?variant=$it" } ?: "")
  }

  /**
   * Whether [newer] republishes this build: the same PR or branch and variant at the same commit (a
   * re-run or a second dispatch), so this one has nothing [newer] lacks.
   */
  fun republishedBy(newer: SimulatorBuildRecord): Boolean =
    newer.createdAtEpochMillis > createdAtEpochMillis &&
      headSha != null &&
      headSha.equals(newer.headSha, ignoreCase = true) &&
      sameLine(newer)

  /** Whether [other] is an earlier build of the same PR or branch, and the same variant. */
  fun sameLine(other: SimulatorBuildRecord): Boolean =
    project.equals(other.project, ignoreCase = true) &&
      variant == other.variant &&
      ((pr != null && pr == other.pr) || (branch != null && branch == other.branch))
}

/** Single-use bearer token issued by `POST /api/sim/v1/token` for `POST /api/sim/v1/builds`. */
data class BuildUploadToken(
  val token: String,
  val project: String,
  val pr: Int?,
  val headSha: String?,
  val publisher: String,
  val runUrl: String?,
  val expiresAtEpochMillis: Long,
  val branch: String? = null,
  val variant: String? = null,
  val prTitle: String? = null,
)

/**
 * File-backed registry for registered projects (`projects/`) and ephemeral PR builds (`builds/`),
 * with single-use upload tokens, defensive APK/zip validation, expiry tombstones, and PR close
 * sweeping.
 */
class SimulatorBuildRegistry(
  private val root: File,
  private val github: SimulatorGithubClient? = null,
  private val clock: () -> Long = System::currentTimeMillis,
  private val onLog: (String) -> Unit = System.err::println,
) : AutoCloseable {
  sealed interface CreateResult {
    data class Ok(val build: SimulatorBuildRecord) : CreateResult

    data class Invalid(val status: Int, val code: String, val reason: String) : CreateResult
  }

  private val projectsDir = File(root, "projects")
  private val ownersDir = File(root, "owners")
  private val buildsDir = File(root, "builds")
  private val random = SecureRandom()
  private val uploadTokens = ConcurrentHashMap<String, BuildUploadToken>()

  /** Called when a build expires or is deleted so active sessions are terminated immediately. */
  @Volatile var onBuildExpired: (String) -> Unit = {}

  /** Called when a build is created, so its APKs are converted before anyone opens it. */
  @Volatile var onBuildCreated: (String) -> Unit = {}

  /** [buildId]'s APK files, one per device it has; empty for an unknown or expired build. */
  fun buildApkFiles(buildId: String): List<File> =
    SimulatorDevice.entries.mapNotNull { apkFile(buildId, it) }

  /** Every live build's APK files: what [SimulatorPrewarm] keeps converted. */
  fun liveApkFiles(): List<File> =
    listLiveBuilds().flatMap { build ->
      SimulatorDevice.entries.mapNotNull { apkFile(build.buildId, it) }
    }

  private var sweeper: ScheduledExecutorService? = null

  /** Starts periodic expiry and hourly PR-state sweeps. */
  fun startSweeper(sweepIntervalMillis: Long = 60_000L, prSweepIntervalMillis: Long = 3_600_000L) {
    if (sweeper != null) return
    val exec = Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "simulator-builds-sweep").apply { isDaemon = true }
    }
    exec.scheduleWithFixedDelay(
      { runCatching { sweep() }.onFailure { onLog("sim-builds sweep: $it") } },
      sweepIntervalMillis,
      sweepIntervalMillis,
      TimeUnit.MILLISECONDS,
    )
    if (github != null) {
      exec.scheduleWithFixedDelay(
        {
          runCatching { sweepClosedPrs() }.onFailure { onLog("sim-builds pr-sweep: $it") }
          runCatching { sweepDeletedBranches() }.onFailure { onLog("sim-builds branch-sweep: $it") }
        },
        prSweepIntervalMillis,
        prSweepIntervalMillis,
        TimeUnit.MILLISECONDS,
      )
    }
    sweeper = exec
  }

  override fun close() {
    sweeper?.shutdownNow()
    sweeper = null
  }

  // --- Projects ------------------------------------------------------------------------------

  @Synchronized
  fun putProject(owner: String, repo: String, config: SimulatorProjectConfig): String? {
    val project = normalizeProject(owner, repo) ?: return "invalid repository '$owner/$repo'"
    config.problem()?.let {
      return it
    }
    projectsDir.mkdirs()
    val record = SimulatorProjectV1(project, config)
    writeAtomically(
      projectFile(project),
      JSON.encodeToString(SimulatorProjectV1.serializer(), record).toByteArray(Charsets.UTF_8),
    )
    return null
  }

  @Synchronized
  fun getProject(owner: String, repo: String): SimulatorProjectV1? {
    val project = normalizeProject(owner, repo) ?: return null
    return getProject(project)
  }

  /** [project]'s own registration, or else its owner's default under the project's name. */
  @Synchronized
  fun getProject(project: String): SimulatorProjectV1? {
    val file = projectFile(project)
    if (!file.isFile) {
      return getOwner(project.substringBefore('/'))?.let { SimulatorProjectV1(project, it.config) }
    }
    // An unreadable registration never falls back to the owner's default, which may allow more.
    return runCatching {
      JSON.decodeFromString(SimulatorProjectV1.serializer(), file.readText())
    }
      .getOrNull()
  }

  @Synchronized
  fun listProjects(): List<SimulatorProjectV1> =
    projectsDir
      .listFiles { f -> f.isFile && f.name.endsWith(".json") }
      .orEmpty()
      .mapNotNull { file ->
        runCatching { JSON.decodeFromString(SimulatorProjectV1.serializer(), file.readText()) }
          .getOrNull()
      }
      .sortedBy { it.project }

  @Synchronized
  fun deleteProject(owner: String, repo: String): Boolean {
    val project = normalizeProject(owner, repo) ?: return false
    val file = projectFile(project)
    if (!file.isFile) return false
    file.delete()
    // End every live build of the deleted project.
    for (build in listLiveBuilds(project)) {
      expireBuild(build.buildId, "project_deleted")
    }
    return true
  }

  @Synchronized
  fun putOwner(owner: String, config: SimulatorProjectConfig): String? {
    val name = normalizeOwner(owner) ?: return "invalid owner '$owner'"
    config.ownerProblem()?.let {
      return it
    }
    ownersDir.mkdirs()
    writeAtomically(
      ownerFile(name),
      JSON.encodeToString(SimulatorOwnerV1.serializer(), SimulatorOwnerV1(name, config))
        .toByteArray(Charsets.UTF_8),
    )
    return null
  }

  @Synchronized
  fun getOwner(owner: String): SimulatorOwnerV1? {
    val file = ownerFile(normalizeOwner(owner) ?: return null)
    if (!file.isFile) return null
    return runCatching { JSON.decodeFromString(SimulatorOwnerV1.serializer(), file.readText()) }
      .getOrNull()
  }

  @Synchronized
  fun listOwners(): List<SimulatorOwnerV1> =
    ownersDir
      .listFiles { f -> f.isFile && f.name.endsWith(".json") }
      .orEmpty()
      .mapNotNull { file ->
        runCatching { JSON.decodeFromString(SimulatorOwnerV1.serializer(), file.readText()) }
          .getOrNull()
      }
      .sortedBy { it.owner }

  /**
   * Removes [owner]'s default, and ends the builds of its repositories not registered themselves.
   */
  @Synchronized
  fun deleteOwner(owner: String): Boolean {
    val name = normalizeOwner(owner) ?: return false
    val file = ownerFile(name)
    if (!file.isFile) return false
    file.delete()
    for (build in listLiveBuilds()) {
      if (build.project.substringBefore('/') == name && !projectFile(build.project).isFile) {
        expireBuild(build.buildId, "owner_deleted")
      }
    }
    return true
  }

  // --- Upload tokens -------------------------------------------------------------------------

  fun issueUploadToken(
    project: String,
    pr: Int?,
    headSha: String?,
    publisher: String,
    runUrl: String?,
    branch: String? = null,
    variant: String? = null,
    prTitle: String? = null,
  ): BuildUploadToken {
    val now = clock()
    uploadTokens.entries.removeIf { (_, t) -> t.expiresAtEpochMillis <= now }
    val bytes = ByteArray(24).also(random::nextBytes)
    val token = "cpsim_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    val issued =
      BuildUploadToken(
        token = token,
        project = project,
        pr = pr,
        headSha = headSha,
        publisher = publisher,
        runUrl = runUrl,
        expiresAtEpochMillis = now + UPLOAD_TOKEN_TTL_MILLIS,
        branch = branch,
        variant = variant,
        prTitle = prTitle?.let(::cleanTitle),
      )
    uploadTokens[token] = issued
    return issued
  }

  /** Consumes a single-use upload token; returns null if missing, already used, or expired. */
  fun consumeUploadToken(token: String): BuildUploadToken? {
    val entry = uploadTokens.remove(token) ?: return null
    return entry.takeIf { it.expiresAtEpochMillis > clock() }
  }

  // --- Builds --------------------------------------------------------------------------------

  @Synchronized
  fun createBuild(
    project: SimulatorProjectV1,
    pr: Int?,
    headSha: String?,
    publisher: String,
    runUrl: String?,
    requestedVisibility: String?,
    body: InputStream,
    startLink: String? = null,
    branch: String? = null,
    variant: String? = null,
    prTitle: String? = null,
  ): CreateResult {
    sweep()
    val config = project.config
    if (pr != null && branch != null) {
      return CreateResult.Invalid(400, "sim_build_target_invalid", "a build is of a PR or a branch")
    }
    if (branch != null && !config.allowsBranch(branch)) {
      return CreateResult.Invalid(
        403,
        "sim_branch_forbidden",
        "branch '$branch' is not one of ${project.project}'s branches ${config.branches}",
      )
    }
    if (variant != null && !SimulatorProjectConfig.isVariantName(variant)) {
      return CreateResult.Invalid(
        400,
        "sim_build_variant_invalid",
        "variant must be a letter then up to 39 letters, digits, '_' or '-'",
      )
    }
    val visibility = requestedVisibility?.trim()?.lowercase()?.ifEmpty { null } ?: config.viewers
    if (visibility !in SimulatorProjectConfig.VISIBILITIES) {
      return CreateResult.Invalid(
        400,
        "sim_build_visibility_invalid",
        "visibility must be one of ${SimulatorProjectConfig.VISIBILITIES}",
      )
    }
    if (
      !SimulatorProjectConfig.visibilityAllowed(
        visibility,
        config.viewers,
        config.allowPublicLinks,
      )
    ) {
      return CreateResult.Invalid(
        403,
        "sim_build_visibility_forbidden",
        "visibility '$visibility' exceeds project ${project.project}'s policy ('${config.viewers}')",
      )
    }
    // A build that replaces one of the same PR or branch and variant does not add to the count:
    // the one it replaces ends within the hour, so a long-lived branch always gets its new push.
    // Nor do builds another line has already replaced, which are only finishing their hour.
    val probe =
      SimulatorBuildRecord(
        buildId = "",
        project = project.project,
        pr = pr,
        branch = branch,
        variant = variant,
        publisher = publisher,
        visibility = visibility,
        createdAtEpochMillis = 0,
        expiresAtEpochMillis = 0,
        archiveSha256 = "",
      )
    val liveForProject =
      withoutReplaced(listLiveBuilds(project.project)).filterNot { probe.sameLine(it) }
    if (liveForProject.size >= config.maxLiveBuilds) {
      return CreateResult.Invalid(
        429,
        "sim_project_build_limit",
        "${project.project} already has ${liveForProject.size} live builds (max ${config.maxLiveBuilds})",
      )
    }

    buildsDir.mkdirs()
    val tempUpload = File.createTempFile("sim-upload-", ".tmp", buildsDir)
    val extractedFiles = mutableMapOf<SimulatorDevice, File>()
    try {
      val (uploadBytes, archiveSha256) =
        copyWithLimitAndSha(body, tempUpload, config.maxBuildBytes)
          ?: return CreateResult.Invalid(
            413,
            "sim_build_too_large",
            "build exceeds maxBuildBytes (${config.maxBuildBytes})",
          )
      if (uploadBytes == 0L) {
        return CreateResult.Invalid(400, "sim_build_empty", "upload body is empty")
      }

      val parsed =
        unpackUpload(tempUpload, extractedFiles, config.maxBuildBytes)
          ?: return CreateResult.Invalid(
            400,
            "sim_build_invalid",
            "upload must be an Android APK or a zip containing phone.apk and/or watch.apk",
          )
      if (parsed is UnpackResult.Invalid) {
        return CreateResult.Invalid(400, "sim_build_invalid", parsed.reason)
      }
      val apks = (parsed as UnpackResult.Ok).apks

      val buildId = newBuildId()
      val buildDir = File(buildsDir, buildId).apply { mkdirs() }
      val now = clock()
      val ttlDays = if (branch != null) config.branchTtlDays else config.hardTtlDays
      val expiresAt = now + TimeUnit.DAYS.toMillis(ttlDays.toLong())

      for ((device, tempApk) in extractedFiles) {
        moveAtomically(tempApk, File(buildDir, "${device.id}.apk"))
      }
      extractedFiles.clear()

      val modes = SimulatorMode.available(apks.mapNotNull { SimulatorDevice.of(it.device) }.toSet())
      val record =
        SimulatorBuildRecord(
          buildId = buildId,
          project = project.project,
          pr = pr,
          headSha = headSha,
          publisher = publisher,
          runUrl = runUrl,
          visibility = visibility,
          createdAtEpochMillis = now,
          expiresAtEpochMillis = expiresAt,
          apks = apks,
          modes = modes.map { it.id },
          totalBytes = apks.sumOf { it.sizeBytes },
          archiveSha256 = archiveSha256,
          startLink = startLink,
          branch = branch,
          variant = variant,
          prTitle = prTitle?.takeIf { pr != null }?.let(::cleanTitle),
        )
      writeBuildMeta(buildDir, record)

      // Keep the newest 2 commits' builds per PR and variant, and the newest of a branch and
      // variant (its link moves to it at once). A republish of a commit replaces that commit's
      // earlier build. Replaced builds expire in 1 hour, so open sessions can finish.
      if (pr != null || branch != null) {
        val sameLine =
          listLiveBuilds(project.project)
            .filter { record.sameLine(it) }
            .sortedByDescending { it.createdAtEpochMillis }
        val supersedeAt = now + PR_CLOSE_GRACE_MILLIS
        val replaced = sameLine.toSet() - withoutReplaced(sameLine).toSet()
        for (older in replaced) {
          if (older.expiresAtEpochMillis > supersedeAt) {
            writeBuildMeta(
              File(buildsDir, older.buildId),
              older.copy(expiresAtEpochMillis = supersedeAt),
            )
          }
        }
      }
      runCatching { onBuildCreated(record.buildId) }
      return CreateResult.Ok(record)
    } finally {
      tempUpload.delete()
      extractedFiles.values.forEach { it.delete() }
    }
  }

  @Synchronized
  fun getBuild(buildId: String): SimulatorBuildRecord? {
    if (!BUILD_ID.matches(buildId)) return null
    val file = File(File(buildsDir, buildId), META_FILE)
    if (!file.isFile) return null
    val record =
      runCatching { JSON.decodeFromString(SimulatorBuildRecord.serializer(), file.readText()) }
        .getOrNull() ?: return null
    val now = clock()
    if (!record.expired && record.expiresAtEpochMillis <= now) {
      return expireBuild(buildId, "expired")
    }
    if (record.expired && (record.expiredAtEpochMillis ?: 0L) + TOMBSTONE_TTL_MILLIS <= now) {
      File(buildsDir, buildId).deleteRecursively()
      return null
    }
    return record
  }

  @Synchronized
  fun listLiveBuilds(projectFilter: String? = null): List<SimulatorBuildRecord> {
    val now = clock()
    return buildsDir
      .listFiles { f -> f.isDirectory && BUILD_ID.matches(f.name) }
      .orEmpty()
      .mapNotNull { dir -> getBuild(dir.name) }
      .filter { !it.expired && it.expiresAtEpochMillis > now }
      .filter { projectFilter == null || it.project.equals(projectFilter, ignoreCase = true) }
      .sortedByDescending { it.createdAtEpochMillis }
  }

  /**
   * [live] (newest first) without the builds a newer one of their PR or branch and variant has
   * replaced: a republish of the same commit, or beyond the newest [MAX_BUILDS_PER_PR] of a PR, or
   * the newest of a branch.
   */
  internal fun withoutReplaced(live: List<SimulatorBuildRecord>): List<SimulatorBuildRecord> {
    val kept = mutableListOf<SimulatorBuildRecord>()
    for (build in live.sortedByDescending { it.createdAtEpochMillis }) {
      if (kept.any { build.republishedBy(it) }) continue
      val keep =
        when {
          build.branch != null -> MAX_BUILDS_PER_BRANCH
          build.pr != null -> MAX_BUILDS_PER_PR
          else -> Int.MAX_VALUE
        }
      if (kept.count { it.sameLine(build) } < keep) kept += build
    }
    return kept
  }

  /**
   * The newest live build of [project]'s [branch] and [variant] (null: the build published with no
   * variant): what its stable link opens.
   */
  @Synchronized
  fun latestBranchBuild(project: String, branch: String, variant: String?): SimulatorBuildRecord? =
    listLiveBuilds(project).firstOrNull { it.branch == branch && it.variant == variant }

  @Synchronized
  fun apkFile(buildId: String, device: SimulatorDevice): File? {
    val build = getBuild(buildId) ?: return null
    if (build.expired) return null
    val file = File(File(buildsDir, buildId), "${device.id}.apk")
    return file.takeIf { it.isFile }
  }

  @Synchronized
  fun expireBuild(buildId: String, reason: String): SimulatorBuildRecord? {
    if (!BUILD_ID.matches(buildId)) return null
    val dir = File(buildsDir, buildId)
    val meta = File(dir, META_FILE)
    if (!meta.isFile) return null
    val current =
      runCatching { JSON.decodeFromString(SimulatorBuildRecord.serializer(), meta.readText()) }
        .getOrNull() ?: return null
    if (current.expired) return current
    onBuildExpired(buildId)
    for (device in SimulatorDevice.entries) {
      File(dir, "${device.id}.apk").delete()
    }
    val tombstone =
      current.copy(
        apks = emptyList(),
        modes = emptyList(),
        expired = true,
        expiredAtEpochMillis = clock(),
        expiredReason = reason,
      )
    writeBuildMeta(dir, tombstone)
    return tombstone
  }

  @Synchronized
  fun markPrClosed(project: String, pr: Int, closedAtEpochMillis: Long): Int {
    val deadline = closedAtEpochMillis + PR_CLOSE_GRACE_MILLIS
    val now = clock()
    var updated = 0
    for (build in listLiveBuilds(project).filter { it.pr == pr }) {
      if (deadline <= now) {
        expireBuild(build.buildId, "pr_closed")
        updated++
      } else if (build.expiresAtEpochMillis > deadline) {
        writeBuildMeta(
          File(buildsDir, build.buildId),
          build.copy(expiresAtEpochMillis = deadline),
        )
        updated++
      }
    }
    return updated
  }

  /** Ends [project]'s builds of [branch] 1 hour after [deletedAtEpochMillis], as a PR's close. */
  @Synchronized
  fun markBranchDeleted(
    project: String,
    branch: String,
    deletedAtEpochMillis: Long = clock(),
  ): Int {
    val deadline = deletedAtEpochMillis + PR_CLOSE_GRACE_MILLIS
    val now = clock()
    var updated = 0
    for (build in listLiveBuilds(project).filter { it.branch == branch }) {
      if (deadline <= now) {
        expireBuild(build.buildId, "branch_deleted")
        updated++
      } else if (build.expiresAtEpochMillis > deadline) {
        writeBuildMeta(
          File(buildsDir, build.buildId),
          build.copy(expiresAtEpochMillis = deadline),
        )
        updated++
      }
    }
    return updated
  }

  @Synchronized
  fun sweep() {
    val now = clock()
    for (dir in buildsDir.listFiles { f -> f.isDirectory && BUILD_ID.matches(f.name) }.orEmpty()) {
      val meta = File(dir, META_FILE)
      if (!meta.isFile) continue
      val record =
        runCatching { JSON.decodeFromString(SimulatorBuildRecord.serializer(), meta.readText()) }
          .getOrNull() ?: continue
      if (!record.expired && record.expiresAtEpochMillis <= now) {
        expireBuild(record.buildId, "expired")
      } else if (
        record.expired && (record.expiredAtEpochMillis ?: 0L) + TOMBSTONE_TTL_MILLIS <= now
      ) {
        dir.deleteRecursively()
      }
    }
  }

  /** Hourly fallback check against GitHub in case a `pull_request.closed` webhook was missed. */
  fun sweepClosedPrs() {
    val client = github ?: return
    val livePrs = listLiveBuilds().mapNotNull { b -> b.pr?.let { b.project to it } }.distinct()
    for ((project, pr) in livePrs) {
      val parts = project.split('/', limit = 2)
      if (parts.size != 2) continue
      val info = runCatching { client.pullRequest(parts[0], parts[1], pr) }.getOrNull() ?: continue
      if (info.state.equals("closed", ignoreCase = true)) {
        markPrClosed(project, pr, info.closedAtEpochMillis ?: clock())
      }
    }
  }

  /** Hourly fallback for a missed `delete` webhook: ends the builds of branches that are gone. */
  fun sweepDeletedBranches() {
    val client = github ?: return
    val live = listLiveBuilds().mapNotNull { b -> b.branch?.let { b.project to it } }.distinct()
    for ((project, branch) in live) {
      val parts = project.split('/', limit = 2)
      if (parts.size != 2) continue
      val found = runCatching { client.branch(parts[0], parts[1], branch) }.getOrNull()
      if (found == BranchLookup.Missing) markBranchDeleted(project, branch)
    }
  }

  // --- Access checks -------------------------------------------------------------------------

  /**
   * Whether [viewerLogin] (or the operator) may open [build] directly (`/b/{id}`) and start a
   * session. Builds with `"link"` visibility authorize anyone who already holds the 128-bit link.
   */
  fun canView(build: SimulatorBuildRecord, viewerLogin: String?, isOperator: Boolean): Boolean {
    if (isOperator) return true
    if (build.visibility == "link") return true
    return canList(build, viewerLogin, isOperator = false)
  }

  /**
   * Whether [viewerLogin] (or the operator) may discover [build] in listings (`GET
   * /api/sim/v1/builds` and `GET /`). Unlike [canView], `"link"` visibility does not allow
   * arbitrary signed-in accounts to enumerate builds without holding the link; only the operator,
   * the publisher, or a project publisher may list a `"link"` build.
   */
  fun canList(build: SimulatorBuildRecord, viewerLogin: String?, isOperator: Boolean): Boolean {
    if (isOperator) return true
    val login = viewerLogin ?: return false
    if (build.publisher.equals(login, ignoreCase = true)) return true
    val parts = build.project.split('/', limit = 2)
    if (parts.size != 2) return false
    val project = getProject(build.project) ?: return false
    val perm = github?.repositoryPermission(parts[0], parts[1], login) ?: return false
    return when (build.visibility) {
      "private",
      "link" -> perm.meets(project.config.publishers)
      "write" -> perm.meets("write")
      "read" -> perm.meets("read")
      else -> false
    }
  }

  /**
   * Command allowlist tier for [viewerLogin] on [build]: publishers get OPERATOR, others VIEWER.
   */
  fun sessionTier(
    build: SimulatorBuildRecord,
    viewerLogin: String?,
    isOperator: Boolean,
  ): SimulatorControlPolicy.Tier {
    if (isOperator) return SimulatorControlPolicy.Tier.OPERATOR
    val login = viewerLogin ?: return SimulatorControlPolicy.Tier.VIEWER
    val parts = build.project.split('/', limit = 2)
    if (parts.size != 2) return SimulatorControlPolicy.Tier.VIEWER
    val project = getProject(build.project) ?: return SimulatorControlPolicy.Tier.VIEWER
    val perm = github?.repositoryPermission(parts[0], parts[1], login)
    return if (perm != null && perm.meets(project.config.publishers)) {
      SimulatorControlPolicy.Tier.OPERATOR
    } else {
      SimulatorControlPolicy.Tier.VIEWER
    }
  }

  // --- Unpacking & validation ----------------------------------------------------------------

  private sealed interface UnpackResult {
    data class Ok(val apks: List<SimulatorApkV1>) : UnpackResult

    data class Invalid(val reason: String) : UnpackResult
  }

  private fun unpackUpload(
    upload: File,
    extracted: MutableMap<SimulatorDevice, File>,
    maxBytes: Long,
  ): UnpackResult? {
    // Case 1: a single raw Android APK (has AndroidManifest.xml + classes*.dex).
    val directApk = SimulatorAppRegistry.inspectApk(upload)
    if (directApk != null) {
      val device = if (directApk.watch) SimulatorDevice.WATCH else SimulatorDevice.PHONE
      val copy = File.createTempFile("sim-apk-${device.id}-", ".apk", buildsDir)
      upload.copyTo(copy, overwrite = true)
      extracted[device] = copy
      return UnpackResult.Ok(
        listOf(
          SimulatorApkV1(
            device = device.id,
            packageName = directApk.packageName,
            sizeBytes = copy.length(),
            sha256 = sha256File(copy),
            installedAtEpochMillis = clock(),
          ),
        ),
      )
    }

    // Case 2: a simbuild zip containing phone.apk and/or watch.apk (defensive extraction).
    return runCatching {
      ZipFile(upload).use { zip ->
        val entries = zip.entries().toList()
        if (entries.isEmpty() || entries.size > MAX_ARCHIVE_ENTRIES) {
          return@use UnpackResult.Invalid(
            "archive has ${entries.size} entries (expected 1..$MAX_ARCHIVE_ENTRIES)",
          )
        }
        var totalUncompressed = 0L
        val apks = mutableListOf<SimulatorApkV1>()
        for (entry in entries) {
          if (entry.isDirectory) continue
          val name = entry.name
          if (name.contains("..") || name.startsWith("/") || name.contains("\\")) {
            return@use UnpackResult.Invalid("archive entry '$name' has an unsafe path")
          }
          val device =
            SimulatorDevice.entries.firstOrNull { "${it.id}.apk" == name }
              ?: return@use UnpackResult.Invalid(
                "unexpected archive entry '$name' (expected one of " +
                  "${SimulatorDevice.entries.joinToString(", ") { "${it.id}.apk" }})",
              )
          if (extracted.containsKey(device)) {
            return@use UnpackResult.Invalid("duplicate archive entry '$name'")
          }
          val compressedSize = entry.compressedSize
          val tempApk = File.createTempFile("sim-apk-${device.id}-", ".apk", buildsDir)
          extracted[device] = tempApk
          val remaining = maxBytes - totalUncompressed
          val (written, sha) =
            zip.getInputStream(entry).use { copyWithLimitAndSha(it, tempApk, remaining) }
              ?: return@use UnpackResult.Invalid("uncompressed archive exceeds $maxBytes bytes")
          if (compressedSize > 0 && written > compressedSize * MAX_COMPRESSION_RATIO) {
            return@use UnpackResult.Invalid("archive entry '$name' exceeds compression ratio cap")
          }
          totalUncompressed += written
          val info =
            SimulatorAppRegistry.inspectApk(tempApk)
              ?: return@use UnpackResult.Invalid(
                "'$name' is not a valid Android APK (missing AndroidManifest.xml or classes*.dex)",
              )
          if (device != SimulatorDevice.WATCH && info.watch) {
            return@use UnpackResult.Invalid(
              "$name declares android.hardware.type.watch; put it in watch.apk",
            )
          }
          if (device == SimulatorDevice.WATCH && !info.watch) {
            return@use UnpackResult.Invalid(
              "watch.apk does not declare android.hardware.type.watch",
            )
          }
          apks +=
            SimulatorApkV1(
              device = device.id,
              packageName = info.packageName,
              sizeBytes = written,
              sha256 = sha,
              installedAtEpochMillis = clock(),
            )
        }
        if (apks.isEmpty()) UnpackResult.Invalid("archive contains no device APKs")
        else UnpackResult.Ok(apks)
      }
    }
      .getOrNull()
  }

  private fun newBuildId(): String {
    val bytes = ByteArray(16).also(random::nextBytes) // 128 random bits
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  private fun ownerFile(owner: String): File = File(ownersDir, "$owner.json")

  private fun projectFile(project: String): File =
    File(projectsDir, project.replace('/', '_') + ".json")

  private fun writeBuildMeta(dir: File, record: SimulatorBuildRecord) {
    dir.mkdirs()
    writeAtomically(
      File(dir, META_FILE),
      JSON.encodeToString(SimulatorBuildRecord.serializer(), record).toByteArray(Charsets.UTF_8),
    )
  }

  companion object {
    const val UPLOAD_TOKEN_TTL_MILLIS = 10 * 60_000L
    const val PR_CLOSE_GRACE_MILLIS = 60 * 60_000L
    const val TOMBSTONE_TTL_MILLIS = 30L * 24 * 60 * 60_000L
    const val MAX_BUILDS_PER_PR = 2

    /** The longest PR title a build keeps. */
    const val MAX_PR_TITLE = 200

    /** [title] on one line, without control characters, at most [MAX_PR_TITLE] long. */
    internal fun cleanTitle(title: String): String? =
      title.replace(Regex("\\p{Cntrl}+"), " ").trim().take(MAX_PR_TITLE).ifEmpty { null }

    const val MAX_BUILDS_PER_BRANCH = 1
    const val MAX_ARCHIVE_ENTRIES = 8
    const val MAX_COMPRESSION_RATIO = 100L
    private const val META_FILE = "meta.json"

    private val BUILD_ID = Regex("[A-Za-z0-9_-]{16,64}")
    private val SEGMENT = Regex("[A-Za-z0-9._-]{1,100}")

    private val JSON = Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
      prettyPrint = true
      explicitNulls = false
    }

    fun normalizeOwner(owner: String): String? =
      owner.lowercase().takeIf { SEGMENT.matches(owner) && owner != "." && owner != ".." }

    fun normalizeProject(owner: String, repo: String): String? {
      if (!SEGMENT.matches(owner) || !SEGMENT.matches(repo)) return null
      if (owner == "." || owner == ".." || repo == "." || repo == "..") return null
      return "${owner.lowercase()}/${repo.lowercase()}"
    }

    private fun copyWithLimitAndSha(
      input: InputStream,
      target: File,
      limit: Long,
    ): Pair<Long, String>? {
      val digest = MessageDigest.getInstance("SHA-256")
      val buf = ByteArray(64 * 1024)
      var total = 0L
      target.outputStream().use { out ->
        while (true) {
          val n = input.read(buf)
          if (n < 0) break
          total += n
          if (total > limit) return null
          digest.update(buf, 0, n)
          out.write(buf, 0, n)
        }
      }
      val sha = digest.digest().joinToString("") { "%02x".format(it) }
      return total to sha
    }

    private fun sha256File(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      val buf = ByteArray(64 * 1024)
      file.inputStream().use { input ->
        while (true) {
          val n = input.read(buf)
          if (n < 0) break
          digest.update(buf, 0, n)
        }
      }
      return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
      target.parentFile?.mkdirs()
      val tmp = File.createTempFile(target.name, ".tmp", target.parentFile)
      try {
        tmp.writeBytes(bytes)
        moveAtomically(tmp, target)
      } finally {
        tmp.delete()
      }
    }

    private fun moveAtomically(src: File, dst: File) {
      try {
        Files.move(
          src.toPath(),
          dst.toPath(),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING,
        )
      } catch (_: AtomicMoveNotSupportedException) {
        Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
      }
    }
  }
}

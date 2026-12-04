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
 * never inherits publishing rights.
 */
@Serializable
data class SimulatorProjectConfig(
  val repositoryId: Long,
  val ownerId: Long,
  val defaultBranch: String = "main",
  val publishWorkflow: String = ".github/workflows/sim-publish.yml",
  val publishEnvironment: String = "sim-publish",
  /** Minimum repository role allowed to publish: `"maintain"` (default) or `"admin"`. */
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
) {
  fun problem(): String? {
    if (repositoryId <= 0) return "repositoryId must be a positive GitHub repository ID"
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
    return null
  }

  companion object {
    val PUBLISHER_ROLES = listOf("maintain", "admin")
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
) {
  fun shortSha(): String? = headSha?.take(7)

  fun label(): String = buildString {
    append(project)
    pr?.let { append(" #$it") }
    shortSha()?.let { append(" ($it)") }
  }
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
        { runCatching { sweepClosedPrs() }.onFailure { onLog("sim-builds pr-sweep: $it") } },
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

  @Synchronized
  fun getProject(project: String): SimulatorProjectV1? {
    val file = projectFile(project)
    if (!file.isFile) return null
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

  // --- Upload tokens -------------------------------------------------------------------------

  fun issueUploadToken(
    project: String,
    pr: Int?,
    headSha: String?,
    publisher: String,
    runUrl: String?,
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
  ): CreateResult {
    sweep()
    val config = project.config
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
    val liveForProject = listLiveBuilds(project.project)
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
      val expiresAt = now + TimeUnit.DAYS.toMillis(config.hardTtlDays.toLong())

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
        )
      writeBuildMeta(buildDir, record)

      // Keep the newest 2 builds per PR; older builds expire in 1 hour.
      if (pr != null) {
        val samePr =
          listLiveBuilds(project.project)
            .filter { it.pr == pr }
            .sortedByDescending { it.createdAtEpochMillis }
        val supersedeAt = now + PR_CLOSE_GRACE_MILLIS
        for (older in samePr.drop(MAX_BUILDS_PER_PR)) {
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
            when (name) {
              "phone.apk" -> SimulatorDevice.PHONE
              "watch.apk" -> SimulatorDevice.WATCH
              else ->
                return@use UnpackResult.Invalid(
                  "unexpected archive entry '$name' (only phone.apk and watch.apk are allowed)",
                )
            }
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
          if (device == SimulatorDevice.PHONE && info.watch) {
            return@use UnpackResult.Invalid(
              "phone.apk declares android.hardware.type.watch; put it in watch.apk",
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
        if (apks.isEmpty()) UnpackResult.Invalid("archive contains neither phone.apk nor watch.apk")
        else UnpackResult.Ok(apks)
      }
    }
      .getOrNull()
  }

  private fun newBuildId(): String {
    val bytes = ByteArray(16).also(random::nextBytes) // 128 random bits
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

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

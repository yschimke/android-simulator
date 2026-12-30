package ee.schimke.composeai.simulator.service

import com.android.apksig.ApkVerifier
import ee.schimke.composeai.simulator.launch.AppDataArchive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What one person's sessions of an app left for the next, as `GET …/kept` lists it. */
@Serializable
data class SimulatorKeptAppV1(
  val appId: String,
  /** The devices whose app data is kept: `phone`, `watch`, … */
  val devices: List<String>,
  /** What is kept, zipped. */
  val bytes: Long,
  val savedAtEpochMillis: Long,
  /** When it is deleted, unless a session starts from it before then. */
  val expiresAtEpochMillis: Long,
)

/**
 * App data kept between sessions, for the people who ask for it (a start request's `keep`), so that
 * a slow sign-in in an app is done once. It is what a handoff carries
 * ([ee.schimke.composeai.simulator.launch.AppDataArchive]): the app's files, databases, preferences
 * and keystore keys, its external storage, permissions and Play services data. Not what was on
 * screen: the app starts cold on it.
 *
 * It can hold the person's sign-ins, so:
 * - **Whose.** Everything is filed under the account ([SimSignedIn.id]) and app it came from, and
 *   only a session that account starts is given it.
 * - **Which build.** The same APK, or one of the same package signed by the same certificates, both
 *   signatures verified: what Android asks of an update. Any other is [Opened.Refused].
 * - **Where.** `sim-web`'s state directory, readable by its user only. The runner, where app code
 *   runs, is sent one session's data as it starts and never sees this directory.
 * - **How long.** [Policy.days] after it was last used, at most [Policy.maxBytes] in all and
 *   [Policy.maxAppsPerPerson] apps a person, the least recently used going first; or until the
 *   person deletes it ([forget]).
 *
 * Layout under [root]: `<hash of account>/<hash of app id>/`, holding [INDEX] and a zip per device.
 * A new zip is written beside the old one and takes its place when the index is renamed over, so a
 * save that fails leaves what was kept.
 */
class SimulatorKeptData(
  private val root: File,
  val policy: Policy = Policy(),
  private val clock: () -> Long = System::currentTimeMillis,
  /** An APK's verified signing certificates (SHA-256, hex); null for none that can be trusted. */
  private val signersOf: (File) -> Set<String>? = ::verifiedSigners,
  private val onLog: (String) -> Unit = System.err::println,
) {
  data class Policy(
    val days: Int = DEFAULT_DAYS,
    val maxBytes: Long = DEFAULT_MAX_MB * 1024L * 1024,
    val maxAppsPerPerson: Int = 10,
  )

  /** The APK a device runs. */
  class Build(val packageName: String, val apk: File)

  /** What a save would keep is more than a session can be started from, or the store may hold. */
  class TooLargeException(message: String) : IOException(message)

  sealed interface Opened {
    /** Nothing kept: the app starts empty. */
    data object Empty : Opened

    /** Each device's data to start from. */
    class Data(val zips: Map<SimulatorDevice, ByteArray>, val savedAtMillis: Long) : Opened

    /** Something is kept, by a build this one may not read: it stays as it is. */
    data object Refused : Opened
  }

  @Serializable
  private data class Index(
    val appId: String,
    val savedAtMillis: Long,
    val usedAtMillis: Long,
    val devices: Map<String, Device>,
  ) {
    val bytes: Long
      get() = devices.values.sumOf { it.bytes }
  }

  @Serializable
  private data class Device(
    /** The zip's name in the same directory. */
    val file: String,
    val bytes: Long,
    val packageName: String,
    val sha256: String,
    val signers: Set<String>? = null,
  )

  private val lock = Any()
  private val hashes = ConcurrentHashMap<File, String>()
  private val certificates = ConcurrentHashMap<String, Set<String>>()
  private var sweptAtMillis: Long? = null

  /**
   * What [account] kept of [appId] for [builds], the devices about to start. Refused as a whole
   * when any of them may not read its own, since a pair's two halves belong together.
   */
  fun open(
    account: String,
    appId: String,
    builds: Map<SimulatorDevice, Build>,
  ): Opened {
    val dir = dir(account, appId)
    // Hashing and verifying an APK takes seconds for a large one: outside the lock.
    val index = synchronized(lock) { read(dir) } ?: return Opened.Empty
    if (expired(index)) return Opened.Empty
    val wanted = builds.filterKeys { it.id in index.devices }
    if (wanted.isEmpty()) return Opened.Empty
    if (wanted.any { (device, build) -> !mayRead(build, index.devices.getValue(device.id)) }) {
      return Opened.Refused
    }
    return synchronized(lock) {
      // Forgotten, or saved by another session, while the APKs were being checked.
      if (read(dir) != index) return Opened.Empty
      val zips =
        wanted.keys.associateWith { File(dir, index.devices.getValue(it.id).file).readBytes() }
      write(dir, index.copy(usedAtMillis = clock()))
      Opened.Data(zips, index.savedAtMillis)
    }
  }

  /** What engine's data [account] has kept of [appId] for each of [devices]; none for none. */
  fun layouts(
    account: String,
    appId: String,
    devices: Collection<SimulatorDevice>,
  ): Set<AppDataArchive.Layout> {
    val dir = dir(account, appId)
    val zips =
      synchronized(lock) {
        val index = read(dir)?.takeUnless(::expired) ?: return emptySet()
        devices.mapNotNull { index.devices[it.id] }.map { File(dir, it.file).readBytes() }
      }
    return zips.mapTo(mutableSetOf(), AppDataArchive::layoutOf)
  }

  /**
   * Keeps [data], each device's zip and the build it came from, in place of what [account] had of
   * [appId] on those devices. [wanted] is asked last, under the lock [forget] takes: false keeps
   * nothing, for a session told to forget while its data was being packed. Returns whether it was
   * kept.
   *
   * @throws IOException when it cannot be written, or is over [Policy.maxBytes] by itself.
   */
  fun save(
    account: String,
    appId: String,
    data: Map<SimulatorDevice, Pair<Build, ByteArray>>,
    wanted: () -> Boolean = { true },
  ): Boolean {
    if (data.isEmpty()) return false
    val described = data.mapValues { (device, kept) ->
      val (build, zip) = kept
      val sha = shaOf(build.apk)
      Device(
        file = "${device.id}-${token()}.zip",
        bytes = zip.size.toLong(),
        packageName = build.packageName,
        sha256 = sha,
        signers = signers(build.apk, sha),
      )
    }
    val dir = dir(account, appId)
    synchronized(lock) {
      if (!wanted()) return false
      // A session of one device leaves what another's kept, and all of it is one entry.
      val devices =
        read(dir)?.takeUnless(::expired)?.devices.orEmpty() + described.mapKeys { it.key.id }
      val most = minOf(policy.maxBytes, MAX_ENTRY_BYTES)
      if (devices.values.sumOf { it.bytes } > most) {
        throw TooLargeException("the app's data is over ${most / 1024 / 1024} MB for its devices")
      }
      privateDirectory(dir)
      try {
        for ((device, kept) in data) {
          writePrivate(File(dir, described.getValue(device).file), kept.second)
        }
        val now = clock()
        write(
          dir,
          Index(
            appId = appId,
            savedAtMillis = now,
            usedAtMillis = now,
            devices = devices,
          ),
        )
      } finally {
        // The zips this replaced; or, when it failed, the ones it wrote.
        tidy(dir)
      }
      limit(keep = dir)
    }
    return true
  }

  /** Deletes what [account] kept of [appId]; false when there was nothing. */
  fun forget(account: String, appId: String): Boolean =
    synchronized(lock) {
      val dir = dir(account, appId)
      val had = File(dir, INDEX).isFile
      delete(dir)
      had
    }

  /** Everything [account] kept, the latest saved first. */
  fun list(account: String): List<SimulatorKeptAppV1> =
    synchronized(lock) {
      apps(File(root, hash(account)))
        .filterNot { (_, index) -> expired(index) }
        .map { (_, index) ->
          SimulatorKeptAppV1(
            appId = index.appId,
            devices = index.devices.keys.sorted(),
            bytes = index.bytes,
            savedAtEpochMillis = index.savedAtMillis,
            expiresAtEpochMillis = index.usedAtMillis + lifeMillis,
          )
        }
        .sortedByDescending { it.savedAtEpochMillis }
    }

  /** Deletes what has expired, at most once an hour. */
  fun sweep() {
    val now = clock()
    synchronized(lock) {
      if (sweptAtMillis?.let { now - it < SWEEP_MILLIS } == true) return
      sweptAtMillis = now
      for (dir in people().flatMap(::directories)) {
        val index = read(dir)
        if (index == null || expired(index)) delete(dir) else tidy(dir)
      }
      limit(keep = null)
    }
  }

  private val lifeMillis = TimeUnit.DAYS.toMillis(policy.days.toLong())

  private fun expired(index: Index) = clock() - index.usedAtMillis >= lifeMillis

  /** Whether [build] may start on what [kept] describes: the same APK, or an update of it. */
  private fun mayRead(build: Build, kept: Device): Boolean {
    if (build.packageName != kept.packageName) return false
    val sha = shaOf(build.apk)
    if (sha == kept.sha256) return true
    val before = kept.signers ?: return false
    return signers(build.apk, sha) == before
  }

  /**
   * The registry's and the runner's files are named by their hash, but nothing here relies on it.
   */
  private fun shaOf(apk: File): String = hashes.getOrPut(apk) { SimulatorAppRegistry.sha256(apk) }

  private fun signers(apk: File, sha: String): Set<String>? =
    certificates.getOrPut(sha) { signersOf(apk).orEmpty() }.takeIf { it.isNotEmpty() }

  /** Drops the least recently used past a person's apps and the store's bytes, but never [keep]. */
  private fun limit(keep: File?) {
    val all = people().flatMap(::apps).sortedByDescending { (_, index) -> index.usedAtMillis }
    for ((_, theirs) in all.groupBy { (dir, _) -> dir.parentFile }) {
      theirs.drop(policy.maxAppsPerPerson).forEach { (dir, _) -> if (dir != keep) delete(dir) }
    }
    val left = all.filter { (dir, _) -> dir.isDirectory }
    var bytes = left.sumOf { (_, index) -> index.bytes }
    for ((dir, index) in left.asReversed()) {
      if (bytes <= policy.maxBytes) break
      if (dir == keep) continue
      onLog("serve: kept data over ${policy.maxBytes / 1024 / 1024} MB: dropped the oldest")
      delete(dir)
      bytes -= index.bytes
    }
  }

  private fun people(): List<File> = directories(root)

  private fun directories(of: File): List<File> =
    of.listFiles { f -> f.isDirectory }?.toList().orEmpty()

  private fun apps(person: File): List<Pair<File, Index>> =
    directories(person).mapNotNull { dir -> read(dir)?.let { dir to it } }

  private fun dir(account: String, appId: String) = File(File(root, hash(account)), hash(appId))

  private fun read(dir: File): Index? =
    try {
      val file = File(dir, INDEX)
      if (file.isFile) JSON.decodeFromString(Index.serializer(), file.readText()) else null
    } catch (e: Exception) {
      onLog("serve: kept data in ${dir.name} cannot be read: ${e.message}")
      null
    }

  private fun write(dir: File, index: Index) {
    val next = File(dir, "$INDEX.next")
    writePrivate(next, JSON.encodeToString(Index.serializer(), index).toByteArray())
    Files.move(
      next.toPath(),
      File(dir, INDEX).toPath(),
      StandardCopyOption.REPLACE_EXISTING,
      StandardCopyOption.ATOMIC_MOVE,
    )
  }

  /** Leaves only [dir]'s index and the zips it names. */
  private fun tidy(dir: File) {
    val named = read(dir)?.devices?.values?.map { it.file }.orEmpty() + INDEX
    dir.listFiles()?.filter { it.name !in named }?.forEach { it.delete() }
  }

  private fun delete(dir: File) {
    dir.deleteRecursively()
    // The person's own directory with their last app; not removed while it holds another.
    dir.parentFile?.takeIf { it != root }?.delete()
  }

  private fun privateDirectory(dir: File) {
    root.mkdirs()
    for (d in listOf(root, dir.parentFile, dir)) {
      d.mkdir()
      permit(d, "rwx------")
    }
  }

  /** [file], new, its permissions set before anything is in it. */
  private fun writePrivate(file: File, bytes: ByteArray) {
    file.delete()
    Files.createFile(file.toPath())
    permit(file, "rw-------")
    file.writeBytes(bytes)
  }

  private fun permit(file: File, mode: String) {
    try {
      Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(mode))
    } catch (_: UnsupportedOperationException) {
      // No POSIX permissions here (Windows): the state directory's own apply.
    }
  }

  companion object {
    const val DEFAULT_DAYS = 14
    const val DEFAULT_MAX_MB = 1024

    /**
     * The most one app's devices keep together: a session starts from all of it in one request to
     * the runner, in base64, with room left for the rest of the launch ([RunnerWire.MAX_FRAME]).
     */
    const val MAX_ENTRY_BYTES = 11L * 1024 * 1024
    private const val INDEX = "kept.json"
    private val SWEEP_MILLIS = TimeUnit.HOURS.toMillis(1)
    private val JSON = Json { ignoreUnknownKeys = true }
    private val RANDOM = SecureRandom()

    private fun token() =
      ByteArray(8).also(RANDOM::nextBytes).joinToString("") { "%02x".format(it) }

    /** A directory name for [text], whatever is in it. */
    private fun hash(text: String): String =
      MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(16).joinToString("") {
        "%02x".format(it)
      }

    /**
     * The certificates (SHA-256, hex) [apk] is signed with, its whole content checked against the
     * signature as a device checks it at install; null when unsigned or when that fails. Naming
     * another app's certificate without its key is then no way to its data.
     */
    fun verifiedSigners(apk: File): Set<String>? =
      try {
        val result =
          ApkVerifier.Builder(apk).setMinCheckedPlatformVersion(VERIFIED_AS_SDK).build().verify()
        if (!result.isVerified) null
        else
          result.signerCertificates
            .map { certificate ->
              MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") {
                "%02x".format(it)
              }
            }
            .toSet()
            .takeIf { it.isNotEmpty() }
      } catch (_: Exception) {
        null
      }

    /** Signature schemes v2 and up, and v1 where an APK has no other: Android 9's rules. */
    private const val VERIFIED_AS_SDK = 28
  }
}

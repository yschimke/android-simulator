package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * The converted classes for an APK, so `compose-preview android-simulator` pays for dex2jar once
 * per APK and converter rather than on every run (the sample app's 40 MB of dex takes about 40
 * seconds).
 *
 * Layout under [root] (`<cache>/composeai/simulator/` by default):
 * ```
 * <apk sha256>.lock            held while an entry is converted (never deleted)
 * <apk sha256>.inuse           held, shared, by every simulator running from it (never deleted)
 * <apk sha256>/
 *   source.txt                 the APK path last converted
 *   <converter stamp>/
 *     classes.jar              the converted, frame-computed classes
 *     classes.jar.index        each class's key and dependencies, for the next build's conversion
 *     conversion.json          the converter's summary line
 * ```
 *
 * The APK is keyed by content, so a rebuilt APK at the same path converts again and a copy of the
 * same APK elsewhere does not. A rebuilt APK is converted incrementally: the previous build's entry
 * (the newest one for the same path and converter stamp) is handed to the converter, which copies
 * every class whose dex did not change.
 *
 * The converter stamp covers the converter's own classes (not the rest of the simulator host, which
 * changes far more often), dex2jar, and the platform `android.jar` it resolves supertypes from, so
 * a newer converter never serves an older conversion.
 *
 * Pruning, after each use, never touches an entry that a conversion or a running simulator holds:
 * - the APK's other converter stamps;
 * - entries for an earlier build of the same APK path, once its successor is converted;
 * - beyond that, the least recently used APKs, down to [keepApks] and [maxBytes].
 *
 * Concurrent launches of one APK serialize on its lock file, so the second one finds the first's
 * result instead of converting again. Output lands in a temporary file and is moved into place, so
 * an interrupted conversion never leaves a partial `classes.jar` behind.
 */
public class ApkConversionCache(
  private val root: File,
  private val keepApks: Int = DEFAULT_KEEP_APKS,
  private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {

  /** What [ensure] returns. */
  public data class Entry(
    public val classesJar: File,
    public val summary: String,
    public val cached: Boolean,
  ) {
    /** The `<apk sha256>` directory. */
    public val apkDir: File
      get() = classesJar.parentFile.parentFile
  }

  /**
   * The converted classes for [apk], running [convert] only when no entry for this APK and
   * [converterStamp] exists. [convert] writes the jar it is given, and its index beside it
   * ([indexOf]), and returns the converter's summary; its second argument is the previous build's
   * converted jar, when there is one to reuse classes from.
   */
  public fun ensure(
    apk: File,
    converterStamp: String,
    convert: (out: File, previous: File?) -> String,
  ): Entry = ensure(apk, converterStamp, { _, _ -> }, convert)

  /**
   * Whether [apk] already has an entry for [converterStamp]: [ensure] would then return it without
   * converting. Read without the lock; an entry is only ever moved into place whole.
   */
  public fun has(apk: File, converterStamp: String): Boolean {
    val entryDir = File(File(root, rememberedSha256(apk)), converterStamp)
    return File(entryDir, CLASSES_JAR).isFile && File(entryDir, SUMMARY_JSON).isFile
  }

  /**
   * As [ensure], and once a conversion has been copied into its entry, [converted] is called with
   * the entry's directory and the previous build's jar, before pruning can remove that build: the
   * one place a caller may keep something of the previous build beside the new one. [convert]'s
   * `out` is in a scratch directory that is deleted after it, so nothing written there survives.
   */
  public fun ensure(
    apk: File,
    converterStamp: String,
    converted: (entryDir: File, previous: File?) -> Unit,
    convert: (out: File, previous: File?) -> String,
  ): Entry {
    val apkDir = File(root, rememberedSha256(apk))
    val entryDir = File(apkDir, converterStamp)
    val classesJar = File(entryDir, CLASSES_JAR)
    val summaryFile = File(entryDir, SUMMARY_JSON)
    val source = apk.absolutePath
    apkDir.mkdirs()
    var wasConverted = false
    lateinit var summaryText: String
    val lockPath = lockFile(apkDir.name).canonicalPath
    val jvmLock =
      jvmEnsureLocks.computeIfAbsent(lockPath) { java.util.concurrent.locks.ReentrantLock() }
    jvmLock.lock()
    try {
      RandomAccessFile(lockFile(apkDir.name), "rw").use { lockFile ->
        lockFile.channel.lock().use {
          File(apkDir, SOURCE_TXT).writeText(source + "\n")
          apkDir.setLastModified(System.currentTimeMillis())
          if (!(classesJar.isFile && summaryFile.isFile)) {
            entryDir.mkdirs()
            // The converter (jailed, where a host jails it) writes into a scratch directory of its
            // own, never the entry: what it leaves there is taken only as regular files, opened
            // without following links, and copied into the entry, which no converter could write.
            // A compromised converter's symbolic link (`conversion.json -> /host/file`) would
            // otherwise have been written through, or moved into place, by this process.
            val scratch = Files.createTempDirectory(apkDir.toPath(), ".convert-").toFile()
            try {
              val partial = File(scratch, "$CLASSES_JAR.partial")
              val previous = previousBuild(source, converterStamp, apkDir)
              // The previous build's entry stays put while it is read, and until [converted] has
              // kept what it wants of it.
              use(previous?.parentFile?.parentFile).use {
                val summary = convert(partial, previous).trim()
                check(isRegularFile(partial)) { "the converter wrote no classes for $apk" }
                val partialIndex = indexOf(partial)
                if (isRegularFile(partialIndex)) copyIn(partialIndex, indexOf(classesJar))
                copyIn(partial, classesJar)
                summaryFile.writeText(summary + "\n")
                converted(entryDir, previous)
              }
              wasConverted = true
            } finally {
              SandboxFiles.deleteTree(scratch)
            }
          }
          summaryText = summaryFile.readText().trim()
        }
      }
    } finally {
      jvmLock.unlock()
    }
    prune(apkDir, converterStamp, source, superseded = wasConverted)
    return Entry(classesJar, summaryText, cached = !wasConverted)
  }

  /** Whether [file] is a regular file itself, not a link to one. */
  private fun isRegularFile(file: File): Boolean =
    Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

  /**
   * Copies [source], a converter's output, to [target] in an entry: opened without following a
   * link, written to a new file beside [target] and moved over it, so [target] is whole or absent.
   */
  private fun copyIn(source: File, target: File) {
    val temp = File(target.parentFile, ".${target.name}.copy-${ProcessHandle.current().pid()}")
    temp.delete()
    Files.newByteChannel(
        source.toPath(),
        setOf(java.nio.file.StandardOpenOption.READ, java.nio.file.LinkOption.NOFOLLOW_LINKS),
      )
      .use { input ->
        Files.newOutputStream(temp.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use {
          java.nio.channels.Channels.newInputStream(input).copyTo(it)
        }
      }
    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
  }

  /**
   * Marks [entry] in use until closed: pruning, from this process or another, leaves it alone. A
   * launch holds it for as long as its simulator runs from the entry's jar.
   */
  public fun use(entry: Entry): Closeable = use(entry.apkDir)

  private fun use(apkDir: File?): Closeable {
    if (apkDir == null) return Closeable {}
    val target = inUseFile(apkDir.name)
    target.parentFile?.mkdirs()
    val key = target.canonicalPath
    synchronized(jvmInUseLocks) {
      val existing = jvmInUseLocks[key]
      if (existing != null) {
        existing.refs++
      } else {
        val file = RandomAccessFile(target, "rw")
        val lock =
          try {
            file.channel.lock(0, Long.MAX_VALUE, true)
          } catch (e: Exception) {
            file.close()
            throw e
          }
        jvmInUseLocks[key] = InUseHold(file, lock, refs = 1)
      }
    }
    val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    return Closeable {
      if (!closed.compareAndSet(false, true)) return@Closeable
      synchronized(jvmInUseLocks) {
        val hold = jvmInUseLocks[key] ?: return@synchronized
        hold.refs--
        if (hold.refs <= 0) {
          jvmInUseLocks.remove(key)
          runCatching { hold.lock.release() }
          runCatching { hold.file.close() }
        }
      }
    }
  }

  /** The newest converted entry, by [converterStamp], for an earlier build of [source]. */
  private fun previousBuild(source: String, converterStamp: String, apkDir: File): File? =
    apkDirs()
      .filter { it != apkDir && sourceOf(it) == source }
      .sortedByDescending { it.lastModified() }
      .map { File(File(it, converterStamp), CLASSES_JAR) }
      .firstOrNull { it.isFile && indexOf(it).isFile }

  private fun prune(apkDir: File, converterStamp: String, source: String, superseded: Boolean) {
    // The APK's own entries for other converters.
    withExclusive(apkDir.name) {
      apkDir
        .listFiles { f -> f.isDirectory && f.name != converterStamp }
        .orEmpty()
        .forEach(SandboxFiles::deleteTree)
    }
    val others = apkDirs().filter { it != apkDir }
    // Earlier builds of this APK path: the new conversion has taken what it could from them.
    if (superseded) {
      others.filter { sourceOf(it) == source }.forEach { remove(it) }
    }
    // Then the least recently used, by count and by size; the entry just used is never one.
    var kept = 1
    var bytes = sizeOf(apkDir)
    for (dir in apkDirs().filter { it != apkDir }.sortedByDescending { it.lastModified() }) {
      val size = sizeOf(dir)
      if (kept < keepApks && bytes + size <= maxBytes) {
        kept++
        bytes += size
      } else if (!remove(dir)) {
        kept++
        bytes += size
      }
    }
  }

  /** Deletes an APK entry unless a conversion or a simulator holds it; whether it did. */
  private fun remove(dir: File): Boolean =
    withExclusive(dir.name) {
      // The lock files stay: unlinking one while another process waits on its inode would let a
      // third lock a new file at the same path, and both would convert into the same entry.
      // Never following a link: a scratch directory a killed conversion left may hold the
      // converter's.
      SandboxFiles.deleteTree(dir)
    }

  /**
   * Runs [block] holding both of [name]'s locks exclusively, or does nothing and returns false when
   * either is held, by this process or another.
   */
  private fun withExclusive(name: String, block: () -> Unit): Boolean {
    val lockTarget = lockFile(name)
    val inUseTarget = inUseFile(name)
    val jvmLock =
      jvmEnsureLocks.computeIfAbsent(lockTarget.canonicalPath) {
        java.util.concurrent.locks.ReentrantLock()
      }
    if (!jvmLock.tryLock()) return false
    val held = mutableListOf<Pair<RandomAccessFile, FileLock>>()
    try {
      synchronized(jvmInUseLocks) {
        if (jvmInUseLocks.containsKey(inUseTarget.canonicalPath)) return false
      }
      for (file in listOf(lockTarget, inUseTarget)) {
        val channel = RandomAccessFile(file, "rw")
        val lock =
          try {
            channel.channel.tryLock()
          } catch (e: OverlappingFileLockException) {
            null
          }
        if (lock == null) {
          channel.close()
          return false
        }
        held += channel to lock
      }
      block()
      return true
    } finally {
      for ((channel, lock) in held.asReversed()) {
        runCatching { lock.release() }
        channel.close()
      }
      jvmLock.unlock()
    }
  }

  private fun apkDirs(): List<File> =
    root.listFiles { f -> f.isDirectory && f.name.length == SHA256_HEX_LENGTH }.orEmpty().toList()

  private fun sourceOf(apkDir: File): String? =
    File(apkDir, SOURCE_TXT).takeIf { it.isFile }?.readText()?.trim()

  private fun sizeOf(dir: File): Long = dir.walk().filter { it.isFile }.sumOf { it.length() }

  private fun lockFile(name: String) = File(root, "$name.lock")

  private fun inUseFile(name: String) = File(root, "$name.inuse")

  public companion object {
    private class InUseHold(val file: RandomAccessFile, val lock: FileLock, var refs: Int)

    private val jvmEnsureLocks =
      java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()
    private val jvmInUseLocks = HashMap<String, InUseHold>()

    public const val CLASSES_JAR: String = "classes.jar"
    public const val SUMMARY_JSON: String = "conversion.json"
    public const val SOURCE_TXT: String = "source.txt"
    public const val DEFAULT_KEEP_APKS: Int = 8
    /** A converted jar is about as large as its APK's dex; Home Assistant's is 96 MB. */
    public const val DEFAULT_MAX_BYTES: Long = 2L shl 30
    private const val SHA256_HEX_LENGTH = 64

    /**
     * What the stamp covers of the simulator host jar: the converter's own classes, and the shared
     * library classes the simulator provides, which the converter drops from the APK
     * (`ApkClassConverter.SHARED_LIBRARY_PACKAGES`).
     */
    public const val CONVERTER_CLASSES: String = "ee/schimke/composeai/simulator/ApkClassConverter"

    /**
     * The converter's output version, in the simulator-core jar: what the stamp keys on in place of
     * the converter's bytes, so only a release that bumps it reconverts every APK.
     */
    public const val CONVERTER_VERSION: String = "$CONVERTER_CLASSES.version"
    public val SHARED_LIBRARY_PACKAGES: List<String> =
      listOf("com/google/android/wearable/", "com/google/wear/", "android/test/mock/")

    /** The index the converter writes beside [jar] (`ApkClassConverter.indexOf`). */
    public fun indexOf(jar: File): File = File(jar.parentFile, "${jar.name}.index")

    /**
     * A stamp for the converter: its version ([CONVERTER_VERSION], bumped when its output changes;
     * its own classes in a distribution without one) and the names of the shared-library classes
     * the simulator provides (so a release that does not change conversion reconverts nothing),
     * every other jar it runs from (dex2jar), and the platform jar's name and size (its content is
     * large and changes only with a new platform).
     */
    public fun converterStamp(converterJars: List<File>, platformJar: File): String =
      stamp(converterJars, "${platformJar.parentFile?.name}/${platformJar.length()}")

    /**
     * [converterStamp] without the platform: what a prebuilt bundle (`.simapp`) checks. The
     * platform jar only resolves supertypes for the converter's frames, and a conversion already
     * runs on Robolectric's `android-all` for `--sdk`, not on the jar it was converted against, so
     * a bundle made against one platform is as valid elsewhere as a cache entry is.
     */
    public fun portableConverterStamp(converterJars: List<File>): String =
      stamp(converterJars, "portable")

    /** The platform [platformJar] belongs to, by its directory: `android-36`. */
    public fun platformOf(platformJar: File): String =
      platformJar.absoluteFile.parentFile?.name ?: platformJar.name

    private fun stamp(converterJars: List<File>, platform: String): String {
      val digest = MessageDigest.getInstance("SHA-256")
      for (jar in converterJars.sortedBy { it.name }) {
        // The name without its version: a release renames every jar (`simulator-core-0.45.0.jar`)
        // while the converter in it is unchanged, and the part below already covers its content.
        digest.update(unversioned(jar.name).toByteArray())
        // Each jar's part, remembered while the jar is unchanged: the dex2jar jars are read whole.
        val part =
          FileFacts.remember(jar, "converter-jar-2") {
            val own = MessageDigest.getInstance("SHA-256")
            val isSimulatorJar =
              jar.name.startsWith("simulator-host") ||
                jar.name.startsWith("simulator-core") ||
                jar.name.startsWith("simulator-wear.") ||
                jar.name.startsWith("simulator-wear-")
            if (!isSimulatorJar || !digestConverterClasses(jar, own)) {
              jar.inputStream().use { own.update(it) }
            }
            own.digest().toHex()
          }
        digest.update(part.toByteArray())
      }
      digest.update(platform.toByteArray())
      return digest.digest().toHex().take(16)
    }

    /**
     * [name] without a trailing version: `simulator-core-0.45.0.jar` and `dex-tools-2.4.39.jar`
     * read as `simulator-core.jar` and `dex-tools.jar`.
     */
    internal fun unversioned(name: String): String = name.replace(VERSION_SUFFIX, ".jar")

    private val VERSION_SUFFIX = Regex("""-\d[0-9A-Za-z.+_-]*\.jar$""")

    /**
     * Digests what [jar] holds of the converter: its version ([CONVERTER_VERSION]) where the jar
     * has one, else its classes' bytes, and the shape of its shared-library classes ([classShape]):
     * the converter drops an APK's copy of each by name, and reads its supertypes and methods for
     * frames and method resolution, but never its code. False when it holds none of these.
     */
    private fun digestConverterClasses(jar: File, digest: MessageDigest): Boolean {
      val zip = runCatching { ZipFile(jar) }.getOrNull() ?: return false
      zip.use {
        val version =
          zip.getEntry(CONVERTER_VERSION)?.let { entry ->
            zip.getInputStream(entry).use { versionOf(it.readBytes().decodeToString()) }
          }
        val entries =
          zip
            .entries()
            .asSequence()
            .filter { entry ->
              entry.name.endsWith(".class") &&
                ((version == null && entry.name.startsWith(CONVERTER_CLASSES)) ||
                  SHARED_LIBRARY_PACKAGES.any { entry.name.startsWith(it) })
            }
            .sortedBy { it.name }
            .toList()
        version?.let { digest.update("converter-version $it\n".toByteArray()) }
        for (entry in entries) {
          digest.update(entry.name.toByteArray())
          zip.getInputStream(entry).use { input ->
            if (entry.name.startsWith(CONVERTER_CLASSES)) {
              digest.update(input)
            } else {
              val bytes = input.readBytes()
              digest.update((classShape(bytes) ?: sha256Of(bytes)).toByteArray())
            }
          }
        }
        return version != null || entries.isNotEmpty()
      }
    }

    /**
     * What the converter reads of a class (`ApkClassConverter.ClassHierarchy.Header`): its
     * superclass, whether it is an interface, its interfaces, and its instance methods by name and
     * descriptor. Not its code, which a simulator stub changes without changing a conversion. Null
     * when [bytes] is not a class file this reads.
     */
    internal fun classShape(bytes: ByteArray): String? = runCatching {
      val input = java.io.DataInputStream(bytes.inputStream())
      check(input.readInt() == 0xCAFEBABE.toInt())
      input.readUnsignedShort() // minor
      input.readUnsignedShort() // major
      val count = input.readUnsignedShort()
      val utf8 = arrayOfNulls<String>(count)
      val classNames = IntArray(count)
      var i = 1
      while (i < count) {
        when (val tag = input.readUnsignedByte()) {
          1 -> utf8[i] = input.readUTF()
          7 -> classNames[i] = input.readUnsignedShort()
          8,
          16,
          19,
          20 -> input.skipBytes(2)
          15 -> input.skipBytes(3)
          3,
          4,
          9,
          10,
          11,
          12,
          17,
          18 -> input.skipBytes(4)
          5,
          6 -> {
            input.skipBytes(8)
            i++
          }
          else -> error("constant pool tag $tag")
        }
        i++
      }
      fun className(index: Int): String? =
        if (index == 0) null else checkNotNull(utf8[classNames[index]])
      val access = input.readUnsignedShort()
      input.readUnsignedShort() // this class
      val superName = className(input.readUnsignedShort())
      val interfaces = List(input.readUnsignedShort()) { className(input.readUnsignedShort()) }
      fun members(): List<Triple<Int, String, String>> =
        List(input.readUnsignedShort()) {
          val memberAccess = input.readUnsignedShort()
          val name = checkNotNull(utf8[input.readUnsignedShort()])
          val descriptor = checkNotNull(utf8[input.readUnsignedShort()])
          repeat(input.readUnsignedShort()) {
            input.readUnsignedShort()
            input.skipBytes(input.readInt())
          }
          Triple(memberAccess, name, descriptor)
        }
      members() // fields
      val methods =
        members()
          .filter { (memberAccess, name, _) ->
            memberAccess and 0x0008 == 0 && !name.startsWith("<")
          }
          .map { (_, name, descriptor) -> name + descriptor }
          .sorted()
      "super=$superName interface=${access and 0x0200 != 0} " +
        "interfaces=${interfaces.joinToString(",")} methods=${methods.joinToString(",")}"
    }
      .getOrNull()

    private fun sha256Of(bytes: ByteArray): String =
      MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    /** `version=` of a [CONVERTER_VERSION] file; the whole file when it names none. */
    internal fun versionOf(text: String): String =
      text
        .lineSequence()
        .map { it.trim() }
        .firstOrNull { it.substringBefore('=', "").trim() == "version" }
        ?.substringAfter('=')
        ?.trim() ?: text.trim()

    /** [sha256] of [file], remembered while it is unchanged ([FileFacts]). */
    public fun rememberedSha256(file: File): String =
      FileFacts.remember(file, "sha256") { sha256(file) }

    public fun sha256(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { digest.update(it) }
      return digest.digest().toHex()
    }

    private fun MessageDigest.update(input: java.io.InputStream) {
      val buffer = ByteArray(1 shl 16)
      while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        update(buffer, 0, read)
      }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
  }
}

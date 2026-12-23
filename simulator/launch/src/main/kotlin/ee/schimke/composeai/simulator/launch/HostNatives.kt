package ee.schimke.composeai.simulator.launch

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Host (desktop) builds of the native libraries an APK carries only for Android: the index model
 * (`host-natives/index.json`), which build serves an APK, and the provisioned directory a host
 * without network reads them from. Shared by the CLI, which fetches the index and builds into its
 * cache (`HostNativesProvision`), and [AppSimulatorLauncher], which reads a directory the CLI's
 * `host-natives --dir` filled ([AppSimulatorHost.hostNativesDir]) and fetches nothing.
 *
 * A provisioned directory, like the CLI's cache, holds each build at
 * `files/<sha256>/<platform>/<file>`, and beside them the index it was filled from as
 * [PROVISIONED_INDEX].
 */
public object HostNatives {
  public const val SCHEMA: String = "compose-preview-host-natives/v1"

  /** The index a provisioned directory was filled from, at its root. */
  public const val PROVISIONED_INDEX: String = "index.json"

  public data class Index(val schema: String, val libraries: List<Library>)

  public data class Library(
    /**
     * The name the app passes to `System.loadLibrary`. Required even with [libraryPattern], which
     * takes precedence: CLIs from before patterns parse the same index and need it.
     */
    public val library: String,
    /** A regex over load names whose one group is the version (zstd-jni names its library so). */
    public val libraryPattern: String? = null,
    /** `group:name` of the Android artifact; an AndroidX one dates the APK by its marker. */
    public val artifact: String,
    /** The lowest simulated API level a build serves. */
    public val minSdk: Int = 0,
    /** The first version that no longer loads the library off Android, so needs none. */
    public val fixedIn: String? = null,
    /** System properties the library needs to find its build; `{dir}` is the build's directory. */
    public val properties: Map<String, String> = emptyMap(),
    /**
     * Only a build whose Android build IDs include the APK's library serves it, never one chosen by
     * version: React Native's libraries and an app's own share C++ types, so a near build crashes
     * where none is a plain missing library.
     */
    public val buildIdOnly: Boolean = false,
    public val builds: List<Build> = emptyList(),
  ) {
    public val versionMarker: String
      get() = "META-INF/${artifact.replace(':', '_')}.version"

    private val regex: Regex? by lazy { libraryPattern?.let(::Regex) }

    /**
     * Whether [loadName] is this library's: null when not; otherwise the version its name carries
     * ("" when the name carries none).
     */
    public fun match(loadName: String): String? =
      when (val pattern = regex) {
        null -> "".takeIf { loadName == library }
        else -> pattern.matchEntire(loadName)?.groupValues?.getOrNull(1)
      }
  }

  public data class Build(
    public val version: String,
    public val platforms: Map<String, Entry>,
    /** GNU build IDs of this version's Android libraries, every ABI: they name it exactly. */
    public val androidBuildIds: List<String> = emptyList(),
  )

  /**
   * One platform's archive: its [url] and [sha256], the library at [entry], and [files] the library
   * needs beside it (filament-jni's ANGLE `libEGL`/`libGLESv2` on macOS), extracted into the same
   * directory under their own names. Only from a `.tar.gz`.
   */
  public data class Entry(
    public val url: String,
    public val sha256: String,
    public val entry: String,
    public val files: List<String> = emptyList(),
  )

  /** How a [Choice] was matched to the APK, best first. */
  public enum class Match {
    /** The APK's library has one of the build's Android build IDs: the same binary. */
    BUILD_ID,
    /** The APK's version (marker or library name) is the build's. */
    VERSION,
    /** The nearest version, or the newest when the APK's is unknown: may not match. */
    NEAREST,
  }

  /** One library to provide: [build]'s [entry] for the APK library named [loadName]. */
  public data class Choice(
    public val library: Library,
    public val loadName: String,
    public val build: Build,
    public val entry: Entry,
    public val apkVersion: String?,
    public val match: Match,
  )

  /** What a launch adds for an APK: library directories, and the libraries' system properties. */
  public data class Resolution(
    public val dirs: List<File>,
    public val properties: Map<String, String>,
    /** The file names (`libgdx.so`) of the APK's libraries a host build stands in for. */
    public val served: Set<String> = emptySet(),
  ) {
    public companion object {
      public val NONE: Resolution = Resolution(emptyList(), emptyMap())
    }
  }

  /**
   * What an APK carries: its native libraries by load name, each with the GNU build IDs of its
   * copies (one per ABI), and its AndroidX version markers.
   */
  public data class ApkNatives(
    public val buildIds: Map<String, Set<String>>,
    public val versions: Map<String, String>,
  ) {
    public val libraries: Set<String>
      get() = buildIds.keys
  }

  /**
   * Platform token from `os.name` / `os.arch`, as the index keys builds. Null for a host no build
   * can target, an Intel Mac included ([unsupportedHost]). Pure for testing.
   */
  public fun platformToken(osName: String, osArch: String): String? {
    val os = osName.lowercase()
    val arch =
      when (osArch.lowercase()) {
        "x86_64",
        "amd64" -> "x86_64"
        "aarch64",
        "arm64" -> "arm64"
        else -> return null
      }
    return when {
      os.contains("linux") -> "linux-$arch"
      isMac(os) && arch == "arm64" -> "macos-arm64"
      os.contains("windows") && arch == "x86_64" -> "windows-x86_64"
      else -> null
    }
  }

  /**
   * Why no host build will ever target this host, for a host android-simulator does not support: an
   * Intel Mac. Null for any other host, whether or not the index has builds for it. Pure for
   * testing.
   */
  public fun unsupportedHost(osName: String, osArch: String): String? =
    if (isMac(osName.lowercase()) && osArch.lowercase() in setOf("x86_64", "amd64")) {
      INTEL_MAC_UNSUPPORTED
    } else {
      null
    }

  public const val INTEL_MAC_UNSUPPORTED: String =
    "Intel Macs are not supported; android-simulator runs on Apple silicon Macs, Linux and Windows"

  private fun isMac(os: String) = os.contains("mac") || os.contains("darwin")

  public fun currentPlatformToken(): String? =
    platformToken(System.getProperty("os.name") ?: "", System.getProperty("os.arch") ?: "")

  public fun currentUnsupportedHost(): String? =
    unsupportedHost(System.getProperty("os.name") ?: "", System.getProperty("os.arch") ?: "")

  /** `System.mapLibraryName` for [platform]: what the app's `loadLibrary(name)` looks for. */
  public fun fileName(library: String, platform: String): String =
    when {
      platform.startsWith("macos") -> "lib$library.dylib"
      platform.startsWith("windows") -> "$library.dll"
      else -> "lib$library.so"
    }

  /**
   * The build of [builds] for an APK at [version]: the exact one, else the newest older one, else
   * the oldest newer one; the newest when the version is unknown. Null when there are none.
   */
  public fun chooseBuild(builds: List<Build>, version: String?): Build? {
    if (builds.isEmpty()) return null
    val sorted = builds.sortedWith { a, b -> compareVersions(a.version, b.version) }
    if (version == null) return sorted.last()
    sorted
      .firstOrNull { it.version == version }
      ?.let {
        return it
      }
    return sorted.lastOrNull { compareVersions(it.version, version) < 0 }
      ?: sorted.firstOrNull { compareVersions(it.version, version) > 0 }
  }

  /**
   * Orders `1.2.3[-suffix]`: a pre-release suffix (`-alpha03`, `-rc01`) before its release, a
   * numeric one (zstd-jni's `1.5.7-9`) after it, suffixes part by part with numbers as numbers.
   * Mirrors `host-natives/index.py`'s `version_key`.
   */
  public fun compareVersions(a: String, b: String): Int {
    fun key(v: String): Triple<List<Int>, Int, List<String>> {
      val head = v.substringBefore('-')
      val suffix = v.substringAfter('-', "")
      val nums =
        head
          .split('.')
          .map { it.toIntOrNull() ?: 0 }
          .let { it + List(4 - it.size.coerceAtMost(4)) { 0 } }
      val rank =
        when {
          suffix.isEmpty() -> 1
          suffix.first().isDigit() -> 2
          else -> 0
        }
      return Triple(nums, rank, suffix.split('.', '-').filter { it.isNotEmpty() })
    }
    val (an, ar, ap) = key(a)
    val (bn, br, bp) = key(b)
    for (i in 0 until maxOf(an.size, bn.size)) {
      val c = an.getOrElse(i) { 0 }.compareTo(bn.getOrElse(i) { 0 })
      if (c != 0) return c
    }
    if (ar != br) return ar.compareTo(br)
    for (i in 0 until maxOf(ap.size, bp.size)) {
      val x = ap.getOrNull(i) ?: return -1
      val y = bp.getOrNull(i) ?: return 1
      val xn = x.toIntOrNull()
      val yn = y.toIntOrNull()
      val c =
        when {
          xn != null && yn != null -> xn.compareTo(yn)
          xn != null -> -1
          yn != null -> 1
          else -> x.compareTo(y)
        }
      if (c != 0) return c
    }
    return 0
  }

  /** How much of a library is read for its build ID: its notes sit just after the headers. */
  private const val ELF_PREFIX_BYTES = 256 * 1024

  /** What [apk] carries, or null when it cannot be read. */
  public fun readApk(apk: File): ApkNatives? = runCatching {
    ZipFile(apk).use { zip ->
      val entries = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
      val buildIds = mutableMapOf<String, MutableSet<String>>()
      for (entry in entries) {
        val name = entry.name
        if (!name.startsWith("lib/") || !name.endsWith(".so")) continue
        val load = name.substringAfterLast('/').removePrefix("lib").removeSuffix(".so")
        val ids = buildIds.getOrPut(load) { mutableSetOf() }
        val prefix = zip.getInputStream(entry).use { it.readNBytes(ELF_PREFIX_BYTES) }
        elfBuildId(prefix)?.let(ids::add)
      }
      val versions =
        entries
          .filter { it.name.startsWith("META-INF/") && it.name.endsWith(".version") }
          .associate { entry ->
            entry.name to zip.getInputStream(entry).use { it.readBytes().decodeToString().trim() }
          }
      ApkNatives(buildIds, versions)
    }
  }
    .getOrNull()

  /** The GNU build ID (`NT_GNU_BUILD_ID` in a `PT_NOTE`) of an ELF file's first bytes, or null. */
  public fun elfBuildId(elf: ByteArray): String? {
    if (elf.size < 64 || elf[0] != 0x7f.toByte() || elf[1] != 'E'.code.toByte()) return null
    val is64 = elf[4] == 2.toByte()
    val order = if (elf[5] == 1.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
    val buffer = ByteBuffer.wrap(elf).order(order)
    fun word(at: Int): Long = buffer.getInt(at).toLong() and 0xffffffffL
    fun addr(at: Int): Long = if (is64) buffer.getLong(at) else word(at)
    return runCatching {
      val phoff = addr(if (is64) 0x20 else 0x1C).toInt()
      val phentsize = buffer.getShort(if (is64) 0x36 else 0x2A).toInt() and 0xffff
      val phnum = buffer.getShort(if (is64) 0x38 else 0x2C).toInt() and 0xffff
      for (i in 0 until phnum) {
        val header = phoff + i * phentsize
        if (word(header) != 4L) continue // PT_NOTE
        val offset = addr(header + if (is64) 8 else 4).toInt()
        val size = addr(header + if (is64) 32 else 16).toInt()
        var pos = offset
        val end = minOf(offset + size, elf.size)
        while (pos + 12 <= end) {
          val nameSize = word(pos).toInt()
          val descSize = word(pos + 4).toInt()
          val type = word(pos + 8)
          val desc = pos + 12 + ((nameSize + 3) and 3.inv())
          if (
            type == 3L &&
              nameSize >= 3 &&
              String(elf, pos + 12, 3, Charsets.US_ASCII) == "GNU" &&
              desc + descSize <= elf.size
          ) {
            return@runCatching elf.copyOfRange(desc, desc + descSize).joinToString("") {
              "%02x".format(it)
            }
          }
          pos = desc + ((descSize + 3) and 3.inv())
        }
      }
      null
    }
      .getOrNull()
  }

  /**
   * What [apk] at [sdk] gets on [platform] from [index]: one [Choice] per library it carries that
   * the index has a build of. The build is the one sharing a build ID with the APK's copy; else the
   * one at the APK's version (its AndroidX marker, or the version in the library's name); else the
   * nearest, or the newest when the version is unknown, logged as possibly not matching. Pure.
   */
  public fun plan(
    apk: ApkNatives,
    sdk: Int,
    index: Index,
    platform: String,
    log: (String) -> Unit = {},
  ): List<Choice> =
    index.libraries.flatMap { library ->
      if (sdk < library.minSdk) return@flatMap emptyList()
      apk.buildIds.mapNotNull { (loadName, ids) ->
        val named = library.match(loadName) ?: return@mapNotNull null
        val version = apk.versions[library.versionMarker] ?: named.ifEmpty { null }
        if (version != null && library.fixedIn != null) {
          if (compareVersions(version, library.fixedIn) >= 0) return@mapNotNull null
        }
        val candidates = library.builds.filter { platform in it.platforms }
        val byId = candidates.firstOrNull { build -> build.androidBuildIds.any { it in ids } }
        if (byId == null && library.buildIdOnly) {
          if (candidates.isNotEmpty()) {
            log("host-natives: no $loadName build for ${library.artifact} has this APK's build ID")
          }
          return@mapNotNull null
        }
        val build = byId ?: chooseBuild(candidates, version) ?: return@mapNotNull null
        val match =
          when {
            byId != null -> Match.BUILD_ID
            version == build.version -> Match.VERSION
            else -> Match.NEAREST
          }
        if (match == Match.NEAREST) {
          log(
            "host-natives: no $loadName build for ${library.artifact} " +
              "${version ?: "(version unknown)"} on $platform; using ${build.version}'s, which " +
              "may not match",
          )
        }
        Choice(library, loadName, build, build.platforms.getValue(platform), version, match)
      }
    }

  /** The load name a build's [entry] provides: the library's, else its file's (a pattern's). */
  public fun loadNameOf(library: Library, entry: Entry): String =
    if (library.libraryPattern == null) library.library
    else entry.entry.substringAfterLast('/').removePrefix("lib").substringBeforeLast('.')

  /** Where [choice]'s build lives under a cache or provisioned directory [root]. */
  public fun buildDir(root: File, choice: Choice, platform: String): File =
    File(root, "files/${choice.entry.sha256}/$platform")

  /** Whether [dir] ([buildDir]) holds [choice]'s library and every file it needs beside it. */
  public fun isComplete(dir: File, choice: Choice, platform: String): Boolean =
    isComplete(dir, choice.loadName, choice.entry, platform)

  private fun isComplete(dir: File, loadName: String, entry: Entry, platform: String): Boolean =
    File(dir, fileName(loadName, platform)).isFile &&
      entry.files.all { File(dir, it.substringAfterLast('/')).isFile }

  /**
   * [index] with only the builds [root] holds for [platform]: what a provisioned directory can
   * serve, so [plan] chooses among those (the nearest, when the APK's own version is not there).
   */
  public fun provisionedOnly(index: Index, root: File, platform: String): Index =
    index.copy(
      libraries =
        index.libraries.map { library ->
          library.copy(
            builds =
              library.builds.filter { build ->
                val entry = build.platforms[platform] ?: return@filter false
                isComplete(
                  File(root, "files/${entry.sha256}/$platform"),
                  loadNameOf(library, entry),
                  entry,
                  platform,
                )
              },
          )
        },
    )

  /**
   * [choices] less JNA's own build and those of libraries an app opens through JNA (they name a
   * `jna.` property).
   */
  public fun withoutJna(choices: List<Choice>): List<Choice> = choices.filterNot {
    it.library.properties.keys.any { key -> key.startsWith("jna.") }
  }

  /**
   * What [plan] chose, from the [choices] [dirOf] finds a build of: the directories in order, each
   * once, and the libraries' properties with `{dir}` filled in. A search path (a property named
   * `*.library.path`, such as JNA's `jna.library.path`, which several UniFFI libraries in one APK
   * each need) joins every library's value, in order, rather than keeping the last.
   */
  public fun resolution(choices: List<Choice>, dirOf: (Choice) -> File?): Resolution {
    val dirs = mutableListOf<File>()
    val properties = linkedMapOf<String, String>()
    val served = linkedSetOf<String>()
    for (choice in choices) {
      val dir = dirOf(choice) ?: continue
      served += "lib${choice.loadName}.so"
      if (dir !in dirs) dirs += dir
      for ((key, value) in choice.library.properties) {
        properties[key] = joined(key, properties[key], value.replace("{dir}", dir.absolutePath))
      }
    }
    return Resolution(dirs, properties, served)
  }

  /**
   * [before] and then [after], as [resolution] combines libraries' properties: a search path (a
   * property named `*.library.path`) joins the values of both, in order, each directory once; any
   * other property takes [after]'s value.
   */
  public fun joinProperties(
    before: Map<String, String>,
    after: Map<String, String>,
  ): Map<String, String> {
    val properties = LinkedHashMap(before)
    for ((key, value) in after) properties[key] = joined(key, properties[key], value)
    return properties
  }

  private fun joined(key: String, before: String?, value: String): String =
    if (before == null || !key.endsWith(".library.path")) value
    else
      before
        .split(File.pathSeparator)
        .plus(value.split(File.pathSeparator))
        .distinct()
        .joinToString(
          File.pathSeparator,
        )

  /**
   * The host builds for [apk] at [sdk] from a provisioned, read-only directory [root] (its
   * [PROVISIONED_INDEX] and `files/`), fetching nothing and writing nothing there. Chosen as [plan]
   * chooses, among the builds the directory holds: a directory filled with each library's newest
   * build serves an APK at an older version that newest one, with a note that it may not match.
   *
   * A library whose load name carries its version (zstd-jni's `zstd-jni-1.5.7-18`) asks for a file
   * of that name, which a nearer build in [root] is not called: such a build is copied under the
   * APK's name into [aliasRoot]'s `files/<sha256>/<platform>/` (the CLI cache's layout), and
   * skipped, with a note, when there is none. [Resolution.NONE] when the APK has no native code,
   * the directory has no index, or [platform] is null.
   */
  public fun fromDirectory(
    root: File,
    apk: File,
    sdk: Int,
    platform: String? = currentPlatformToken(),
    aliasRoot: File? = null,
    /** Whether JNA runs in the ELF loader ([ElfLoader.runsJna]): then no host build of JNA's. */
    ownJna: Boolean = false,
    log: (String) -> Unit = {},
  ): Resolution {
    val natives = readApk(apk) ?: return Resolution.NONE
    if (natives.libraries.isEmpty() || platform == null) return Resolution.NONE
    val indexFile = File(root, PROVISIONED_INDEX)
    val index =
      runCatching { parseIndex(indexFile.readText()) }
        .onFailure { log("host-natives: cannot read $indexFile (${it.message}); skipping") }
        .getOrNull() ?: return Resolution.NONE
    val planned = plan(natives, sdk, provisionedOnly(index, root, platform), platform, log)
    val choices = if (ownJna) withoutJna(planned) else planned
    for (loadName in natives.libraries - choices.map { it.loadName }.toSet()) {
      if (index.libraries.any { it.match(loadName) != null }) {
        log("host-natives: no $loadName build for $platform is provisioned in $root; skipping")
      }
    }
    return resolution(choices) { choice ->
      val dir = buildDir(root, choice, platform)
      if (isComplete(dir, choice, platform)) return@resolution dir
      val alias = aliasRoot?.let { aliasUnderLoadName(dir, it, choice, platform) }
      if (alias == null) {
        log(
          "host-natives: ${choice.loadName} has no file of its name in $root and no writable " +
            "directory to alias it in; skipping",
        )
      }
      alias
    }
  }

  /**
   * [choice]'s build, provisioned in [dir] under its own load name, copied with the files beside it
   * into [aliasRoot] under the APK's: the directory, or null when it cannot be.
   */
  private fun aliasUnderLoadName(
    dir: File,
    aliasRoot: File,
    choice: Choice,
    platform: String,
  ): File? = runCatching {
    val target = buildDir(aliasRoot, choice, platform)
    if (isComplete(target, choice, platform)) return@runCatching target
    val own = File(dir, fileName(loadNameOf(choice.library, choice.entry), platform))
    if (!own.isFile) return@runCatching null
    target.mkdirs()
    for (name in choice.entry.files.map { it.substringAfterLast('/') }) {
      copyReplacing(File(dir, name), File(target, name))
    }
    // The library last: its arrival marks the alias complete.
    copyReplacing(own, File(target, fileName(choice.loadName, platform)))
    target
  }
    .getOrNull()

  private fun copyReplacing(from: File, to: File) {
    val tmp = File(to.parentFile, ".${to.name}-${System.nanoTime()}")
    try {
      from.copyTo(tmp, overwrite = true)
      java.nio.file.Files.move(
        tmp.toPath(),
        to.toPath(),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
      )
    } finally {
      tmp.delete()
    }
  }

  private val json = Json { ignoreUnknownKeys = true }

  /**
   * Parses `index.json`. Unknown fields are ignored and later ones are optional, so an older CLI
   * reads a newer index.
   *
   * @throws IllegalArgumentException for a malformed index or another schema.
   */
  public fun parseIndex(text: String): Index {
    val root = json.parseToJsonElement(text).obj("index")
    val schema = root.string("schema") ?: throw IllegalArgumentException("the index has no schema")
    require(schema == SCHEMA) { "unknown index schema $schema" }
    val libraries =
      root.array("libraries").map { element ->
        val library = element.obj("library")
        Library(
          library = library.requireString("library"),
          libraryPattern = library.string("libraryPattern"),
          artifact = library.requireString("artifact"),
          minSdk = (library["minSdk"] as? JsonPrimitive)?.intOrNull ?: 0,
          fixedIn = library.string("fixedIn"),
          properties =
            (library["properties"] as? JsonObject).orEmpty().mapValues { (key, value) ->
              (value as? JsonPrimitive)?.content
                ?: throw IllegalArgumentException("property $key is not a string")
            },
          buildIdOnly = (library["buildIdOnly"] as? JsonPrimitive)?.booleanOrNull ?: false,
          builds =
            library.array("builds").map { b ->
              val build = b.obj("build")
              Build(
                version = build.requireString("version"),
                platforms =
                  build.objOrEmpty("platforms").mapValues { (_, e) ->
                    val entry = e.obj("platform")
                    Entry(
                      url = entry.requireString("url"),
                      sha256 = entry.requireString("sha256"),
                      entry = entry.requireString("entry"),
                      files = entry.array("files").map { it.primitive("file") },
                    )
                  },
                androidBuildIds = build.array("androidBuildIds").map { it.primitive("build ID") },
              )
            },
        )
      }
    return Index(schema, libraries)
  }

  private fun JsonElement.obj(what: String): JsonObject =
    this as? JsonObject ?: throw IllegalArgumentException("$what is not an object")

  private fun JsonElement.primitive(what: String): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content
      ?: throw IllegalArgumentException("$what is not a string")

  private fun JsonObject.string(key: String): String? =
    when (val value = this[key]) {
      null,
      JsonNull -> null
      else -> value.primitive(key)
    }

  private fun JsonObject.requireString(key: String): String =
    string(key) ?: throw IllegalArgumentException("missing $key")

  private fun JsonObject.array(key: String): List<JsonElement> =
    when (val value = this[key]) {
      null,
      JsonNull -> emptyList()
      is JsonArray -> value
      else -> throw IllegalArgumentException("$key is not an array")
    }

  private fun JsonObject.objOrEmpty(key: String): Map<String, JsonElement> =
    when (val value = this[key]) {
      null,
      JsonNull -> emptyMap()
      else -> value.obj(key)
    }
}

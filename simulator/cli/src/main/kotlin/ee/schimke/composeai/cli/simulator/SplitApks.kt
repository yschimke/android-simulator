package ee.schimke.composeai.cli.simulator

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * An app delivered as split APKs — a bundletool `.apks`, APKMirror's `.apkm`, APKPure's `.xapk`, a
 * zip or directory of APKs, or an `adb install-multiple` session — merged into the one APK the
 * simulator runs, as a universal APK would be built.
 *
 * Which APKs: in a `.apks`, the variant for the highest SDK the simulator can run that the set
 * targets, and in it every install-time module's master and config splits (all densities, languages
 * and ABIs, so the merged APK serves any device configuration) and install-time asset packs.
 * Elsewhere, every APK of the app's package; the base is the one whose manifest names no `split`.
 *
 * What is merged:
 * - `resources.arsc`, by [ArscMerger];
 * - the splits' `classes*.dex`, numbered after the base's (a feature module's code);
 * - the splits' native libraries and assets, and any other file the base lacks;
 * - the base's manifest, signature files and APK Signing Block, so the merged APK keeps the app's
 *   signing certificates (which the simulator reports, unverified).
 *
 * A feature module's manifest is not merged into the base's: its activities and services are not
 * declared, although its code and resources are present.
 */
internal object SplitApks {

  class Unsupported(message: String) : Exception(message)

  /** What a merge used. */
  data class Merged(
    val apk: File,
    val packageName: String,
    val base: String,
    val splits: List<String>,
  )

  val BUNDLE_EXTENSIONS = setOf("apks", "apkm", "xapk")

  /** Bumped when the merge's output changes, so cached merges are made again. */
  const val VERSION = 1

  /** Whether [file] is a set of split APKs rather than one APK. */
  fun isBundle(file: File): Boolean {
    if (file.isDirectory)
      return file.listFiles { f -> f.name.endsWith(".apk") }.orEmpty().isNotEmpty()
    if (!file.isFile) return false
    if (file.extension.lowercase() in BUNDLE_EXTENSIONS) return true
    if (file.extension.lowercase() != "zip") return false
    return runCatching {
        ZipFile(file).use { zip ->
          zip.getEntry("AndroidManifest.xml") == null &&
            zip.entries().asSequence().any { it.name.endsWith(".apk") }
        }
      }
      .getOrDefault(false)
  }

  /**
   * [bundle] merged into one APK under [cacheDir], made once per bundle content; [sdk] picks a
   * `.apks` variant.
   */
  fun ensure(bundle: File, cacheDir: File, sdk: Int): Merged {
    val key = sha256(bundle).take(24)
    val dir = File(cacheDir, "$key-v$VERSION-sdk$sdk").apply { mkdirs() }
    // One merge per key: threads of this JVM on its lock, other processes on the file's (a second
    // file lock from the same JVM would throw).
    val jvmLock = locks.computeIfAbsent(dir.canonicalPath) { ReentrantLock() }
    jvmLock.lock()
    try {
      RandomAccessFile(File(dir, "merge.lock"), "rw").use { lockFile ->
        lockFile.channel.lock().use {
          return mergeLocked(bundle, dir, sdk)
        }
      }
    } finally {
      jvmLock.unlock()
    }
  }

  private val locks = ConcurrentHashMap<String, ReentrantLock>()

  private fun mergeLocked(bundle: File, dir: File, sdk: Int): Merged {
    val apk = File(dir, "merged.apk")
    val info = File(dir, "merged.txt")
    if (apk.isFile && info.isFile) {
      val lines = info.readLines()
      return Merged(apk, lines[0], lines[1], lines.drop(2))
    }
    val work = Files.createTempDirectory(dir.toPath(), "parts").toFile()
    val partial = File.createTempFile("merged", ".partial", dir)
    try {
      val parts = extract(bundle, work, sdk)
      val merged = merge(parts, partial)
      Files.move(partial.toPath(), apk.toPath(), StandardCopyOption.REPLACE_EXISTING)
      // Written last: a merge is cached once both are there.
      info.writeText((listOf(merged.packageName, merged.base) + merged.splits).joinToString("\n"))
      return merged.copy(apk = apk)
    } finally {
      partial.delete()
      work.deleteRecursively()
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Reading a set

  /** The APKs of [bundle] to merge, written under [work]. */
  fun extract(bundle: File, work: File, sdk: Int): List<File> {
    if (bundle.isDirectory) {
      return bundle
        .listFiles { f -> f.isFile && f.name.endsWith(".apk") }
        .orEmpty()
        .sortedBy { it.name }
    }
    ZipFile(bundle).use { zip ->
      val paths =
        zip.getEntry("toc.pb")?.let { toc ->
          zip.getInputStream(toc).use { apksPaths(it.readBytes(), sdk) }
        }
          ?: zip
            .entries()
            .asSequence()
            .filter { !it.isDirectory && it.name.endsWith(".apk") }
            .map { it.name }
            .toList()
      if (paths.isEmpty()) throw Unsupported("${bundle.name} has no APKs")
      val workCanonical = work.canonicalFile.toPath()
      return paths.mapIndexed { i, path ->
        if ('\\' in path) {
          throw Unsupported("${bundle.name} has invalid APK entry path: $path")
        }
        val entry =
          zip.getEntry(path) ?: throw Unsupported("${bundle.name} lists $path but lacks it")
        val rawName = path.substringAfterLast('/')
        if (rawName.isEmpty() || rawName == "." || rawName == ".." || ".." in rawName) {
          throw Unsupported("${bundle.name} has invalid APK entry path: $path")
        }
        val out = File(work, "%03d-%s".format(i, rawName))
        if (!out.canonicalFile.toPath().startsWith(workCanonical)) {
          throw Unsupported("${bundle.name} entry escapes extraction directory: $path")
        }
        try {
          zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
        } catch (e: Exception) {
          throw Unsupported(
            "cannot read $path from ${bundle.name} (${e.message}); an encrypted .apkm, from older " +
              "versions of APKMirror's installer, cannot be read",
          )
        }
        out
      }
    }
  }

  /**
   * The APK paths of a bundletool `toc.pb` to install on a device of [sdk]: the variant targeting
   * the highest minimum SDK at or below it (else the lowest), and in it the install-time modules'
   * splits and install-time asset packs' slices. A standalone APK, where the variant is one, alone.
   */
  internal fun apksPaths(toc: ByteArray, sdk: Int): List<String> {
    class Variant(val minSdk: Int, val paths: List<String>, val standalone: String?)
    val variants = mutableListOf<Variant>()
    val assetPaths = mutableListOf<String>()
    for ((field, value) in Proto(toc).fields()) {
      when (field) {
        1 -> { // Variant
          var minSdk = 0
          val paths = mutableListOf<String>()
          var standalone: String? = null
          for ((vf, variantField) in Proto(msg(value)).fields()) {
            when (vf) {
              1 -> minSdk = variantMinSdk(msg(variantField)) // VariantTargeting
              2 -> { // ApkSet
                var installTime = true
                val setPaths = mutableListOf<String>()
                for ((sf, sv) in Proto(msg(variantField)).fields()) {
                  when (sf) {
                    1 -> installTime = deliveryInstallTime(msg(sv), deliveryField = 6)
                    2 -> {
                      val (path, isStandalone) = apkPath(msg(sv))
                      if (isStandalone) standalone = path else if (path != null) setPaths += path
                    }
                  }
                }
                if (installTime) paths += setPaths
              }
            }
          }
          variants += Variant(minSdk, paths, standalone)
        }
        3 -> { // AssetSliceSet
          var installTime = false
          val setPaths = mutableListOf<String>()
          for ((sf, sv) in Proto(msg(value)).fields()) {
            when (sf) {
              1 -> installTime = deliveryInstallTime(msg(sv), deliveryField = 4)
              2 -> apkPath(msg(sv)).first?.let { setPaths += it }
            }
          }
          if (installTime) assetPaths += setPaths
        }
      }
    }
    if (variants.isEmpty()) throw Unsupported("the .apks lists no variants")
    val fitting = variants.filter { it.minSdk <= sdk }
    val chosen = fitting.maxByOrNull { it.minSdk } ?: variants.minBy { it.minSdk }
    chosen.standalone?.let {
      return listOf(it)
    }
    return chosen.paths + assetPaths
  }

  private fun variantMinSdk(targeting: ByteArray): Int {
    for ((f, v) in Proto(targeting).fields()) {
      if (f != 1) continue // SdkVersionTargeting
      for ((sf, sv) in Proto(msg(v)).fields()) {
        if (sf != 1) continue // SdkVersion value
        for ((mf, mv) in Proto(msg(sv)).fields()) {
          if (mf != 1) continue // Int32Value min
          for ((xf, xv) in Proto(msg(mv)).fields()) if (xf == 1) return (xv as Long).toInt()
        }
      }
    }
    return 0
  }

  /** Whether module metadata says install-time: its delivery type, else not on-demand. */
  private fun deliveryInstallTime(metadata: ByteArray, deliveryField: Int): Boolean {
    var delivery = 0L
    var onDemand = false
    for ((f, v) in Proto(metadata).fields()) {
      if (f == deliveryField) delivery = v as Long
      if (f == 2) onDemand = (v as Long) != 0L
    }
    return if (delivery != 0L) delivery == 1L else !onDemand
  }

  /** An ApkDescription's path, and whether it is a standalone APK. */
  private fun apkPath(description: ByteArray): Pair<String?, Boolean> {
    var path: String? = null
    var standalone = false
    for ((f, v) in Proto(description).fields()) {
      if (f == 2) path = String(msg(v), StandardCharsets.UTF_8)
      if (f == 4) standalone = true
    }
    return path to standalone
  }

  private fun msg(value: Any): ByteArray = value as ByteArray

  /** A protobuf message's fields: varints as Long, length-delimited as ByteArray. */
  private class Proto(private val bytes: ByteArray) {
    fun fields(): Sequence<Pair<Int, Any>> = sequence {
      var p = 0
      fun varint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
          val b = bytes[p++].toInt() and 0xff
          result = result or ((b and 0x7f).toLong() shl shift)
          if (b and 0x80 == 0) return result
          shift += 7
        }
      }
      while (p < bytes.size) {
        val tag = varint()
        val field = (tag ushr 3).toInt()
        when ((tag and 7).toInt()) {
          0 -> yield(field to varint())
          1 -> p += 8
          2 -> {
            val len = varint().toInt()
            yield(field to bytes.copyOfRange(p, p + len))
            p += len
          }
          5 -> p += 4
          else -> throw Unsupported("a malformed toc.pb")
        }
      }
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Merging

  private class Part(val file: File, val packageName: String, val split: String?)

  /** [apks] merged into [out]. */
  fun merge(apks: List<File>, out: File): Merged {
    val parts = apks.map { f ->
      val manifest =
        ZipFile(f).use { zip ->
          zip.getEntry("AndroidManifest.xml")?.let { e ->
            zip.getInputStream(e).use { it.readBytes() }
          }
        } ?: throw Unsupported("${f.name} has no AndroidManifest.xml")
      val (pkg, split) = manifestIdentity(manifest)
      Part(f, pkg, split)
    }
    val bases = parts.filter { it.split == null }
    val base =
      bases.singleOrNull()
        ?: throw Unsupported(
          if (bases.isEmpty()) "no base APK (every APK names a split)"
          else "more than one base APK: ${bases.joinToString { it.file.name }}",
        )
    val splits = parts.filter { it !== base && it.packageName == base.packageName }
    val foreign = parts.filter { it !== base && it.packageName != base.packageName }
    if (foreign.isNotEmpty()) {
      throw Unsupported("APKs of another package: ${foreign.joinToString { it.file.name }}")
    }

    ZipFile(base.file).use { baseZip ->
      val splitZips = splits.map { ZipFile(it.file) }
      try {
        // The tables of the base and every split, merged into the first there is: a base with no
        // resources may have feature splits that bring some.
        val tables =
          (listOf(baseZip) + splitZips).mapNotNull { z ->
            z.getEntry("resources.arsc")?.let { e -> z.getInputStream(e).use { it.readBytes() } }
          }
        val arsc =
          when {
            tables.isEmpty() -> null
            tables.size == 1 -> tables.single()
            else ->
              try {
                ArscMerger.merge(tables.first(), tables.drop(1))
              } catch (u: ArscMerger.Unsupported) {
                throw Unsupported("cannot merge resources.arsc: ${u.message}")
              }
          }
        // Service descriptors of the base and its splits, joined: a provider a feature module
        // registers is found as one the base registers.
        val services = linkedMapOf<String, LinkedHashSet<String>>()
        fun collectService(name: String, bytes: ByteArray) {
          val lines = services.getOrPut(name) { linkedSetOf() }
          String(bytes, StandardCharsets.UTF_8).lineSequence().forEach { line ->
            if (line.substringBefore('#').isNotBlank()) lines += line.trim()
          }
        }
        val written = mutableSetOf<String>()
        var dexCount = 0
        CountingZip(out).use { zip ->
          for (entry in baseZip.entries()) {
            if (entry.isDirectory) continue
            if (entry.name.startsWith(SERVICES)) {
              collectService(entry.name, baseZip.getInputStream(entry).use { it.readBytes() })
              continue
            }
            val bytes =
              if (entry.name == "resources.arsc") arsc!!
              else baseZip.getInputStream(entry).use { it.readBytes() }
            if (isDex(entry.name)) dexCount++
            zip.put(entry.name, bytes, entry.method == ZipEntry.STORED)
            written += entry.name
          }
          if (arsc != null && written.add("resources.arsc")) {
            zip.put("resources.arsc", arsc, stored = true)
          }
          for (z in splitZips) {
            val dexes = mutableListOf<Pair<String, ByteArray>>()
            for (entry in z.entries()) {
              val name = entry.name
              if (entry.isDirectory || name in SPLIT_ONLY || isSignatureFile(name)) continue
              val bytes = z.getInputStream(entry).use { it.readBytes() }
              when {
                name.startsWith(SERVICES) -> collectService(name, bytes)
                isDex(name) -> dexes += name to bytes
                written.add(name) -> zip.put(name, bytes, entry.method == ZipEntry.STORED)
              }
            }
            // A feature module's code, after the base's: classesN.dex continues the numbering.
            for ((_, bytes) in dexes.sortedBy { dexIndex(it.first) }) {
              dexCount++
              val name = if (dexCount == 1) "classes.dex" else "classes$dexCount.dex"
              zip.put(name, bytes, stored = false)
              written += name
            }
          }
          for ((name, lines) in services) {
            zip.put(name, (lines.joinToString("\n") + "\n").toByteArray(), stored = false)
          }
        }
      } finally {
        splitZips.forEach { it.close() }
      }
    }
    copySigningBlock(base.file, out)
    return Merged(out, base.packageName, base.file.name, splits.map { it.split!! })
  }

  /**
   * [apk] without its code (`classes*.dex`), written to [out]: every other entry as it was (stored
   * entries aligned again), and its APK Signing Block, so the app's certificates are still
   * reported. What a prebuilt bundle ([SimulatorBundle]) runs from, since its classes are
   * converted.
   */
  internal fun withoutCode(apk: File, out: File) {
    ZipFile(apk).use { zip ->
      CountingZip(out).use { written ->
        for (entry in zip.entries()) {
          if (entry.isDirectory || isDex(entry.name)) continue
          val bytes = zip.getInputStream(entry).use { it.readBytes() }
          written.put(entry.name, bytes, entry.method == ZipEntry.STORED)
        }
      }
    }
    copySigningBlock(apk, out)
  }

  /** Entries a split carries that describe the split itself, not the app. */
  private val SPLIT_ONLY = setOf("AndroidManifest.xml", "resources.arsc", "stamp-cert-sha256")

  private const val SERVICES = "META-INF/services/"

  /** A split's JAR-signature file, which signs the split, not the app (the base's are kept). */
  private fun isSignatureFile(name: String): Boolean {
    if (!name.startsWith("META-INF/")) return false
    val rest = name.removePrefix("META-INF/")
    if ("/" in rest) return rest.startsWith("com/android/")
    return rest == "MANIFEST.MF" ||
      rest.startsWith("CERT.") ||
      listOf(".SF", ".RSA", ".DSA", ".EC").any { rest.uppercase().endsWith(it) }
  }

  private fun isDex(name: String) = Regex("classes\\d*\\.dex").matches(name)

  private fun dexIndex(name: String) =
    name.removePrefix("classes").removeSuffix(".dex").ifEmpty { "1" }.toInt()

  /**
   * A zip written with each stored entry's data aligned, as zipalign leaves an APK: 4 bytes, and a
   * page for a native library, so the platform can map it in place. The padding is an extra field
   * (`0xd935`, zipalign's).
   */
  private class CountingZip(file: File) : AutoCloseable {
    private class Counter(out: OutputStream) : FilterOutputStream(out) {
      var count = 0L

      override fun write(b: Int) {
        out.write(b)
        count++
      }

      override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        count += len
      }
    }

    private val counter = Counter(file.outputStream().buffered())
    private val zip = ZipOutputStream(counter)

    fun put(name: String, bytes: ByteArray, stored: Boolean) {
      val entry = ZipEntry(name)
      entry.time = DOS_EPOCH
      if (stored) {
        val crc = CRC32().apply { update(bytes) }
        entry.method = ZipEntry.STORED
        entry.size = bytes.size.toLong()
        entry.compressedSize = bytes.size.toLong()
        entry.crc = crc.value
        val align = if (name.endsWith(".so")) 4096 else 4
        zip.flush()
        val nameLength = name.toByteArray(StandardCharsets.UTF_8).size
        val start = counter.count + 30 + nameLength + 6
        val pad = ((align - (start % align)) % align).toInt()
        val extra = ByteBuffer.allocate(6 + pad).order(ByteOrder.LITTLE_ENDIAN)
        extra.putShort(0xd935.toShort())
        extra.putShort((2 + pad).toShort())
        extra.putShort(align.toShort())
        entry.extra = extra.array()
      } else {
        entry.method = ZipEntry.DEFLATED
      }
      zip.putNextEntry(entry)
      zip.write(bytes)
      zip.closeEntry()
    }

    override fun close() = zip.close()

    companion object {
      private const val DOS_EPOCH = 315532800000L // 1980-01-01, zip's earliest
    }
  }

  /**
   * The base APK's Signing Block (v2, v3), placed before [merged]'s central directory as in a
   * signed APK. Its digests no longer match, which the simulator, reading certificates only, does
   * not check.
   */
  private fun copySigningBlock(base: File, merged: File) {
    val block = signingBlock(base) ?: return
    RandomAccessFile(merged, "rw").use { f ->
      val bytes = ByteArray(f.length().toInt()).also { f.readFully(it) }
      val eocd = eocdOffset(bytes) ?: return
      val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
      val cdOffset = buffer.getInt(eocd + 16)
      buffer.putInt(eocd + 16, cdOffset + block.size)
      f.seek(0)
      f.setLength(0)
      f.write(bytes, 0, cdOffset)
      f.write(block)
      f.write(bytes, cdOffset, bytes.size - cdOffset)
    }
  }

  private fun signingBlock(apk: File): ByteArray? {
    val bytes = apk.readBytes()
    val eocd = eocdOffset(bytes) ?: return null
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val cdOffset = b.getInt(eocd + 16)
    if (cdOffset < 32) return null
    val magic = String(bytes, cdOffset - 16, 16, StandardCharsets.US_ASCII)
    if (magic != "APK Sig Block 42") return null
    val sizeInFooter = b.getLong(cdOffset - 24)
    val start = cdOffset - (sizeInFooter + 8).toInt()
    if (start < 0) return null
    return bytes.copyOfRange(start, cdOffset)
  }

  private fun eocdOffset(bytes: ByteArray): Int? {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    for (i in bytes.size - 22 downTo maxOf(0, bytes.size - 22 - 0xffff)) {
      if (b.getInt(i) == 0x06054b50) return i
    }
    return null
  }

  // -----------------------------------------------------------------------------------------------
  // Manifests

  /** The `package` and `split` attributes of a binary manifest's root element. */
  internal fun manifestIdentity(xml: ByteArray): Pair<String, String?> {
    val b = ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN)
    var strings = emptyList<String>()
    var o = b.getShort(2).toInt() and 0xffff
    while (o + 8 <= xml.size) {
      val type = b.getShort(o).toInt() and 0xffff
      val headerSize = b.getShort(o + 2).toInt() and 0xffff
      val size = b.getInt(o + 4)
      if (size <= 0) break
      when (type) {
        0x0001 -> strings = pool(b, o)
        0x0102 -> { // the first element: <manifest>
          val ext = o + headerSize
          val attrStart = b.getShort(ext + 8).toInt() and 0xffff
          val attrSize = b.getShort(ext + 10).toInt() and 0xffff
          val count = b.getShort(ext + 12).toInt() and 0xffff
          var pkg = ""
          var split: String? = null
          for (i in 0 until count) {
            val a = ext + attrStart + i * attrSize
            val name = strings.getOrNull(b.getInt(a + 4))
            val raw = b.getInt(a + 8)
            val dataType = b.get(a + 15).toInt() and 0xff
            val data = b.getInt(a + 16)
            val value =
              strings.getOrNull(raw) ?: if (dataType == 0x03) strings.getOrNull(data) else null
            when (name) {
              "package" -> pkg = value ?: ""
              "split" -> split = value
            }
          }
          return pkg to split
        }
      }
      o += size
    }
    throw Unsupported("a manifest without a root element")
  }

  private fun pool(b: ByteBuffer, o: Int): List<String> {
    val headerSize = b.getShort(o + 2).toInt() and 0xffff
    val count = b.getInt(o + 8)
    val utf8 = b.getInt(o + 16) and 0x100 != 0
    val stringsStart = b.getInt(o + 20)
    return List(count) { i ->
      var p = o + stringsStart + b.getInt(o + headerSize + i * 4)
      if (utf8) {
        p += if (b.get(p).toInt() and 0x80 != 0) 2 else 1
        var len = b.get(p).toInt() and 0xff
        if (len and 0x80 != 0) {
          len = ((len and 0x7f) shl 8) or (b.get(p + 1).toInt() and 0xff)
          p += 2
        } else {
          p += 1
        }
        val bytes = ByteArray(len) { b.get(p + it) }
        String(bytes, StandardCharsets.UTF_8)
      } else {
        var len = b.getShort(p).toInt() and 0xffff
        if (len and 0x8000 != 0) {
          len = ((len and 0x7fff) shl 16) or (b.getShort(p + 2).toInt() and 0xffff)
          p += 4
        } else {
          p += 2
        }
        String(CharArray(len) { b.getChar(p + it * 2) })
      }
    }
  }

  private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    if (file.isDirectory) {
      file
        .listFiles()
        .orEmpty()
        .sortedBy { it.name }
        .forEach { f ->
          digest.update(f.name.toByteArray())
          if (f.isFile) f.inputStream().use { input -> updateFrom(digest, input) }
        }
    } else {
      file.inputStream().use { updateFrom(digest, it) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  private fun updateFrom(digest: MessageDigest, input: java.io.InputStream) {
    val buffer = ByteArray(1 shl 16)
    while (true) {
      val n = input.read(buffer)
      if (n < 0) break
      digest.update(buffer, 0, n)
    }
  }
}

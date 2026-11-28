package ee.schimke.composeai.cli.simulator

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Merges the `resources.arsc` of a base APK and its splits into one table, as a universal APK's.
 *
 * A config split (density, language) carries the same package (`0x7f`) with only its own
 * configurations' `RES_TABLE_TYPE` chunks, and its own global value pool, type pool and key pool.
 * On a device the AssetManager loads every split and joins packages with the same id; here they
 * become one table:
 * - the global value pools are joined (styled strings first, as a pool requires), and the key pools
 *   of packages with the same id appended to the base's;
 * - every `RES_TABLE_TYPE` chunk — the base's and the splits' — is decoded and written again with
 *   its string and key references renumbered. It is written dense, with 32-bit offsets and full
 *   entries, whatever its encoding was (sparse, 16-bit offsets, compact entries): every reader
 *   accepts that;
 * - `RES_TABLE_TYPE_SPEC` flags are joined, so a configuration a split adds marks its entries as
 *   varying by it; a type the base has no spec for takes the split's;
 * - two chunks of one type and configuration become one, the base's entries winning;
 * - a split's package with an id the base lacks (a feature module's `0x7e`) is added whole;
 * - a package's `typeIdOffset` is applied as it is read, so tables that number their types from
 *   different offsets agree, and the merged package is written with none.
 *
 * A table it cannot read or join throws [Unsupported].
 */
internal object ArscMerger {

  class Unsupported(message: String) : Exception(message)

  private const val RES_STRING_POOL_TYPE = 0x0001
  private const val RES_TABLE_TYPE = 0x0002
  private const val RES_TABLE_PACKAGE_TYPE = 0x0200
  private const val RES_TABLE_TYPE_TYPE = 0x0201
  private const val RES_TABLE_TYPE_SPEC_TYPE = 0x0202

  private const val UTF8_FLAG = 0x100
  private const val TYPE_FLAG_SPARSE = 0x01
  private const val TYPE_FLAG_OFFSET16 = 0x02
  private const val ENTRY_FLAG_COMPLEX = 0x0001
  private const val ENTRY_FLAG_COMPACT = 0x0008
  private const val TYPE_STRING = 0x03
  private const val NO_ENTRY = -1
  /** `ResTable_package.typeIdOffset`, in a header of at least 288 bytes. */
  private const val TYPE_ID_OFFSET = 284

  fun merge(base: ByteArray, splits: List<ByteArray>): ByteArray {
    val tables = listOf(parseTable(base)) + splits.map(::parseTable)
    // The global value pool: every table's styled strings, then every table's plain ones.
    val global = mergePools(tables.map { it.pool })
    val packages = linkedMapOf<Int, MergedPackage>()
    for ((t, table) in tables.withIndex()) {
      val remapGlobal = global.remaps[t]
      for (pkg in table.packages) {
        val merged = packages[pkg.id]
        if (merged == null) {
          packages[pkg.id] = MergedPackage(pkg, remapGlobal)
        } else {
          merged.add(pkg, remapGlobal)
        }
      }
    }
    return writeTable(global.pool, packages.values.map { it.write() })
  }

  /**
   * Every entry of [arsc], one line each: package, `type/key`, configuration (hex), and the value
   * with strings resolved (and their style spans), or a map's items. For checking a merge: the
   * merged table's lines are the base's and the splits' together.
   */
  internal fun describe(arsc: ByteArray): List<String> {
    val table = parseTable(arsc)
    fun str(i: Int): String {
      val s = table.pool.strings.getOrNull(i) ?: return "<bad string $i>"
      val spans =
        s.spans?.joinToString("") {
          " " + (table.pool.strings.getOrNull(it[0])?.value) + ":" + it[1] + "," + it[2]
        }
      return "\"" + s.value + "\"" + (spans ?: "")
    }
    fun value(v: Value) = if (v.dataType == TYPE_STRING) str(v.data) else "t${v.dataType}:${v.data}"
    val out = mutableListOf<String>()
    for (pkg in table.packages) {
      for (chunk in pkg.chunks) {
        if (chunk !is TypeChunk) continue
        val type = pkg.typePool.strings.getOrNull(chunk.id - 1)?.value
        val config = chunk.config.joinToString("") { "%02x".format(it) }.trimEnd('0')
        for ((index, e) in chunk.entries) {
          val key = pkg.keyPool.strings.getOrNull(e.key)?.value
          val body =
            e.value?.let(::value)
              ?: ("parent=${e.parent} " + e.map.joinToString(" ") { (n, v) -> "$n=" + value(v) })
          out += "${pkg.id} $type/$key#$index [$config] $body"
        }
      }
    }
    return out
  }

  /**
   * [arsc] written again with each package's types numbered from [offset] + 1 rather than 1, as a
   * table with that `typeIdOffset`: its type pool loses its first [offset] names. The same entries
   * under the same resource ids; for checking that a merge reads the offset.
   */
  internal fun withTypeIdOffset(arsc: ByteArray, offset: Int): ByteArray {
    val table = parseTable(arsc)
    val packages =
      table.packages.map { pkg ->
        if (pkg.header.size < TYPE_ID_OFFSET + 4) throw Unsupported("a header without the field")
        val header = pkg.header.copyOf()
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(TYPE_ID_OFFSET, offset)
        val chunks =
          pkg.chunks.map { chunk ->
            when (chunk) {
              is Spec -> Spec(chunk.id - offset, chunk.res0, chunk.flags)
              is TypeChunk ->
                TypeChunk(
                  chunk.id - offset,
                  chunk.headerSize,
                  chunk.config,
                  chunk.entries,
                  chunk.entryCount,
                )
              else -> chunk
            }
          }
        if (chunks.any { (it is Spec && it.id < 1) || (it is TypeChunk && it.id < 1) }) {
          throw Unsupported("a type below the offset $offset")
        }
        val pool = Pool(pkg.typePool.strings.drop(offset), pkg.typePool.utf8)
        MergedPackage(
            Pkg(pkg.id, header, pool, pkg.keyPool, chunks),
            IntArray(table.pool.strings.size) { it },
          )
          .write()
      }
    return writeTable(table.pool, packages)
  }

  /**
   * One value of a resource in one configuration: the configuration's `ResTable_config` bytes, the
   * value's type and data, and the string it names when it is a string (a file-backed resource's
   * path, such as `res/mipmap-xxhdpi-v4/ic_launcher.png`). A bag (a style, an array) has no value
   * of its own and is left out.
   */
  internal class ResValue(
    val config: ByteArray,
    val dataType: Int,
    val data: Int,
    val string: String?,
  ) {
    private fun u16(at: Int): Int =
      if (config.size < at + 2) 0
      else (config[at].toInt() and 0xff) or ((config[at + 1].toInt() and 0xff) shl 8)

    /** The configuration's language (`de`), or empty for the default. */
    val language: String
      get() =
        if (config.size < 10 || config[8].toInt() == 0) ""
        else String(byteArrayOf(config[8], config[9]), StandardCharsets.US_ASCII)

    /** Its density: 0 for none given, 0xfffe for `anydpi`, 0xffff for `nodpi`. */
    val density: Int
      get() = u16(14)

    /** Its `-v<n>` qualifier, or 0. */
    val sdkVersion: Int
      get() = u16(24)

    /** True when the configuration qualifies nothing but density and SDK version. */
    val onlyDensityOrSdk: Boolean
      get() {
        if (config.size < 8) return true
        for (i in 4 until config.size) {
          if (i in 14..15 || i in 24..25) continue
          if (config[i].toInt() != 0) return false
        }
        return true
      }
  }

  /** Every resource's values in [arsc], by resource id, in table order. */
  internal fun values(arsc: ByteArray): Map<Int, List<ResValue>> {
    val table = parseTable(arsc)
    val out = linkedMapOf<Int, MutableList<ResValue>>()
    for (pkg in table.packages) {
      for (chunk in pkg.chunks) {
        if (chunk !is TypeChunk) continue
        for ((index, e) in chunk.entries) {
          val v = e.value ?: continue
          val id = ((pkg.id and 0xff) shl 24) or ((chunk.id and 0xff) shl 16) or (index and 0xffff)
          val string =
            if (v.dataType == TYPE_STRING) table.pool.strings.getOrNull(v.data)?.value else null
          out.getOrPut(id) { mutableListOf() } += ResValue(chunk.config, v.dataType, v.data, string)
        }
      }
    }
    return out
  }

  // -----------------------------------------------------------------------------------------------
  // String pools

  /** One string of a pool, and its style spans (name index into the same pool, first, last). */
  private class PoolString(val value: String, val spans: List<IntArray>?)

  private class Pool(val strings: List<PoolString>, val utf8: Boolean) {
    val styleCount: Int
      get() = strings.indexOfFirst { it.spans == null }.let { if (it < 0) strings.size else it }
  }

  private class MergedPools(val pool: Pool, val remaps: List<IntArray>)

  /** [pools] joined; each pool's old index to its new one. Styled strings stay first. */
  private fun mergePools(pools: List<Pool>): MergedPools {
    val remaps = pools.map { IntArray(it.strings.size) }
    val out = mutableListOf<Pair<Int, Int>>() // (pool, index)
    for ((p, pool) in pools.withIndex()) {
      for (i in 0 until pool.styleCount) out += p to i
    }
    for ((p, pool) in pools.withIndex()) {
      for (i in pool.styleCount until pool.strings.size) out += p to i
    }
    for ((n, ref) in out.withIndex()) remaps[ref.first][ref.second] = n
    val strings = out.map { (p, i) ->
      val s = pools[p].strings[i]
      // A span's name is a string of the same pool, renumbered with it.
      PoolString(
        s.value,
        s.spans?.map { span -> intArrayOf(remaps[p][span[0]], span[1], span[2]) },
      )
    }
    return MergedPools(Pool(strings, pools.firstOrNull()?.utf8 ?: true), remaps)
  }

  private fun parsePool(b: ByteBuffer, offset: Int): Pool {
    if (u16(b, offset) != RES_STRING_POOL_TYPE) throw Unsupported("expected a string pool")
    val headerSize = u16(b, offset + 2)
    val count = b.getInt(offset + 8)
    val styleCount = b.getInt(offset + 12)
    val flags = b.getInt(offset + 16)
    val stringsStart = b.getInt(offset + 20)
    val stylesStart = b.getInt(offset + 24)
    val utf8 = flags and UTF8_FLAG != 0
    val strings = ArrayList<PoolString>(count)
    for (i in 0 until count) {
      val at = offset + stringsStart + b.getInt(offset + headerSize + i * 4)
      val value = if (utf8) readUtf8(b, at) else readUtf16(b, at)
      var spans: List<IntArray>? = null
      if (i < styleCount) {
        var s = offset + stylesStart + b.getInt(offset + headerSize + count * 4 + i * 4)
        val list = mutableListOf<IntArray>()
        while (b.getInt(s) != -1) {
          list += intArrayOf(b.getInt(s), b.getInt(s + 4), b.getInt(s + 8))
          s += 12
        }
        spans = list
      }
      strings += PoolString(value, spans)
    }
    return Pool(strings, utf8)
  }

  private fun readUtf8(b: ByteBuffer, at: Int): String {
    var p = at
    // The UTF-16 length, then the UTF-8 byte length: each one or two bytes.
    p += if (b.get(p).toInt() and 0x80 != 0) 2 else 1
    var len = b.get(p).toInt() and 0xff
    if (len and 0x80 != 0) {
      len = ((len and 0x7f) shl 8) or (b.get(p + 1).toInt() and 0xff)
      p += 2
    } else {
      p += 1
    }
    val bytes = ByteArray(len)
    for (i in 0 until len) bytes[i] = b.get(p + i)
    return String(bytes, StandardCharsets.UTF_8)
  }

  private fun readUtf16(b: ByteBuffer, at: Int): String {
    var p = at
    var len = u16(b, p)
    if (len and 0x8000 != 0) {
      len = ((len and 0x7fff) shl 16) or u16(b, p + 2)
      p += 4
    } else {
      p += 2
    }
    val chars = CharArray(len) { b.getChar(p + it * 2) }
    return String(chars)
  }

  private fun writePool(pool: Pool): ByteArray {
    val data = ByteArrayOutputStream()
    val offsets = IntArray(pool.strings.size)
    for ((i, s) in pool.strings.withIndex()) {
      offsets[i] = data.size()
      if (pool.utf8) {
        val bytes = s.value.toByteArray(StandardCharsets.UTF_8)
        writeLength8(data, s.value.length)
        writeLength8(data, bytes.size)
        data.write(bytes)
        data.write(0)
      } else {
        val len = s.value.length
        if (len > 0x7fff) {
          le16(data, 0x8000 or (len ushr 16))
          le16(data, len and 0xffff)
        } else {
          le16(data, len)
        }
        for (c in s.value) le16(data, c.code)
        le16(data, 0)
      }
    }
    while (data.size() % 4 != 0) data.write(0)
    val styleCount = pool.styleCount
    val styles = ByteArrayOutputStream()
    val styleOffsets = IntArray(styleCount)
    for (i in 0 until styleCount) {
      styleOffsets[i] = styles.size()
      for (span in pool.strings[i].spans!!) span.forEach { le32(styles, it) }
      le32(styles, -1)
    }
    if (styleCount > 0) {
      le32(styles, -1)
      le32(styles, -1)
    }
    val headerSize = 28
    val stringsStart = headerSize + 4 * (pool.strings.size + styleCount)
    val stylesStart = if (styleCount > 0) stringsStart + data.size() else 0
    val size = stringsStart + data.size() + styles.size()
    val out = ByteArrayOutputStream(size)
    le16(out, RES_STRING_POOL_TYPE)
    le16(out, headerSize)
    le32(out, size)
    le32(out, pool.strings.size)
    le32(out, styleCount)
    le32(out, if (pool.utf8) UTF8_FLAG else 0)
    le32(out, stringsStart)
    le32(out, stylesStart)
    offsets.forEach { le32(out, it) }
    styleOffsets.forEach { le32(out, it) }
    data.writeTo(out)
    styles.writeTo(out)
    return out.toByteArray()
  }

  private fun writeLength8(out: ByteArrayOutputStream, length: Int) {
    if (length > 0x7fff) throw Unsupported("a string of $length is too long for a UTF-8 pool")
    if (length > 0x7f) {
      out.write(0x80 or (length ushr 8))
      out.write(length and 0xff)
    } else {
      out.write(length)
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Tables and packages

  private class Table(val pool: Pool, val packages: List<Pkg>)

  /** A `RES_TABLE_TYPE_TYPE` chunk, decoded: its config's bytes, and entries by index. */
  private class TypeChunk(
    val id: Int,
    val headerSize: Int,
    val config: ByteArray,
    val entries: MutableMap<Int, Entry>,
    var entryCount: Int,
  ) {
    val configKey: String
      get() = "$id:" + config.joinToString("") { "%02x".format(it) }
  }

  /** An entry: key, flags (never compact), and a value or a map of values. */
  private class Entry(
    val key: Int,
    val flags: Int,
    val value: Value?,
    val parent: Int,
    val map: List<Pair<Int, Value>>,
  )

  private class Value(val res0: Int, val dataType: Int, val data: Int)

  /** A spec chunk: its id and per-entry configuration flags. */
  private class Spec(val id: Int, val res0: Int, val flags: IntArray)

  private class Pkg(
    val id: Int,
    val header: ByteArray,
    val typePool: Pool,
    val keyPool: Pool,
    /** In order: specs, types, and other chunks kept raw. */
    val chunks: List<Any>,
  )

  private fun parseTable(bytes: ByteArray): Table {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (bytes.size < 12 || u16(b, 0) != RES_TABLE_TYPE) throw Unsupported("not a resource table")
    val headerSize = u16(b, 2)
    val size = minOf(b.getInt(4), bytes.size)
    var pool: Pool? = null
    val packages = mutableListOf<Pkg>()
    var o = headerSize
    while (o + 8 <= size) {
      val type = u16(b, o)
      val chunkSize = b.getInt(o + 4)
      if (chunkSize < 8 || o + chunkSize > size) throw Unsupported("a malformed chunk at $o")
      when (type) {
        RES_STRING_POOL_TYPE -> pool = parsePool(b, o)
        RES_TABLE_PACKAGE_TYPE -> packages += parsePackage(b, o, chunkSize)
      }
      o += chunkSize
    }
    return Table(pool ?: throw Unsupported("a table without a value pool"), packages)
  }

  private fun parsePackage(b: ByteBuffer, start: Int, size: Int): Pkg {
    val headerSize = u16(b, start + 2)
    val id = b.getInt(start + 8)
    val header = ByteArray(headerSize)
    for (i in 0 until headerSize) header[i] = b.get(start + i)
    val localTypes = parsePool(b, start + b.getInt(start + 268))
    val keyPool = parsePool(b, start + b.getInt(start + 276))
    if (keyPool.styleCount > 0) throw Unsupported("a styled key pool")
    // A package's type ids are its chunks' plus its typeIdOffset, and its type pool starts at the
    // first of them (LoadedArsc). Every package is read at offset 0, so that the same type has
    // the same id and pool index in the base and in each split: the pool is led by placeholders
    // for the types below the offset, and the chunks' ids raised by it.
    val typeIdOffset = if (headerSize >= TYPE_ID_OFFSET + 4) b.getInt(start + TYPE_ID_OFFSET) else 0
    if (typeIdOffset !in 0..0xfe) throw Unsupported("a type id offset of $typeIdOffset")
    if (typeIdOffset > 0) {
      for (i in TYPE_ID_OFFSET until TYPE_ID_OFFSET + 4) header[i] = 0
    }
    val typePool =
      if (typeIdOffset == 0) localTypes
      else
        Pool(
          List(typeIdOffset) { PoolString("?${it + 1}", null) } + localTypes.strings,
          localTypes.utf8,
        )
    val chunks = mutableListOf<Any>()
    var o = start + headerSize
    while (o + 8 <= start + size) {
      val type = u16(b, o)
      val chunkSize = b.getInt(o + 4)
      if (chunkSize < 8 || o + chunkSize > start + size) throw Unsupported("a malformed chunk")
      when (type) {
        RES_STRING_POOL_TYPE -> Unit // the type and key pools, read above
        RES_TABLE_TYPE_SPEC_TYPE -> {
          val count = b.getInt(o + 12)
          val flags = IntArray(count) { b.getInt(o + u16(b, o + 2) + it * 4) }
          val id = (b.get(o + 8).toInt() and 0xff) + typeIdOffset
          if (id > 0xff) throw Unsupported("type id $id")
          chunks += Spec(id, b.get(o + 9).toInt() and 0xff, flags)
        }
        RES_TABLE_TYPE_TYPE -> chunks += parseType(b, o, typeIdOffset)
        else -> chunks += ByteArray(chunkSize).also { for (i in it.indices) it[i] = b.get(o + i) }
      }
      o += chunkSize
    }
    return Pkg(id, header, typePool, keyPool, chunks)
  }

  private fun parseType(b: ByteBuffer, o: Int, typeIdOffset: Int): TypeChunk {
    val headerSize = u16(b, o + 2)
    val id = (b.get(o + 8).toInt() and 0xff) + typeIdOffset
    if (id > 0xff) throw Unsupported("type id $id")
    val flags = b.get(o + 9).toInt() and 0xff
    val entryCount = b.getInt(o + 12)
    val entriesStart = b.getInt(o + 16)
    val config = ByteArray(headerSize - 20).also { for (i in it.indices) it[i] = b.get(o + 20 + i) }
    val offsets = mutableMapOf<Int, Int>()
    val table = o + headerSize
    when {
      flags and TYPE_FLAG_SPARSE != 0 ->
        for (i in 0 until entryCount) {
          // (entry index, offset / 4) pairs, for the entries present only.
          offsets[u16(b, table + i * 4)] = u16(b, table + i * 4 + 2) * 4
        }
      flags and TYPE_FLAG_OFFSET16 != 0 ->
        for (i in 0 until entryCount) {
          val off = u16(b, table + i * 2)
          if (off != 0xffff) offsets[i] = off * 4
        }
      else ->
        for (i in 0 until entryCount) {
          val off = b.getInt(table + i * 4)
          if (off != NO_ENTRY) offsets[i] = off
        }
    }
    val entries = sortedMapOf<Int, Entry>()
    var count = if (flags and TYPE_FLAG_SPARSE != 0) 0 else entryCount
    for ((index, off) in offsets) {
      entries[index] = parseEntry(b, o + entriesStart + off)
      count = maxOf(count, index + 1)
    }
    return TypeChunk(id, headerSize, config, entries, count)
  }

  private fun parseEntry(b: ByteBuffer, at: Int): Entry {
    val flags = u16(b, at + 2)
    if (flags and ENTRY_FLAG_COMPACT != 0) {
      // {u16 key, u16 flags (data type in the high byte), u32 data}.
      return Entry(
        u16(b, at),
        flags and 0xff and ENTRY_FLAG_COMPACT.inv(),
        Value(0, flags ushr 8, b.getInt(at + 4)),
        0,
        emptyList(),
      )
    }
    val size = u16(b, at)
    val key = b.getInt(at + 4)
    if (flags and ENTRY_FLAG_COMPLEX != 0) {
      val parent = b.getInt(at + 8)
      val count = b.getInt(at + 12)
      var m = at + size
      val map = ArrayList<Pair<Int, Value>>(count)
      repeat(count) {
        map += b.getInt(m) to readValue(b, m + 4)
        m += 12
      }
      return Entry(key, flags, null, parent, map)
    }
    return Entry(key, flags, readValue(b, at + size), 0, emptyList())
  }

  private fun readValue(b: ByteBuffer, at: Int) =
    Value(b.get(at + 2).toInt() and 0xff, b.get(at + 3).toInt() and 0xff, b.getInt(at + 4))

  /** A package being merged: the base's, joined by its splits' of the same id. */
  private class MergedPackage(base: Pkg, remapGlobal: IntArray) {
    private val header = base.header
    /** Type names by id - 1; a split's pool names a type it lacks `?N`, a placeholder. */
    private val typeNames = base.typePool.strings.map { it.value }.toMutableList()
    private val utf8Types = base.typePool.utf8
    private val keyStrings = base.keyPool.strings.toMutableList()
    private val utf8Keys = base.keyPool.utf8
    private val specs = linkedMapOf<Int, Spec>()
    private val types = linkedMapOf<String, TypeChunk>()
    private val raw = mutableListOf<ByteArray>()

    init {
      for (chunk in base.chunks) {
        when (chunk) {
          is Spec -> specs[chunk.id] = chunk
          is TypeChunk -> addType(chunk, remapGlobal, keysOffset = 0)
          is ByteArray -> raw += chunk
        }
      }
    }

    fun add(split: Pkg, remapGlobal: IntArray) {
      for ((i, theirs) in split.typePool.strings.withIndex()) {
        val name = theirs.value
        if (isPlaceholder(name)) continue
        while (typeNames.size <= i) typeNames += "?${typeNames.size + 1}"
        val ours = typeNames[i]
        when {
          isPlaceholder(ours) -> typeNames[i] = name
          ours != name ->
            throw Unsupported("type ${i + 1} is \"$name\" in a split and \"$ours\" in the base")
        }
      }
      val keysOffset = keyStrings.size
      keyStrings += split.keyPool.strings
      for (chunk in split.chunks) {
        when (chunk) {
          is Spec -> {
            val ours = specs[chunk.id]
            if (ours == null) {
              specs[chunk.id] = chunk
            } else {
              // Varying by a configuration the split adds: the flags of both.
              val n = maxOf(ours.flags.size, chunk.flags.size)
              val joined =
                IntArray(n) {
                  (ours.flags.getOrElse(it) { 0 }) or (chunk.flags.getOrElse(it) { 0 })
                }
              specs[chunk.id] = Spec(ours.id, ours.res0, joined)
            }
          }
          is TypeChunk -> addType(chunk, remapGlobal, keysOffset)
          // A split's library and overlayable chunks restate the base's.
          is ByteArray -> Unit
        }
      }
    }

    private fun addType(chunk: TypeChunk, remapGlobal: IntArray, keysOffset: Int) {
      val renumbered =
        chunk.entries.mapValuesTo(sortedMapOf()) { (_, e) ->
          Entry(
            e.key + keysOffset,
            e.flags,
            e.value?.let { remap(it, remapGlobal) },
            e.parent,
            e.map.map { (name, v) -> name to remap(v, remapGlobal) },
          )
        }
      val existing = types[chunk.configKey]
      if (existing == null) {
        types[chunk.configKey] =
          TypeChunk(chunk.id, chunk.headerSize, chunk.config, renumbered, chunk.entryCount)
      } else {
        for ((index, entry) in renumbered) existing.entries.putIfAbsent(index, entry)
        existing.entryCount = maxOf(existing.entryCount, chunk.entryCount)
      }
    }

    private fun remap(v: Value, remapGlobal: IntArray): Value =
      if (v.dataType == TYPE_STRING) {
        if (v.data < 0 || v.data >= remapGlobal.size) {
          throw Unsupported("a string reference ${v.data} beyond its pool")
        }
        Value(v.res0, v.dataType, remapGlobal[v.data])
      } else {
        v
      }

    fun write(): ByteArray {
      val typeBytes = writePool(Pool(typeNames.map { PoolString(it, null) }, utf8Types))
      val keyBytes = writePool(Pool(keyStrings, utf8Keys))
      val body = ByteArrayOutputStream()
      val hb = ByteBuffer.wrap(header.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
      // A spec precedes its types, as readers expect.
      for ((id, spec) in specs) {
        val ofType = types.values.filter { it.id == id }
        body.write(writeSpec(spec, ofType.maxOfOrNull { it.entryCount }, ofType.size))
        for (type in ofType) body.write(writeType(type, spec.flags.size))
      }
      for (type in types.values.filter { it.id !in specs }) {
        throw Unsupported("type ${type.id} has no spec")
      }
      raw.forEach { body.write(it) }
      val size = header.size + typeBytes.size + keyBytes.size + body.size()
      hb.putInt(4, size)
      hb.putInt(268, header.size)
      hb.putInt(276, header.size + typeBytes.size)
      val out = ByteArrayOutputStream(size)
      out.write(hb.array())
      out.write(typeBytes)
      out.write(keyBytes)
      body.writeTo(out)
      return out.toByteArray()
    }

    private fun writeSpec(spec: Spec, typeEntries: Int?, typesCount: Int): ByteArray {
      val count = maxOf(spec.flags.size, typeEntries ?: 0)
      val out = ByteArrayOutputStream()
      le16(out, RES_TABLE_TYPE_SPEC_TYPE)
      le16(out, 16)
      le32(out, 16 + count * 4)
      out.write(spec.id)
      out.write(spec.res0)
      // `typesCount`: how many type chunks follow, which newer readers size by.
      le16(out, typesCount)
      le32(out, count)
      for (i in 0 until count) le32(out, spec.flags.getOrElse(i) { 0 })
      return out.toByteArray()
    }

    private fun writeType(type: TypeChunk, specCount: Int): ByteArray {
      val count = maxOf(type.entryCount, specCount)
      val entries = ByteArrayOutputStream()
      val offsets = IntArray(count) { NO_ENTRY }
      for ((index, e) in type.entries) {
        offsets[index] = entries.size()
        if (e.value == null) {
          le16(entries, 16)
          le16(entries, e.flags or ENTRY_FLAG_COMPLEX)
          le32(entries, e.key)
          le32(entries, e.parent)
          le32(entries, e.map.size)
          for ((name, v) in e.map) {
            le32(entries, name)
            writeValue(entries, v)
          }
        } else {
          le16(entries, 8)
          le16(entries, e.flags and ENTRY_FLAG_COMPLEX.inv())
          le32(entries, e.key)
          writeValue(entries, e.value)
        }
      }
      val headerSize = type.headerSize
      val entriesStart = headerSize + count * 4
      val out = ByteArrayOutputStream()
      le16(out, RES_TABLE_TYPE_TYPE)
      le16(out, headerSize)
      le32(out, entriesStart + entries.size())
      out.write(type.id)
      out.write(0) // dense, 32-bit offsets
      le16(out, 0)
      le32(out, count)
      le32(out, entriesStart)
      out.write(type.config)
      offsets.forEach { le32(out, it) }
      entries.writeTo(out)
      return out.toByteArray()
    }

    private fun writeValue(out: ByteArrayOutputStream, v: Value) {
      le16(out, 8)
      out.write(v.res0)
      out.write(v.dataType)
      le32(out, v.data)
    }
  }

  /** aapt2's name, in a split's type pool, for a type the split has no entries of. */
  private fun isPlaceholder(name: String) = name.startsWith("?")

  private fun writeTable(pool: Pool, packages: List<ByteArray>): ByteArray {
    val poolBytes = writePool(pool)
    val size = 12 + poolBytes.size + packages.sumOf { it.size }
    val out = ByteArrayOutputStream(size)
    le16(out, RES_TABLE_TYPE)
    le16(out, 12)
    le32(out, size)
    le32(out, packages.size)
    out.write(poolBytes)
    packages.forEach { out.write(it) }
    return out.toByteArray()
  }

  // -----------------------------------------------------------------------------------------------

  private fun u16(b: ByteBuffer, at: Int) = b.getShort(at).toInt() and 0xffff

  private fun le16(out: ByteArrayOutputStream, v: Int) {
    out.write(v and 0xff)
    out.write((v ushr 8) and 0xff)
  }

  private fun le32(out: ByteArrayOutputStream, v: Int) {
    out.write(v and 0xff)
    out.write((v ushr 8) and 0xff)
    out.write((v ushr 16) and 0xff)
    out.write((v ushr 24) and 0xff)
  }
}

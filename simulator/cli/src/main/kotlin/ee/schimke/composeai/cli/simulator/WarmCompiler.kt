package ee.schimke.composeai.cli.simulator

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.Writer
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * A `--project` session's Kotlin compiler, kept warm between reloads: an edit to a few `.kt` files
 * compiles those files alone, in seconds, where Gradle's compile can take most of a minute (a
 * Kotlin Multiplatform module rebuilds every source for an edit to a shared source set, KT-62686).
 *
 * - **What it compiles with.** Every Gradle build the session runs asks the Kotlin plugin to print
 *   each compilation's arguments ([ARGUMENTS_PROPERTY]); [captured] keeps them, by output
 *   directory. The compiler is the project's own `kotlin-compiler-embeddable`, at the version those
 *   arguments name, from the Gradle cache, in a process of its own ([KotlinCompileWorker]) that
 *   stays up.
 * - **What it compiles.** The `.kt` files changed since the last build, each with the compilation
 *   it belongs to, and nothing else: the module's own output on the class path (and as a friend
 *   path, for `internal`) stands in for its other files. The multiplatform fragment arguments are
 *   left out, since the other fragments' declarations come from that output. Into a directory of
 *   its own, so the module's `.kotlin_module`, which lists every file's top-level declarations, is
 *   never replaced by one listing these files only.
 * - **When it hands over to Gradle** ([Result.Fallback]): before a build has shown it the
 *   arguments; for a file added or removed, a change to anything but a `.kt` file (resources, Java,
 *   build scripts) or to a file no compilation it saw lists; when the compile fails (Gradle then
 *   reports the errors as they are); and when an edit changes or removes what other files may use:
 *   a class's supertypes or access, or a non-private member's signature, access or constant value.
 *   Added members and classes are fine. What it cannot see is a changed body of an `inline`
 *   function other files call; a `reload` with `full` covers that.
 *
 * The classes it writes land where Gradle's Kotlin compile writes, so the reload's diff, overlay
 * and hot swap take them as they take Gradle's.
 */
internal class WarmCompiler(
  private val projectDir: File,
  private val workDir: File,
  private val log: (String) -> Unit,
  /** The directories whose files a build compiles: every module's `src/`. */
  private val sourceDirs: () -> List<File>,
  /** The `java` the compiler runs on; null hands every compile to Gradle. */
  private val java: File? = findJava(),
  private val gradleHome: File = gradleUserHome(),
  /** Whether [built] starts the compiler in the background, ahead of the first edit. */
  private val warmUp: Boolean = true,
) : AutoCloseable {

  /** One Kotlin compilation, as the Kotlin plugin ran it. */
  data class Compilation(
    val outputDir: File,
    /** Its arguments without the sources, the output directory and the fragment arguments. */
    val arguments: List<String>,
    val sources: Set<File>,
    val kotlinVersion: String?,
  ) {
    /**
     * Whether an annotation processor (KSP, kapt) generates part of it: its sources include their
     * output. A processor reads declarations and their annotations, never function bodies.
     */
    val processed: Boolean
      get() = sources.any { file -> PROCESSOR_OUTPUTS.any { it in file.invariantSeparatorsPath } }

    /**
     * The source directories of an Android or JVM module's compilation, from where it writes: the
     * Kotlin plugin hands such a compilation's `.kt` files to its incremental compiler apart from
     * the arguments it prints, which list only Java sources (a multiplatform one lists them all, in
     * its fragments). `…/<module>/build/intermediates/built_in_kotlinc/<component>/…` and
     * `…/build/tmp/kotlin-classes/<component>` are a variant's or its `AndroidTest` component's:
     * `src/main`, each flavor's, the build type's and the variant's (or the `androidTest…` ones);
     * `…/build/classes/kotlin/main` is a JVM module's `src/main`.
     */
    val sourceRoots: List<File>
      get() {
        val path = outputDir.absoluteFile.invariantSeparatorsPath
        val at = path.indexOf("/build/")
        if (at < 0) return emptyList()
        val module = File(path.substring(0, at))
        val rest = path.substring(at + "/build/".length).split('/')
        val component =
          when {
            rest.size > 2 && rest[0] == "intermediates" && rest[1] == "built_in_kotlinc" -> rest[2]
            rest.size > 2 && rest[0] == "tmp" && rest[1] == "kotlin-classes" -> rest[2]
            rest.size > 2 && rest[0] == "classes" && rest[1] == "kotlin" && rest[2] == "main" ->
              "main"
            else -> return emptyList()
          }
        val test = component.endsWith("AndroidTest")
        val variant = component.removeSuffix("AndroidTest")
        val words = variant.split(Regex("(?=[A-Z])")).map { it.replaceFirstChar(Char::lowercase) }
        val sets =
          if (variant == "main") listOf("main")
          else {
            val single = words.filter { it.isNotEmpty() }
            val names = LinkedHashSet<String>()
            if (!test) names += "main"
            single.forEach { names += it }
            names += variant
            if (test)
              listOf("androidTest") +
                names.map { "androidTest" + it.replaceFirstChar(Char::uppercase) }
            else names.toList()
          }
        return sets.flatMap { set ->
          listOf(File(module, "src/$set/kotlin"), File(module, "src/$set/java"))
        }
      }

    /**
     * Whether it compiles a module's tests (`…AndroidTest`, `…UnitTest`, a JVM `test`): within a
     * module, tests compile against the main code and never the other way.
     */
    val isTest: Boolean
      get() {
        val path = outputDir.absoluteFile.invariantSeparatorsPath
        val at = path.indexOf("/build/")
        if (at < 0) return false
        return path.substring(at + "/build/".length).split('/').any {
          it == "test" || it.endsWith("Test")
        }
      }

    /** Whether [file] is one of this compilation's sources. */
    fun lists(file: File): Boolean =
      file in sources || sourceRoots.any { file.absoluteFile.startsWith(it.absoluteFile) }
  }

  /** What [compile] did. */
  sealed interface Result {
    /** [files] compiled into their compilations' output directories. */
    data class Compiled(val files: List<File>, val classes: Int, val ms: Long) : Result

    /** Gradle compiles this one, because of [reason]. */
    data class Fallback(val reason: String) : Result
  }

  private val compilations = LinkedHashMap<File, Compilation>()

  /** Every source and build script, by content: what the compilations' outputs were built from. */
  private var built: Map<File, Long>? = null

  /**
   * The output directories this compiler has written since the last build. Other modules compile
   * against jars Gradle bundled from them (`bundle…ClassesToCompileJar`), which still hold the
   * classes as Gradle compiled them, so these go ahead of those jars on every compile.
   */
  private val modified = LinkedHashSet<File>()
  private var worker: Worker? = null
  private var generation = 0

  /** A line a build printed: a compilation's arguments, when it is one. */
  fun captured(line: String) {
    val at = line.indexOf(ARGUMENTS_PREFIX)
    if (at < 0) return
    val compilation = parse(line.substring(at + ARGUMENTS_PREFIX.length)) ?: return
    synchronized(this) { compilations[compilation.outputDir] = compilation }
  }

  /** A build succeeded: the outputs are the sources as they are now. */
  @Synchronized
  fun built() {
    built = scan()
    modified.clear()
    if (worker == null && warmUp && compilations.isNotEmpty()) {
      Thread({ warmUp() }, "warm-compile-warm-up").apply { isDaemon = true }.start()
    }
  }

  /**
   * A build failed: a Kotlin compile that fails may have cleared its output directory first (a
   * multiplatform module's rebuild does), so the outputs are no base until a build succeeds.
   */
  @Synchronized
  fun failed() {
    built = null
    modified.clear()
  }

  /** What this compiler has learned, for a later process to [restore]: `--android-test` runs. */
  @Synchronized
  fun save(file: File) {
    val json = buildJsonObject {
      put(
        "compilations",
        JsonArray(
          compilations.values.map { c ->
            buildJsonObject {
              put("outputDir", c.outputDir.path)
              put("arguments", JsonArray(c.arguments.map(::JsonPrimitive)))
              put("sources", JsonArray(c.sources.map { JsonPrimitive(it.path) }))
              c.kotlinVersion?.let { put("kotlinVersion", it) }
            }
          },
        ),
      )
      built?.let { stamps ->
        put(
          "built",
          JsonObject(stamps.entries.associate { (f, crc) -> f.path to JsonPrimitive(crc) }),
        )
      }
      put("modified", JsonArray(modified.map { JsonPrimitive(it.path) }))
    }
    file.parentFile?.mkdirs()
    val partial = File(file.path + ".partial-${ProcessHandle.current().pid()}")
    partial.writeText(json.toString())
    if (!partial.renameTo(file)) {
      file.delete()
      partial.renameTo(file)
    }
  }

  /** What [save] wrote; nothing is restored from a file that cannot be read. */
  @Synchronized
  fun restore(file: File) {
    val json =
      runCatching { Json.parseToJsonElement(file.readText()) as JsonObject }.getOrNull() ?: return
    fun strings(element: Any?): List<String> =
      (element as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    val restored =
      (json["compilations"] as? JsonArray).orEmpty().mapNotNull { element ->
        val c = element as? JsonObject ?: return@mapNotNull null
        val output = (c["outputDir"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        Compilation(
          File(output),
          strings(c["arguments"]),
          strings(c["sources"]).map(::File).toSet(),
          (c["kotlinVersion"] as? JsonPrimitive)?.contentOrNull,
        )
      }
    compilations.clear()
    restored.forEach { compilations[it.outputDir] = it }
    built =
      (json["built"] as? JsonObject)?.let { stamps ->
        stamps.entries
          .mapNotNull { (path, crc) ->
            (crc as? JsonPrimitive)?.content?.toLongOrNull()?.let { File(path) to it }
          }
          .toMap()
      }
    modified.clear()
    strings(json["modified"]).forEach { modified += File(it) }
  }

  /**
   * Starts the compiler and compiles the compilation's largest source into a scratch directory,
   * while nothing is waiting on it: a compiler's first compiles are several times slower than its
   * later ones, and a large file warms more of it.
   */
  @Synchronized
  private fun warmUp() {
    if (worker != null) return
    val compilation = compilations.values.firstOrNull { it.kotlinVersion != null } ?: return
    val source = compilation.sources.filter { it.isFile }.maxByOrNull { it.length() } ?: return
    val worker = worker(compilation.kotlinVersion!!) ?: return
    val dir =
      File(workDir, "warm-up").apply {
        deleteRecursively()
        mkdirs()
      }
    val argFile = File(dir, "args.txt")
    argFile.writeText(arguments(compilation, listOf(source), File(dir, "out")).joinToString("\n"))
    val start = System.nanoTime()
    // Whether it compiles alone does not matter (an `actual` file does not): it warms either way.
    worker.compile(argFile)
    log(
      "compose-preview android-simulator: warm compile: compiler ready " +
        "(warmed up on ${source.name} in ${elapsed(start)} ms)",
    )
    dir.deleteRecursively()
  }

  /** The compilations seen so far, by output directory. */
  @Synchronized fun compilations(): Map<File, Compilation> = LinkedHashMap(compilations)

  /**
   * Compiles the `.kt` files changed since the last build or compile, or says why Gradle should.
   */
  @Synchronized
  fun compile(): Result {
    val start = System.nanoTime()
    // Without the compilations it knows neither how to compile nor every source to watch (those
    // a build adds outside `src/`), so even "nothing changed" is Gradle's to say.
    if (compilations.isEmpty()) {
      return Result.Fallback("no build has shown the compiler arguments yet")
    }
    val before = built ?: return Result.Fallback("the last build failed")
    val now = scan()
    val added = now.keys - before.keys
    val removed = before.keys - now.keys
    if (added.isNotEmpty() || removed.isNotEmpty()) {
      val file = (added + removed).first()
      return Result.Fallback(
        "${file.relativeTo(projectDir)} was ${if (file in added) "added" else "removed"}",
      )
    }
    val changed = now.filter { (file, stamp) -> before[file] != stamp }.keys.sortedBy { it.path }
    if (changed.isEmpty()) return Result.Compiled(emptyList(), 0, elapsed(start))
    changed
      .firstOrNull { !it.name.endsWith(".kt") }
      ?.let {
        return Result.Fallback("${it.relativeTo(projectDir)} is not Kotlin source")
      }
    // Each changed file with every compilation that lists it (the app's, its tests').
    val byCompilation = LinkedHashMap<Compilation, MutableList<File>>()
    for (file in changed) {
      val owners = compilations.values.filter { it.lists(file) }
      if (owners.isEmpty()) {
        return Result.Fallback("no compilation seen lists ${file.relativeTo(projectDir)}")
      }
      owners.forEach { byCompilation.getOrPut(it) { mutableListOf() } += file }
    }
    val batch =
      File(workDir, "compile-${++generation}").apply {
        deleteRecursively()
        mkdirs()
      }
    workDir
      .listFiles { f ->
        f.name.startsWith("compile-") &&
          (f.name.removePrefix("compile-").toIntOrNull() ?: 0) < generation
      }
      ?.forEach { it.deleteRecursively() }
    // An edit spanning compilations (an app and its tests, a library and its caller) compiles in
    // dependency order, each with the ones before it staged ahead on its class path, so a caller
    // sees what its library now declares.
    val ordered =
      order(byCompilation.keys.toList())
        ?: return Result.Fallback("the edit's compilations depend on each other in a cycle")
    // Compiled first, written only once every compilation passed its checks.
    val outputs = ArrayList<Pair<Compilation, File>>()
    // An edited file's anonymous classes it no longer has: only that file used them.
    val stale = ArrayList<File>()
    for ((index, compilation) in ordered.withIndex()) {
      val files = byCompilation.getValue(compilation)
      val version =
        compilation.kotlinVersion
          ?: return Result.Fallback("the Kotlin version of ${compilation.outputDir} is unknown")
      val worker =
        worker(version)
          ?: return Result.Fallback(
            if (java == null) "no java to run the compiler with"
            else "no kotlin-compiler-embeddable $version cached",
          )
      val out = File(batch, "out-$index").apply { mkdirs() }
      val argFile = File(batch, "args-$index.txt")
      // Staged classes of this edit first, then what earlier warm compiles wrote: both ahead of
      // the jars Gradle bundled before them.
      // Only those of compilations this one compiles against: an app does not see its tests'.
      val ahead =
        outputs
          .filter { (earlier, _) -> reaches(compilation, earlier) }
          .map { (earlier, staged) -> staged to earlier.outputDir } +
          modified
            .filter { dir ->
              dir != compilation.outputDir &&
                compilations.values.any { it.outputDir == dir && reaches(compilation, it) }
            }
            .map { it to it }
      argFile.writeText(arguments(compilation, files, out, ahead).joinToString("\n"))
      val answer = worker.compile(argFile)
      if (answer != "EXIT OK") {
        val messages = File(argFile.path + ".out").takeIf { it.isFile }?.readLines().orEmpty()
        val first = messages.firstOrNull { it.contains("error:") || it.startsWith("e:") }
        return Result.Fallback("the compile failed (${first?.trim() ?: answer})")
      }
      abiChange(out, compilation.outputDir, strict = compilation.processed)?.let {
        return Result.Fallback(it)
      }
      val gone = removedClasses(out, compilation.outputDir, files)
      gone
        .firstOrNull { !anonymous(it) }
        ?.let {
          return Result.Fallback("${it.removeSuffix(".class")} was removed or renamed")
        }
      stale += gone.map { File(compilation.outputDir, it) }
      outputs += compilation to out
    }
    stale.forEach { it.delete() }
    var classes = 0
    for ((compilation, out) in outputs) {
      out
        .walkTopDown()
        .filter { it.isFile && it.name.endsWith(".class") }
        .forEach { file ->
          file.copyTo(File(compilation.outputDir, file.relativeTo(out).path), overwrite = true)
          classes++
        }
    }
    outputs.forEach { (compilation, _) -> modified += compilation.outputDir }
    built = now
    return Result.Compiled(changed, classes, elapsed(start))
  }

  /**
   * [compilation]'s arguments for [files] alone, into [out]. [ahead] are directories (each with the
   * output directory whose module it belongs to) that go first on the class path, ahead of the jars
   * Gradle bundled before they changed; one of a module the compilation already treats as a friend
   * (its own, or an app's for its tests) is a friend path too, so `internal` reaches only as far as
   * Gradle lets it.
   */
  internal fun arguments(
    compilation: Compilation,
    files: List<File>,
    out: File,
    ahead: List<Pair<File, File>> = emptyList(),
  ): List<String> {
    val output = compilation.outputDir.path
    val base = compilation.arguments
    val existingFriends =
      base
        .filter { it.startsWith("-Xfriend-paths=") }
        .flatMap { it.removePrefix("-Xfriend-paths=").split(',') }
    val friendRoots =
      (existingFriends.map(::File) + compilation.outputDir).mapNotNull(::moduleRoot).toSet()
    val friendsAhead =
      ahead.filter { (_, owner) -> moduleRoot(owner) in friendRoots }.map { it.first.path }
    val first = ahead.joinToString("") { it.first.path + File.pathSeparator }
    val args = ArrayList<String>()
    var friends = false
    var i = 0
    while (i < base.size) {
      val arg = base[i]
      when {
        arg == "-classpath" || arg == "-cp" -> {
          args += arg
          args +=
            first +
              base.getOrNull(i + 1).orEmpty().let {
                if (it.isEmpty()) output else "$it${File.pathSeparator}$output"
              }
          i += 2
          continue
        }
        arg.startsWith("-Xfriend-paths=") -> {
          args += (listOf(arg, output) + friendsAhead).joinToString(",")
          friends = true
        }
        else -> args += arg
      }
      i++
    }
    if ("-classpath" !in args && "-cp" !in args) args += listOf("-classpath", first + output)
    if (!friends) args += "-Xfriend-paths=" + (listOf(output) + friendsAhead).joinToString(",")
    args += listOf("-d", out.path)
    args += files.map { it.path }
    return args
  }

  /**
   * [compilations] in an order where each comes after those whose module its class path reaches
   * into; null for a cycle.
   */
  internal fun order(compilations: List<Compilation>): List<Compilation>? {
    val remaining = compilations.toMutableList()
    val ordered = ArrayList<Compilation>()
    while (remaining.isNotEmpty()) {
      val next =
        remaining.firstOrNull { b -> remaining.none { a -> a !== b && reaches(b, a) } }
          ?: return null
      remaining.remove(next)
      ordered += next
    }
    return ordered
  }

  /**
   * Whether [b] compiles against [a]'s classes. Within one module, when [b] is its tests and [a] is
   * not. Across modules, when [b]'s class path holds something built in [a]'s module (its classes
   * jar); resource classes (`R.jar`) are each compilation's own, so they do not count.
   */
  internal fun reaches(b: Compilation, a: Compilation): Boolean {
    val root = moduleRoot(a.outputDir) ?: return false
    if (root == moduleRoot(b.outputDir)) return b.isTest && !a.isTest
    val at = b.arguments.indexOfFirst { it == "-classpath" || it == "-cp" }
    val classpath =
      if (at < 0) emptyList() else b.arguments.getOrNull(at + 1).orEmpty().split(File.pathSeparator)
    return classpath.any { entry ->
      val path = File(entry).absoluteFile.invariantSeparatorsPath
      path.startsWith(root) && File(path).name != "R.jar"
    }
  }

  /**
   * Every file under [sourceDirs], every build script, and every source a compilation seen lists,
   * by content.
   */
  private fun scan(): Map<File, Long> {
    val stamps = HashMap<File, Long>()
    for (dir in sourceDirs()) {
      dir
        .walkTopDown()
        .filter { it.isFile }
        .forEach { stamps[it.absoluteFile] = LiveReload.crc(it) }
    }
    buildScripts(projectDir).forEach { stamps[it.absoluteFile] = LiveReload.crc(it) }
    // Sources a build configures outside `src/` (`srcDir("shared-code")`), as the compilations
    // seen list them.
    compilations.values
      .flatMap { it.sources }
      .filter { it.isFile }
      .forEach { stamps.putIfAbsent(it.absoluteFile, LiveReload.crc(it)) }
    return stamps
  }

  /**
   * Why classes compiled into [out] cannot replace those in [outputDir] without other files being
   * compiled too, or null when they can. [strict], for a module an annotation processor reads:
   * every declaration (private ones too) and its annotations' values must be as they were, since
   * the processor's output would change with them (Room's `@Query` SQL, a new `@Inject`
   * constructor); only function bodies may change.
   */
  internal fun abiChange(out: File, outputDir: File, strict: Boolean = false): String? {
    out
      .walkTopDown()
      .filter { it.isFile && it.name.endsWith(".class") }
      .forEach { file ->
        val name = file.relativeTo(out).invariantSeparatorsPath
        val old = File(outputDir, name).takeIf { it.isFile }
        if (old == null) {
          // A new subtype of one of the module's types: a `when` over that type in another file
          // may be exhaustive (a sealed type's), and is not compiled again. Anonymous classes are
          // the file's own.
          if (anonymous(name)) return@forEach
          Abi.supertypes(file.readBytes())
            .firstOrNull { File(outputDir, "$it.class").isFile }
            ?.let {
              return "${name.removeSuffix(".class")} is a new subtype of $it, which other files " +
                "may match exhaustively"
            }
          return@forEach
        }
        // A Compose file's singletons and its anonymous classes are only used by the file itself,
        // compiled with it; their declarations change with its lambdas.
        val own =
          name.substringAfterLast('/').startsWith("ComposableSingletons$") || anonymous(name)
        if (own && !strict) return@forEach
        val before = Abi.of(old.readBytes(), strict)
        val after = Abi.of(file.readBytes(), strict)
        if (before.header != after.header)
          return "${name.removeSuffix(".class")}'s declaration changed (its JVM class header)"
        if (!strict)
          kotlinChange(
              name.removeSuffix(".class"),
              before,
              after,
              packageNames = { topLevelNames(outputDir, name) },
              inherited = { inheritedNames(outputDir, it) },
            )
            ?.let {
              return it
            }
        if (strict && before.members != after.members) {
          val changed = (before.members - after.members) + (after.members - before.members)
          return "${name.removeSuffix(".class")}.${changed.first().substringBefore(' ')} " +
            "changed, which an annotation processor reads"
        }
        if (own) return@forEach
        (before.members - after.members).firstOrNull()?.let {
          return "${name.removeSuffix(".class")}.${it.substringBefore(' ')} changed or was removed"
        }
        // A new abstract member is one the unchanged implementations in other files lack; a new
        // enum constant is one an exhaustive `when` in another file does not handle.
        for (member in after.members - before.members) {
          val tokens = member.split(' ')
          val method = tokens[0].contains('(')
          val access = tokens.getOrNull(if (method) 1 else 2)?.toIntOrNull() ?: continue
          if (method && access and Opcodes.ACC_ABSTRACT != 0) {
            return "${name.removeSuffix(".class")}.${tokens[0]} is a new abstract member"
          }
          if (!method && access and Opcodes.ACC_ENUM != 0) {
            return "${name.removeSuffix(".class")}.${tokens[0]} is a new enum constant, which an " +
              "exhaustive `when` in another file does not handle"
          }
        }
      }
    return null
  }

  /**
   * Why [after], a new compile of [name], changes what Kotlin code in other files sees of it, or
   * null when it does not. Kotlin's view (nullability, generic arguments, `suspend`, parameter
   * names, default arguments, an enum's entries and a sealed type's subclasses) is in its
   * `@kotlin.Metadata`: each declaration as before or new is fine, unless new and abstract (the
   * implementations in other files lack it) or an overload of one there was (a call in another file
   * may now resolve to it). When either side's metadata cannot be read, any change is one.
   */
  private fun kotlinChange(
    name: String,
    before: Abi,
    after: Abi,
    /** The top-level declarations of the package's other files, which an overload competes with. */
    packageNames: () -> Set<String>,
    /**
     * The names a class with these supertypes inherits, and the first supertype whose members
     * cannot be read (one outside the module), if any.
     */
    inherited: (List<String>) -> Pair<Set<String>, String?>,
  ): String? {
    val old = before.kotlin
    val new = after.kotlin
    if (old == null || new == null) {
      return if (before.metadata != after.metadata)
        "$name's Kotlin declarations changed (metadata this version cannot read)"
      else null
    }
    if (old.header != new.header)
      return "$name's declaration changed (its Kotlin supertypes, type parameters, modifiers, " +
        "enum entries or sealed subclasses)"
    (old.members - new.members).firstOrNull()?.let {
      return "$name.${old.names[it]} changed or was removed (its Kotlin signature: $it)"
    }
    val added = new.members - old.members
    if (added.isEmpty()) return null
    val existing = old.names.values.toMutableSet()
    if (new.topLevel) existing += packageNames()
    else {
      val (names, unknown) = inherited(new.supertypes)
      existing += names
      // An addition may overload what it inherits from there, which calls elsewhere would take.
      val concrete = added.firstOrNull { it !in new.abstract }
      if (unknown != null && concrete != null)
        return "$name.${new.names.getValue(concrete)} is new, and $name inherits from " +
          "$unknown, whose members are outside the module"
    }
    for (member in added) {
      val memberName = new.names.getValue(member)
      if (member in new.abstract) return "$name.$memberName is a new abstract member"
      if (memberName in existing)
        return "$name.$memberName is a new overload, which calls in other files may now resolve to"
    }
    return null
  }

  /**
   * The member names a class with [supertypes] inherits from those in [outputDir], and the first
   * supertype that is not there (outside the module), if any. `kotlin/Any` has nothing an addition
   * could overload unseen.
   */
  private fun inheritedNames(
    outputDir: File,
    supertypes: List<String>,
  ): Pair<Set<String>, String?> {
    val names = HashSet<String>()
    val seen = HashSet<String>()
    val queue = ArrayDeque(supertypes)
    while (queue.isNotEmpty()) {
      val type = queue.removeFirst()
      if (type == "kotlin/Any" || !seen.add(type)) continue
      val file = File(outputDir, "$type.class")
      val kotlin =
        (if (file.isFile) Abi.of(file.readBytes()).kotlin else null) ?: return names to type
      names += kotlin.names.values
      queue += kotlin.supertypes
    }
    return names to null
  }

  /**
   * The names of the top-level functions, properties and type aliases of [outputDir]'s other files
   * in [name]'s package (its file facades), as their metadata declares them.
   */
  private fun topLevelNames(outputDir: File, name: String): Set<String> {
    val dir = File(outputDir, name).parentFile ?: return emptySet()
    val own = File(outputDir, name).name
    return dir
      .listFiles { f -> f.isFile && f.name.endsWith(".class") && f.name != own }
      .orEmpty()
      .flatMap { file ->
        Abi.of(file.readBytes()).kotlin?.takeIf { it.topLevel }?.names?.values.orEmpty()
      }
      .toSet()
  }

  /**
   * The classes in [outputDir] that [files] compiled to before (same package directory, same
   * `SourceFile`) and that the compile into [out] did not write again: removed or renamed.
   */
  internal fun removedClasses(out: File, outputDir: File, files: List<File>): List<String> {
    val names = files.map { it.name }.toSet()
    val written =
      out
        .walkTopDown()
        .filter { it.isFile && it.name.endsWith(".class") }
        .map { it.relativeTo(out).invariantSeparatorsPath }
        .toSet()
    val packages = written.map { it.substringBeforeLast('/', "") }.toSet()
    return packages
      .flatMap { pkg ->
        File(outputDir, pkg)
          .listFiles { f -> f.isFile && f.name.endsWith(".class") }
          .orEmpty()
          .map { (if (pkg.isEmpty()) "" else "$pkg/") + it.name to it }
      }
      .filter { (name, file) -> name !in written && sourceFile(file.readBytes()) in names }
      .map { it.first }
      .sorted()
  }

  /** What other classes can see of one: its declaration, and the members other files can reach. */
  internal data class Abi(
    val header: String,
    val members: Set<String>,
    /**
     * The `@kotlin.Metadata` values, as written (outside [strict][of], where [header] has them).
     */
    val metadata: String = "",
    /** [metadata] read; null when there is none or it cannot be read. */
    val kotlin: KotlinDeclarations? = null,
  ) {
    companion object {
      /**
       * Members only the class's own file reaches: private ones, and the synthetic accessors and
       * lambda bodies it generates for itself. Other synthetic members are entry points other files
       * call, such as a function's `$default` (its default arguments) and a constructor taking a
       * `DefaultConstructorMarker`, so they count.
       */
      private fun hidden(access: Int, name: String, strict: Boolean): Boolean =
        (!strict && access and Opcodes.ACC_PRIVATE != 0) ||
          (access and Opcodes.ACC_SYNTHETIC != 0 &&
            (name.startsWith("access$") || name.startsWith("lambda$") || name.contains("\$lambda")))

      /**
       * [bytes]'s ABI; [strict] adds private members and every annotation with its values (on the
       * class, its members and their parameters), as an annotation processor reads them.
       */
      fun of(bytes: ByteArray, strict: Boolean = false): Abi {
        var header = ""
        val classAnnotations = StringBuilder()
        val metadata = StringBuilder()
        val metadataValues = HashMap<String, Any?>()
        val members = HashSet<String>()
        ClassReader(bytes)
          .accept(
            object : ClassVisitor(Opcodes.ASM9) {
              override fun visit(
                version: Int,
                access: Int,
                name: String,
                signature: String?,
                superName: String?,
                interfaces: Array<out String>?,
              ) {
                val visible = access and (Opcodes.ACC_SUPER or Opcodes.ACC_SYNTHETIC).inv()
                header = "$name $visible $superName ${interfaces.orEmpty().sorted()} $signature"
              }

              // Kotlin's own view of the declarations (nullability, variance, `suspend`, default
              // values) is in `@kotlin.Metadata`, not the JVM descriptors; bodies are not.
              override fun visitAnnotation(descriptor: String, visible: Boolean) =
                when {
                  strict -> annotation(classAnnotations, descriptor)
                  descriptor == KOTLIN_METADATA ->
                    MetadataValues(metadataValues, annotation(metadata, descriptor))
                  else -> null
                }

              override fun visitField(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                value: Any?,
              ): FieldVisitor? {
                // A constant's value is copied into the classes that read it.
                if (hidden(access, name, strict)) return null
                val member = StringBuilder("$name $descriptor $access $signature $value")
                if (!strict) {
                  members += member.toString()
                  return null
                }
                return object : FieldVisitor(Opcodes.ASM9) {
                  override fun visitAnnotation(descriptor: String, visible: Boolean) =
                    annotation(member, descriptor)

                  override fun visitEnd() {
                    members += member.toString()
                  }
                }
              }

              override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
              ): MethodVisitor? {
                if (hidden(access, name, strict)) return null
                val member = StringBuilder("$name$descriptor $access $signature")
                if (!strict) {
                  members += member.toString()
                  return null
                }
                return object : MethodVisitor(Opcodes.ASM9) {
                  override fun visitAnnotation(descriptor: String, visible: Boolean) =
                    annotation(member, descriptor)

                  override fun visitParameterAnnotation(
                    parameter: Int,
                    descriptor: String,
                    visible: Boolean,
                  ) = annotation(member.append(" p$parameter"), descriptor)

                  override fun visitAnnotationDefault() =
                    AnnotationText(member.append(" default="), "")

                  override fun visitEnd() {
                    members += member.toString()
                  }
                }
              }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
          )
        if (strict) return Abi("$header$classAnnotations", members)
        val kotlin = if (metadataValues.isEmpty()) null else KotlinDeclarations.of(metadataValues)
        return Abi(header, members, metadata.toString(), kotlin)
      }

      private const val KOTLIN_METADATA = "Lkotlin/Metadata;"

      /** A class's superclass and interfaces. */
      fun supertypes(bytes: ByteArray): List<String> {
        val reader = ClassReader(bytes)
        return listOfNotNull(reader.superName) + reader.interfaces
      }

      private fun annotation(into: StringBuilder, descriptor: String): AnnotationVisitor =
        AnnotationText(into.append(" @$descriptor("), ")")
    }
  }

  /**
   * `@kotlin.Metadata`'s values by name into [values], its string arrays as lists, and on to
   * [text].
   */
  private class MetadataValues(
    private val values: MutableMap<String, Any?>,
    private val text: AnnotationVisitor,
  ) : AnnotationVisitor(Opcodes.ASM9, text) {
    override fun visit(name: String?, value: Any?) {
      if (name != null) values[name] = value
      super.visit(name, value)
    }

    override fun visitArray(name: String?): AnnotationVisitor {
      val items = ArrayList<Any?>()
      if (name != null) values[name] = items
      return object : AnnotationVisitor(Opcodes.ASM9, text.visitArray(name)) {
        override fun visit(name: String?, value: Any?) {
          items += value
          super.visit(name, value)
        }
      }
    }
  }

  /** An annotation's values, written into [into] as they are visited, and [close] at the end. */
  private class AnnotationText(private val into: StringBuilder, private val close: String) :
    AnnotationVisitor(Opcodes.ASM9) {
    override fun visit(name: String?, value: Any?) {
      val text =
        when (value) {
          is IntArray -> value.contentToString()
          is LongArray -> value.contentToString()
          is ByteArray -> value.contentToString()
          is ShortArray -> value.contentToString()
          is CharArray -> value.contentToString()
          is BooleanArray -> value.contentToString()
          is FloatArray -> value.contentToString()
          is DoubleArray -> value.contentToString()
          else -> value.toString()
        }
      into.append("$name=$text;")
    }

    override fun visitEnum(name: String?, descriptor: String?, value: String?) {
      into.append("$name=$descriptor.$value;")
    }

    override fun visitAnnotation(name: String?, descriptor: String?): AnnotationVisitor =
      AnnotationText(into.append("$name=@$descriptor("), ");")

    override fun visitArray(name: String?): AnnotationVisitor =
      AnnotationText(into.append("$name=["), "];")

    override fun visitEnd() {
      into.append(close)
    }
  }

  private fun worker(version: String): Worker? {
    worker
      ?.takeIf { it.version == version && it.alive }
      ?.let {
        return it
      }
    worker?.close()
    val java = java ?: return null
    val classpath = compilerClasspath(gradleHome, version) ?: return null
    val own = File(KotlinCompileWorker::class.java.protectionDomain.codeSource.location.toURI())
    log(
      "compose-preview android-simulator: warm compile: starting Kotlin $version's compiler " +
        "(${classpath.size} jars from the Gradle cache)",
    )
    return Worker(version, java, listOf(own) + classpath).also { worker = it }
  }

  @Synchronized
  override fun close() {
    worker?.close()
    worker = null
  }

  /** The [KotlinCompileWorker] process for one Kotlin version. */
  private class Worker(val version: String, java: File, classpath: List<File>) : AutoCloseable {
    private val process: Process =
      ProcessBuilder(
          java.path,
          "-Xmx3g",
          "-XX:+UseParallelGC",
          "-cp",
          classpath.joinToString(File.pathSeparator) { it.path },
          KotlinCompileWorker::class.java.name,
        )
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    private val input: Writer = process.outputStream.bufferedWriter()
    private val output: BufferedReader = process.inputStream.bufferedReader()

    val alive: Boolean
      get() = process.isAlive

    fun compile(argFile: File): String {
      input.write(argFile.path + "\n")
      input.flush()
      return output.readLine() ?: "ERROR the compiler process exited"
    }

    override fun close() {
      runCatching { input.close() }
      if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
    }
  }

  /** Forwards a build's output to [delegate], handing each complete line to [captured]. */
  inner class Lines(private val delegate: OutputStream) : OutputStream() {
    private val line = ByteArrayOutputStream()

    override fun write(b: Int) {
      delegate.write(b)
      if (b == '\n'.code) flushLine() else line.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      delegate.write(b, off, len)
      for (i in off until off + len) {
        if (b[i] == '\n'.code.toByte()) flushLine() else line.write(b[i].toInt())
      }
    }

    private fun flushLine() {
      val text = line.toString(Charsets.UTF_8)
      line.reset()
      if (text.contains(ARGUMENTS_PREFIX)) captured(text)
    }

    override fun flush() = delegate.flush()

    override fun close() {
      if (line.size() > 0) flushLine()
      delegate.close()
    }
  }

  companion object {
    /** A Gradle module's `build/` directory, with a trailing slash, from a path inside it. */
    internal fun moduleRoot(file: File): String? {
      val path = file.absoluteFile.invariantSeparatorsPath
      val at = path.indexOf("/build/")
      return if (at < 0) null else path.substring(0, at + "/build/".length)
    }

    /** The `SourceFile` a class was compiled from, or null. */
    internal fun sourceFile(bytes: ByteArray): String? {
      var source: String? = null
      ClassReader(bytes)
        .accept(
          object : ClassVisitor(Opcodes.ASM9) {
            override fun visitSource(file: String?, debug: String?) {
              source = file
            }
          },
          ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES,
        )
      return source
    }

    /** An anonymous class, `Outer$fn$1`: only its own file can name it. */
    internal fun anonymous(path: String): Boolean =
      path.removeSuffix(".class").substringAfterLast('/').substringAfterLast('$').let {
        it.isNotEmpty() && it.all(Char::isDigit)
      }

    /** Makes the Kotlin Gradle plugin print each compilation's arguments as a warning. */
    const val ARGUMENTS_PROPERTY = "-Pkotlin.internal.compiler.arguments.log.level=warning"

    /** What precedes them on that line. */
    const val ARGUMENTS_PREFIX = "Kotlin compiler args: "

    /** Arguments followed by a value of their own. */
    private val VALUE_ARGUMENTS =
      setOf(
        "-classpath",
        "-cp",
        "-d",
        "-jdk-home",
        "-jvm-target",
        "-module-name",
        "-api-version",
        "-language-version",
        "-kotlin-home",
        "-P",
        "-Xplugin",
        "-opt-in",
      )

    private val KOTLIN_VERSION =
      Regex(
        """kotlin-(?:scripting-compiler|compose-compiler-plugin|serialization-compiler-plugin)-embeddable-([0-9][0-9A-Za-z.\-]*)\.jar""",
      )

    /** One compilation from the plugin's printed arguments; null when it cannot be read. */
    internal fun parse(text: String): Compilation? {
      val tokens = text.trim().split(' ').filter { it.isNotEmpty() }
      val kept = ArrayList<String>()
      val sources = LinkedHashSet<File>()
      var output: File? = null
      var i = 0
      while (i < tokens.size) {
        val token = tokens[i]
        when {
          token == "-d" -> {
            output = tokens.getOrNull(i + 1)?.let(::File)
            i += 2
            continue
          }
          token in VALUE_ARGUMENTS -> {
            kept += token
            tokens.getOrNull(i + 1)?.let { kept += it }
            i += 2
            continue
          }
          token.startsWith("-Xfragment-sources=") ->
            token.removePrefix("-Xfragment-sources=").split(',').forEach { entry ->
              sources += File(entry.substringAfter(':'))
            }
          // The other fragments come from the module's output: this compiles one fragment's files.
          token.startsWith("-Xfragment") || token == "-Xenable-incremental-compilation" -> {}
          token.startsWith("-Xcommon-sources=") -> {}
          !token.startsWith("-") && (token.endsWith(".kt") || token.endsWith(".java")) ->
            sources += File(token)
          else -> kept += token
        }
        i++
      }
      if (output == null || sources.isEmpty()) return null
      return Compilation(
        output.absoluteFile,
        kept,
        sources.map { it.absoluteFile }.toSet(),
        KOTLIN_VERSION.find(text)?.groupValues?.get(1),
      )
    }

    /** Where annotation processors write the sources a compilation then includes. */
    private val PROCESSOR_OUTPUTS =
      listOf("/build/generated/ksp/", "/build/generated/source/kapt", "/build/tmp/kapt3/")

    /**
     * What the build itself is made of: build scripts, version catalogs and `gradle.properties`
     * (outside `build/` and `src/`), and every file of its build logic, `buildSrc/` and included
     * builds (a directory with its own settings file) such as `build-logic/`, sources included.
     */
    fun buildScripts(projectDir: File): List<File> {
      val files = mutableListOf<File>()
      fun all(dir: File) {
        dir
          .walkTopDown()
          .onEnter { it.name != "build" && it.name != "node_modules" && !it.name.startsWith(".") }
          .filter { it.isFile }
          .sortedBy { it.path }
          .forEach { files += it }
      }
      fun visit(dir: File, depth: Int) {
        val children = dir.listFiles() ?: return
        for (child in children.sortedBy { it.name }) {
          val name = child.name
          if (child.isDirectory) {
            if (name.startsWith(".") || name == "build") continue
            val logic =
              name == "buildSrc" ||
                File(child, "settings.gradle.kts").isFile ||
                File(child, "settings.gradle").isFile
            if (logic) all(child) else if (depth < 5 && name != "src") visit(child, depth + 1)
          } else if (
            name.endsWith(".gradle.kts") ||
              name.endsWith(".gradle") ||
              name.endsWith(".versions.toml") ||
              name == "gradle.properties"
          ) {
            files += child
          }
        }
      }
      visit(projectDir, 0)
      return files
    }

    /**
     * `kotlin-compiler-embeddable` [version] and what it runs with, from the Gradle cache: the
     * project's build resolved them to compile with. Each dependency at the version its POM asks
     * for, else the newest cached; null when one is missing.
     */
    fun compilerClasspath(gradleHome: File, version: String): List<File>? {
      val root = File(gradleHome, "caches/modules-2/files-2.1")
      val jars = ArrayList<File>()
      val seen = HashSet<String>()
      val queue =
        ArrayDeque(listOf(Triple("org.jetbrains.kotlin", "kotlin-compiler-embeddable", version)))
      while (queue.isNotEmpty()) {
        val (group, artifact, wanted) = queue.removeFirst()
        if (!seen.add("$group:$artifact")) continue
        val dir = File(root, "$group/$artifact")
        val exact = wanted.takeIf { File(dir, it).isDirectory }
        // The compiler itself only at the project's version; what it runs with as Gradle resolved.
        if (exact == null && artifact == "kotlin-compiler-embeddable") return null
        val chosen =
          exact
            ?: dir.listFiles { f -> f.isDirectory }?.map { it.name }?.maxWithOrNull(VERSIONS)
            ?: return null
        val jar = find(File(dir, chosen), "$artifact-$chosen.jar") ?: return null
        jars += jar
        find(File(dir, chosen), "$artifact-$chosen.pom")?.let { pom ->
          dependencies(pom.readText()).forEach { queue.addLast(it) }
        }
      }
      return jars
    }

    private fun find(versionDir: File, name: String): File? =
      versionDir.listFiles()?.map { File(it, name) }?.firstOrNull { it.isFile }

    /** A POM's compile and runtime dependencies that are not optional. */
    internal fun dependencies(pom: String): List<Triple<String, String, String>> {
      val block = Regex("<dependencies>(.*?)</dependencies>", RegexOption.DOT_MATCHES_ALL)
      val section =
        block.find(pom.substringAfter("</dependencyManagement>", pom))?.groupValues?.get(1)
          ?: return emptyList()
      return Regex("<dependency>(.*?)</dependency>", RegexOption.DOT_MATCHES_ALL)
        .findAll(section)
        .mapNotNull { match ->
          val body = match.groupValues[1]
          fun tag(name: String) =
            Regex("<$name>\\s*(.*?)\\s*</$name>").find(body)?.groupValues?.get(1)
          val scope = tag("scope") ?: "compile"
          if (scope !in setOf("compile", "runtime") || tag("optional") == "true")
            return@mapNotNull null
          val version = tag("version")?.takeIf { !it.contains("$") } ?: ""
          Triple(
            tag("groupId") ?: return@mapNotNull null,
            tag("artifactId") ?: return@mapNotNull null,
            version,
          )
        }
        .toList()
    }

    /** Dotted versions, numerically where they are numbers. */
    private val VERSIONS =
      Comparator<String> { a, b ->
        val x = a.split('.', '-')
        val y = b.split('.', '-')
        for (i in 0 until maxOf(x.size, y.size)) {
          val p = x.getOrNull(i)
          val q = y.getOrNull(i)
          if (p == q) continue
          if (p == null) return@Comparator -1
          if (q == null) return@Comparator 1
          val n = p.toIntOrNull()
          val m = q.toIntOrNull()
          val c = if (n != null && m != null) n.compareTo(m) else p.compareTo(q)
          if (c != 0) return@Comparator c
        }
        0
      }

    fun gradleUserHome(): File =
      System.getenv("GRADLE_USER_HOME")?.let(::File)
        ?: File(System.getProperty("user.home"), ".gradle")

    /**
     * A `java` to run the compiler with: this runtime's own when it has one, else the simulator's
     * (`COMPOSE_PREVIEW_SIMULATOR_JAVA`), else `JAVA_HOME`'s; null when none exists. Not this
     * process's command, which in a native installer is the `android-simulator` launcher, and not
     * always its runtime's `bin/java`, which a jpackage image leaves out.
     */
    fun findJava(): File? {
      val exe = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
      return listOfNotNull(
          System.getProperty("java.home")?.let { File(it, "bin/$exe") },
          System.getenv("COMPOSE_PREVIEW_SIMULATOR_JAVA")?.let(::File),
          System.getenv("JAVA_HOME")?.let { File(it, "bin/$exe") },
        )
        .firstOrNull { it.isFile && it.canExecute() }
    }

    private fun elapsed(start: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
  }
}

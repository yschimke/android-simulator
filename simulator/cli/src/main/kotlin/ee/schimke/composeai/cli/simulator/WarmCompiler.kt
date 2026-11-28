package ee.schimke.composeai.cli.simulator

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.Writer
import java.util.concurrent.TimeUnit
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
    val before =
      built
        ?: return Result.Fallback(
          if (compilations.isEmpty()) "no build has shown the compiler arguments yet"
          else "the last build failed",
        )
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
      val owners = compilations.values.filter { file in it.sources }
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
    // Each compilation compiles against the others' outputs as they were, so an edit spanning two
    // (a library and its caller) could miss what the other now declares: Gradle orders those.
    if (byCompilation.size > 1) {
      return Result.Fallback(
        "the edit spans ${byCompilation.size} compilations " +
          "(${byCompilation.keys.joinToString { it.outputDir.relativeTo(projectDir).path }})",
      )
    }
    // Compiled first, written only once every compilation passed its checks.
    val outputs = ArrayList<Pair<Compilation, File>>()
    // An edited file's anonymous classes it no longer has: only that file used them.
    val stale = ArrayList<File>()
    for ((index, entry) in byCompilation.entries.withIndex()) {
      val (compilation, files) = entry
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
      argFile.writeText(arguments(compilation, files, out).joinToString("\n"))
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
    built = now
    return Result.Compiled(changed, classes, elapsed(start))
  }

  /** [compilation]'s arguments for [files] alone, into [out]. */
  internal fun arguments(compilation: Compilation, files: List<File>, out: File): List<String> {
    val output = compilation.outputDir.path
    val args = ArrayList<String>()
    var friends = false
    var i = 0
    val base = compilation.arguments
    while (i < base.size) {
      val arg = base[i]
      when {
        arg == "-classpath" || arg == "-cp" -> {
          args += arg
          args +=
            base.getOrNull(i + 1).orEmpty().let {
              if (it.isEmpty()) output else "$it${File.pathSeparator}$output"
            }
          i += 2
          continue
        }
        arg.startsWith("-Xfriend-paths=") -> {
          args += "$arg,$output"
          friends = true
        }
        else -> args += arg
      }
      i++
    }
    if ("-classpath" !in args && "-cp" !in args) args += listOf("-classpath", output)
    if (!friends) args += "-Xfriend-paths=$output"
    args += listOf("-d", out.path)
    args += files.map { it.path }
    return args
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
          return "${name.removeSuffix(".class")}'s declaration changed (its Kotlin signatures, " +
            "nullability included, or its JVM class header)"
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
  internal data class Abi(val header: String, val members: Set<String>) {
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
                if (strict || descriptor == KOTLIN_METADATA)
                  annotation(classAnnotations, descriptor)
                else null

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
        return Abi("$header$classAnnotations", members)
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

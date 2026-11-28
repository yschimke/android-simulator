package ee.schimke.composeai.cli.simulator

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

class WarmCompilerTest {

  private fun fixture(body: (File) -> Unit) {
    val root = Files.createTempDirectory("warm-compiler-test").toFile()
    try {
      body(root)
    } finally {
      root.deleteRecursively()
    }
  }

  private fun File.write(path: String, text: String): File =
    File(this, path).apply {
      parentFile.mkdirs()
      writeText(text)
    }

  /** A class with [methods] (`name(desc)` with access) and [fields] (name to constant value). */
  private fun classBytes(
    name: String,
    methods: Map<String, Int> = emptyMap(),
    fields: Map<String, Any?> = emptyMap(),
    superName: String = "java/lang/Object",
    source: String? = null,
  ): ByteArray {
    val writer = ClassWriter(0)
    writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, superName, null)
    source?.let { writer.visitSource(it, null) }
    for ((field, value) in fields) {
      writer
        .visitField(
          Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
          field,
          "I",
          null,
          value,
        )
        .visitEnd()
    }
    for ((method, access) in methods) {
      val mv =
        writer.visitMethod(
          access,
          method.substringBefore('('),
          "(" + method.substringAfter('('),
          null,
          null,
        )
      mv.visitCode()
      mv.visitInsn(Opcodes.RETURN)
      mv.visitMaxs(0, 1)
      mv.visitEnd()
    }
    writer.visitEnd()
    return writer.toByteArray()
  }

  private fun File.writeClass(path: String, bytes: ByteArray) =
    File(this, path).apply {
      parentFile.mkdirs()
      writeBytes(bytes)
    }

  private fun compiler(project: File, warmUp: Boolean = false) =
    WarmCompiler(
      projectDir = project,
      workDir = File(project, "build/warm"),
      log = {},
      sourceDirs = { listOf(File(project, "shared/src")) },
      gradleHome = File(project, "no-gradle-home"),
      warmUp = warmUp,
    )

  private fun argumentsLine(project: File, version: String = "2.4.21") =
    "w: Kotlin compiler args: -Xallow-no-source-files -classpath /libs/a.jar:/libs/b.jar " +
      "-d ${project.path}/shared/build/classes/kotlin/android/main -jvm-target 17 " +
      "-module-name App:shared -Xfragments=androidMain,commonMain " +
      "-Xfragment-refines=androidMain:commonMain -Xenable-incremental-compilation -Xmulti-platform " +
      "-Xfragment-sources=commonMain:${project.path}/shared/src/commonMain/kotlin/Home.kt," +
      "androidMain:${project.path}/shared/src/androidMain/kotlin/Platform.kt " +
      "-Xplugin=/cache/kotlin-scripting-compiler-embeddable-$version.jar,/cache/compose.jar " +
      "-P plugin:androidx.compose.compiler.plugins.kotlin:sourceInformation=true"

  @Test
  fun `the printed arguments become a compilation of its own files`() = fixture { project ->
    val compilation =
      assertNotNull(
        WarmCompiler.parse(argumentsLine(project).substringAfter(": Kotlin compiler args: ")),
      )

    assertEquals(File(project, "shared/build/classes/kotlin/android/main"), compilation.outputDir)
    assertEquals("2.4.21", compilation.kotlinVersion)
    assertEquals(
      setOf(
        File(project, "shared/src/commonMain/kotlin/Home.kt"),
        File(project, "shared/src/androidMain/kotlin/Platform.kt"),
      ),
      compilation.sources,
    )
    assertTrue("-Xmulti-platform" in compilation.arguments)
    assertTrue(compilation.arguments.none { it.startsWith("-Xfragment") })
    assertFalse("-Xenable-incremental-compilation" in compilation.arguments)
    assertFalse("-d" in compilation.arguments)
    assertEquals(
      "plugin:androidx.compose.compiler.plugins.kotlin:sourceInformation=true",
      compilation.arguments[compilation.arguments.indexOf("-P") + 1],
    )
  }

  @Test
  fun `one file compiles against its module's output, as a friend`() = fixture { project ->
    val compilation =
      assertNotNull(WarmCompiler.parse(argumentsLine(project).substringAfter("args: ")))
    val home = File(project, "shared/src/commonMain/kotlin/Home.kt")
    val out = File(project, "out")

    val args = compiler(project).arguments(compilation, listOf(home), out)

    val output = compilation.outputDir.path
    assertEquals(
      "/libs/a.jar:/libs/b.jar${File.pathSeparator}$output",
      args[args.indexOf("-classpath") + 1],
    )
    assertTrue("-Xfriend-paths=$output" in args)
    assertEquals(out.path, args[args.indexOf("-d") + 1])
    assertEquals(home.path, args.last())
  }

  @Test
  fun `only what other files may use counts as a change`() = fixture { root ->
    val out = File(root, "out")
    val module = File(root, "module")
    val compiler = compiler(root)
    fun check(old: ByteArray, new: ByteArray, name: String = "app/HomeKt"): String? {
      module.writeClass("$name.class", old)
      out.writeClass("$name.class", new)
      return compiler.abiChange(out, module).also {
        out.deleteRecursively()
        module.deleteRecursively()
      }
    }
    val public = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC
    val home = mapOf("Home()V" to public)

    assertNull(check(classBytes("app/HomeKt", home), classBytes("app/HomeKt", home)), "a body edit")
    assertNull(
      check(
        classBytes("app/HomeKt", home),
        classBytes("app/HomeKt", home + ("Added()V" to public)),
      ),
      "an added function",
    )
    assertNotNull(
      check(classBytes("app/HomeKt", home), classBytes("app/HomeKt", mapOf("Home(I)V" to public))),
      "a parameter added",
    )
    assertNotNull(
      check(
        classBytes("app/HomeKt", fields = mapOf("MAX" to 1)),
        classBytes("app/HomeKt", fields = mapOf("MAX" to 2)),
      ),
      "a constant other files copied",
    )
    assertNotNull(
      check(classBytes("app/HomeKt"), classBytes("app/HomeKt", superName = "app/Base")),
      "a supertype",
    )
    assertNotNull(
      check(
        classBytes("app/Shape", home),
        classBytes(
          "app/Shape",
          home + ("area()D" to (Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT)),
        ),
        name = "app/Shape",
      ),
      "an abstract member the other files' implementations lack",
    )
    assertNull(
      check(
        classBytes("app/HomeKt", home + ("access\$helper()V" to (public or Opcodes.ACC_SYNTHETIC))),
        classBytes("app/HomeKt", home),
      ),
      "a synthetic accessor, used by the file's own lambdas",
    )
    assertNull(
      check(
        classBytes("app/ComposableSingletons\$HomeKt", home),
        classBytes("app/ComposableSingletons\$HomeKt"),
        name = "app/ComposableSingletons\$HomeKt",
      ),
      "a Compose file's singletons, which only that file uses",
    )
  }

  @Test
  fun `a default-argument entry point other files call counts`() = fixture { root ->
    val public = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC
    val greet = mapOf("greet(Ljava/lang/String;)V" to public)
    val defaults =
      greet +
        ("greet\$default(Ljava/lang/String;ILjava/lang/Object;)V" to
          (public or Opcodes.ACC_SYNTHETIC))
    File(root, "module").writeClass("app/GreetKt.class", classBytes("app/GreetKt", defaults))
    File(root, "out").writeClass("app/GreetKt.class", classBytes("app/GreetKt", greet))

    val change = assertNotNull(compiler(root).abiChange(File(root, "out"), File(root, "module")))
    assertTrue("greet\$default" in change, change)
  }

  @Test
  fun `a class an edited file no longer has is found`() = fixture { root ->
    val module = File(root, "module")
    module.writeClass("app/HomeKt.class", classBytes("app/HomeKt", source = "Home.kt"))
    module.writeClass("app/Foo.class", classBytes("app/Foo", source = "Home.kt"))
    module.writeClass(
      "app/HomeKt\$Home\$1.class",
      classBytes("app/HomeKt\$Home\$1", source = "Home.kt"),
    )
    module.writeClass("app/Other.class", classBytes("app/Other", source = "Other.kt"))
    val out =
      File(root, "out").apply {
        writeClass("app/HomeKt.class", classBytes("app/HomeKt", source = "Home.kt"))
      }

    val removed = compiler(root).removedClasses(out, module, listOf(File(root, "src/app/Home.kt")))

    assertEquals(listOf("app/Foo.class", "app/HomeKt\$Home\$1.class"), removed)
    assertFalse(WarmCompiler.anonymous("app/Foo.class"), "a named class other files may use")
    assertTrue(WarmCompiler.anonymous("app/HomeKt\$Home\$1.class"), "a lambda only its file used")
  }

  @Test
  fun `the compiler runs on a java, never the launcher`() {
    val java = assertNotNull(WarmCompiler.findJava())
    assertTrue(java.name == "java" || java.name == "java.exe", java.path)
  }

  /** A DAO-like interface whose `query` method carries `@Query(value = [sql])`. */
  private fun dao(sql: String, privateHelper: Boolean = false): ByteArray {
    val writer = ClassWriter(0)
    writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "app/Dao", null, "java/lang/Object", null)
    val mv =
      writer.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT, "query", "()V", null, null)
    mv.visitAnnotation("Landroidx/room/Query;", false).apply {
      visit("value", sql)
      visitEnd()
    }
    mv.visitEnd()
    if (privateHelper) {
      writer.visitField(Opcodes.ACC_PRIVATE, "cache", "I", null, null).visitEnd()
    }
    writer.visitEnd()
    return writer.toByteArray()
  }

  @Test
  fun `a module an annotation processor reads keeps its declarations and annotations`() =
    fixture { root ->
      val compiler = compiler(root)
      fun check(old: ByteArray, new: ByteArray, strict: Boolean): String? {
        File(root, "module").writeClass("app/Dao.class", old)
        File(root, "out").writeClass("app/Dao.class", new)
        return compiler.abiChange(File(root, "out"), File(root, "module"), strict)
      }
      val before = dao("SELECT * FROM a")

      assertNull(check(before, dao("SELECT * FROM a"), strict = true), "unchanged")
      // Room's SQL changed: the generated DAO would change with it.
      val sql = assertNotNull(check(before, dao("SELECT * FROM b"), strict = true))
      assertTrue("annotation processor" in sql, sql)
      assertNull(check(before, dao("SELECT * FROM b"), strict = false), "no processor reads it")
      assertNotNull(
        check(before, dao("SELECT * FROM a", privateHelper = true), strict = true),
        "a private field, which a processor sees too",
      )
    }

  @Test
  fun `a compilation with KSP or kapt output is processed`() {
    fun compilation(vararg sources: String) =
      WarmCompiler.Compilation(File("/out"), emptyList(), sources.map(::File).toSet(), "2.4.21")

    assertTrue(
      compilation(
          "/p/app/src/main/kotlin/Dao.kt",
          "/p/app/build/generated/ksp/debug/kotlin/Dao_Impl.kt",
        )
        .processed,
    )
    assertTrue(compilation("/p/app/build/tmp/kapt3/stubs/debug/Dao.java").processed)
    assertFalse(
      compilation("/p/app/src/main/kotlin/Dao.kt", "/p/shared/build/generated/source/wire/Msg.kt")
        .processed,
    )
  }

  @Test
  fun `build logic is part of the build`() = fixture { project ->
    project.write("settings.gradle.kts", "")
    project.write("app/build.gradle.kts", "")
    val convention = project.write("buildSrc/src/main/kotlin/Convention.kt", "")
    val included = project.write("build-logic/convention/src/main/kotlin/Android.kt", "")
    project.write("build-logic/settings.gradle.kts", "")
    project.write("buildSrc/build/classes/Convention.class", "")
    project.write("app/src/main/kotlin/App.kt", "")

    val files =
      WarmCompiler.buildScripts(project).map { it.relativeTo(project).invariantSeparatorsPath }

    assertTrue(convention.relativeTo(project).invariantSeparatorsPath in files, files.toString())
    assertTrue(included.relativeTo(project).invariantSeparatorsPath in files, files.toString())
    assertTrue("app/build.gradle.kts" in files)
    assertFalse(files.any { it.contains("/build/") }, "outputs are not inputs: $files")
    assertFalse("app/src/main/kotlin/App.kt" in files, "the app's own sources")
  }

  @Test
  fun `a new enum constant or subtype of the module's types goes to Gradle`() = fixture { root ->
    val compiler = compiler(root)
    val module = File(root, "module")
    val out = File(root, "out")
    fun enumClass(vararg constants: String): ByteArray {
      val writer = ClassWriter(0)
      writer.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_ENUM or Opcodes.ACC_FINAL,
        "app/Mode",
        null,
        "java/lang/Enum",
        null,
      )
      for (constant in constants) {
        writer
          .visitField(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL or Opcodes.ACC_ENUM,
            constant,
            "Lapp/Mode;",
            null,
            null,
          )
          .visitEnd()
      }
      writer.visitEnd()
      return writer.toByteArray()
    }
    module.writeClass("app/Mode.class", enumClass("ON", "OFF"))
    out.writeClass("app/Mode.class", enumClass("ON", "OFF", "AUTO"))
    val constant = assertNotNull(compiler.abiChange(out, module))
    assertTrue("new enum constant" in constant, constant)
    out.deleteRecursively()

    // A new subclass of the module's (maybe sealed) type, and one of a library type.
    module.writeClass("app/State.class", classBytes("app/State"))
    out.writeClass(
      "app/State\$Error.class",
      classBytes("app/State\$Error", superName = "app/State"),
    )
    val subtype = assertNotNull(compiler.abiChange(out, module))
    assertTrue("new subtype of app/State" in subtype, subtype)
    out.deleteRecursively()
    out.writeClass("app/Helper.class", classBytes("app/Helper", superName = "java/lang/Thread"))
    assertNull(compiler.abiChange(out, module), "a library type's subtype")
  }

  /** A class with a `@kotlin.Metadata` whose `d2` (Kotlin's declarations, as strings) is [d2]. */
  private fun kotlinClass(name: String, vararg d2: String): ByteArray {
    val writer = ClassWriter(0)
    writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    writer.visitAnnotation("Lkotlin/Metadata;", true).apply {
      visitArray("d2").apply {
        d2.forEach { visit(null, it) }
        visitEnd()
      }
      visitEnd()
    }
    writer
      .visitMethod(
        Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
        "value",
        "()Ljava/lang/String;",
        null,
        null,
      )
      .visitEnd()
    writer.visitEnd()
    return writer.toByteArray()
  }

  @Test
  fun `a nullability change, in Kotlin's metadata, goes to Gradle`() = fixture { root ->
    val compiler = compiler(root)
    fun check(old: ByteArray, new: ByteArray, name: String): String? {
      File(root, "module").writeClass("$name.class", old)
      File(root, "out").writeClass("$name.class", new)
      return compiler.abiChange(File(root, "out"), File(root, "module")).also {
        File(root, "module").deleteRecursively()
        File(root, "out").deleteRecursively()
      }
    }
    // `fun value(): String` to `fun value(): String?`: the same JVM descriptor.
    val change =
      assertNotNull(
        check(
          kotlinClass("app/ValueKt", "value", "", "String"),
          kotlinClass("app/ValueKt", "value", "", "String?"),
          "app/ValueKt",
        ),
      )
    assertTrue("nullability" in change, change)
    assertNull(
      check(
        kotlinClass("app/ValueKt", "value", "", "String"),
        kotlinClass("app/ValueKt", "value", "", "String"),
        "app/ValueKt",
      ),
      "a body edit leaves the metadata as it was",
    )
    assertNull(
      check(
        kotlinClass("app/ComposableSingletons\$HomeKt", "lambda-1"),
        kotlinClass("app/ComposableSingletons\$HomeKt", "lambda-1", "lambda-2"),
        "app/ComposableSingletons\$HomeKt",
      ),
      "a lambda added to a Compose file's singletons, which only that file uses",
    )
  }

  @Test
  fun `a new class compiles without a check`() = fixture { root ->
    val out =
      File(root, "out").apply { writeClass("app/Brand\$New.class", classBytes("app/Brand\$New")) }
    assertNull(compiler(root).abiChange(out, File(root, "module")))
  }

  @Test
  fun `Gradle compiles what the warm compiler cannot`() = fixture { project ->
    val home = project.write("shared/src/commonMain/kotlin/Home.kt", "fun Home() {}")
    project.write("shared/src/androidMain/kotlin/Platform.kt", "fun platform() {}")
    project.write("shared/src/androidMain/res/values/strings.xml", "<resources/>")
    val warm = compiler(project)

    assertIs<WarmCompiler.Result.Fallback>(warm.compile(), "before any build")

    warm.captured(argumentsLine(project))
    warm.built()
    assertEquals(
      WarmCompiler.Result.Compiled(emptyList(), 0, 0),
      (warm.compile() as WarmCompiler.Result.Compiled).copy(ms = 0),
      "nothing changed",
    )

    project.write(
      "shared/src/androidMain/res/values/strings.xml",
      "<resources><string/></resources>",
    )
    val resource = assertIs<WarmCompiler.Result.Fallback>(warm.compile())
    assertTrue("strings.xml is not Kotlin source" in resource.reason, resource.reason)
    warm.built()

    project.write("shared/src/commonMain/kotlin/New.kt", "fun added() {}")
    assertTrue("added" in assertIs<WarmCompiler.Result.Fallback>(warm.compile()).reason)
    warm.built()

    project.write("build.gradle.kts", "dependencies {}")
    assertIs<WarmCompiler.Result.Fallback>(warm.compile(), "a build script")
    warm.built()

    // A failed build may have cleared the outputs: Gradle again until one succeeds.
    warm.failed()
    assertEquals(
      "the last build failed",
      assertIs<WarmCompiler.Result.Fallback>(warm.compile()).reason,
    )
    warm.built()

    // A Kotlin edit, but no compiler for its version in the (empty) Gradle cache.
    home.writeText("fun Home() { println() }")
    val noCompiler = assertIs<WarmCompiler.Result.Fallback>(warm.compile())
    assertTrue(
      "no kotlin-compiler-embeddable 2.4.21 cached" in noCompiler.reason,
      noCompiler.reason,
    )
  }

  @Test
  fun `an edit spanning two compilations goes to Gradle`() = fixture { project ->
    val home = project.write("shared/src/commonMain/kotlin/Home.kt", "fun Home() {}")
    val app = project.write("shared/src/appMain/kotlin/App.kt", "fun app() {}")
    val warm = compiler(project)
    warm.captured(argumentsLine(project))
    warm.captured(
      "w: Kotlin compiler args: -classpath /libs/a.jar -d ${project.path}/app/build/classes " +
        "-module-name App:app ${app.path} " +
        "-Xplugin=/cache/kotlin-scripting-compiler-embeddable-2.4.21.jar",
    )
    warm.built()

    home.writeText("fun Home() { println() }")
    app.writeText("fun app() { println() }")

    assertTrue(
      "spans 2 compilations" in assertIs<WarmCompiler.Result.Fallback>(warm.compile()).reason,
    )
  }

  @Test
  fun `a source configured outside src is watched too`() = fixture { project ->
    project.write("shared/src/commonMain/kotlin/Home.kt", "fun Home() {}")
    val outside = project.write("shared-code/Shared.kt", "fun shared() {}")
    val warm = compiler(project)
    warm.captured(
      "w: Kotlin compiler args: -classpath /libs/a.jar -d ${project.path}/shared/build/classes " +
        "-module-name App:shared ${outside.path} " +
        "-Xplugin=/cache/kotlin-scripting-compiler-embeddable-2.4.21.jar",
    )
    warm.built()

    outside.writeText("fun shared() { println() }")

    // Seen as an edit: it goes on to compile, and finds no compiler in the (empty) Gradle cache.
    val result = assertIs<WarmCompiler.Result.Fallback>(warm.compile())
    assertTrue("no kotlin-compiler-embeddable" in result.reason, result.reason)
  }

  @Test
  fun `a file no compilation lists goes to Gradle`() = fixture { project ->
    project.write("shared/src/commonMain/kotlin/Home.kt", "fun Home() {}")
    val other = project.write("shared/src/jvmMain/kotlin/Desktop.kt", "fun desktop() {}")
    val warm = compiler(project)
    warm.captured(argumentsLine(project))
    warm.built()

    other.writeText("fun desktop() { println() }")

    assertTrue(
      "no compilation seen lists" in assertIs<WarmCompiler.Result.Fallback>(warm.compile()).reason,
    )
  }

  @Test
  fun `the compiler comes from the Gradle cache with what it runs with`() = fixture { root ->
    val cache = File(root, "caches/modules-2/files-2.1")
    fun publish(group: String, artifact: String, version: String, pom: String = "<project/>") {
      val dir = File(cache, "$group/$artifact/$version/0123abcd").apply { mkdirs() }
      File(dir, "$artifact-$version.jar").writeText("jar")
      File(dir, "$artifact-$version.pom").writeText(pom)
    }
    publish(
      "org.jetbrains.kotlin",
      "kotlin-compiler-embeddable",
      "2.4.21",
      """
      <project><dependencies>
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId><version>2.4.21</version></dependency>
        <dependency><groupId>org.jetbrains.kotlinx</groupId><artifactId>kotlinx-coroutines-core-jvm</artifactId><version>1.8.0</version><scope>runtime</scope></dependency>
        <dependency><groupId>junit</groupId><artifactId>junit</artifactId><version>4</version><scope>test</scope></dependency>
      </dependencies></project>
      """,
    )
    publish("org.jetbrains.kotlin", "kotlin-stdlib", "2.4.21")
    // Only a newer coroutines than the POM asks for is cached: Gradle resolved that one.
    publish("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2")

    val jars = assertNotNull(WarmCompiler.compilerClasspath(root, "2.4.21")).map { it.name }

    assertEquals(
      listOf(
        "kotlin-compiler-embeddable-2.4.21.jar",
        "kotlin-stdlib-2.4.21.jar",
        "kotlinx-coroutines-core-jvm-1.10.2.jar",
      ),
      jars,
    )
    assertNull(WarmCompiler.compilerClasspath(root, "9.9.9"), "a version never cached")
  }
}

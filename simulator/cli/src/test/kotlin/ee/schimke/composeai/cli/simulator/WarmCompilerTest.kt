@file:OptIn(kotlin.contracts.ExperimentalContracts::class)

package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.metadata.ClassKind
import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmConstantValue
import kotlin.metadata.KmContract
import kotlin.metadata.KmEffect
import kotlin.metadata.KmEffectExpression
import kotlin.metadata.KmEffectType
import kotlin.metadata.KmEnumEntry
import kotlin.metadata.KmFlexibleTypeUpperBound
import kotlin.metadata.KmFunction
import kotlin.metadata.KmPackage
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.KmValueParameter
import kotlin.metadata.KmVariance
import kotlin.metadata.Modality
import kotlin.metadata.Visibility
import kotlin.metadata.isDefinitelyNonNull
import kotlin.metadata.isNegated
import kotlin.metadata.isNullCheckPredicate
import kotlin.metadata.isNullable
import kotlin.metadata.isSuspend
import kotlin.metadata.jvm.JvmMetadataVersion
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.kind
import kotlin.metadata.modality
import kotlin.metadata.visibility
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

val WarmCompilerTest by testSuite {
  test("the printed arguments become a compilation of its own files") {
    fixture { project ->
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
  }

  test("one file compiles against its module's output, as a friend") {
    fixture { project ->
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
  }

  test("only what other files may use counts as a change") {
    fixture { root ->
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

      assertNull(
        check(classBytes("app/HomeKt", home), classBytes("app/HomeKt", home)),
        "a body edit",
      )
      assertNull(
        check(
          classBytes("app/HomeKt", home),
          classBytes("app/HomeKt", home + ("Added()V" to public)),
        ),
        "an added function",
      )
      assertNotNull(
        check(
          classBytes("app/HomeKt", home),
          classBytes("app/HomeKt", mapOf("Home(I)V" to public)),
        ),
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
          classBytes(
            "app/HomeKt",
            home + ("access\$helper()V" to (public or Opcodes.ACC_SYNTHETIC)),
          ),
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
  }

  test("a default-argument entry point other files call counts") {
    fixture { root ->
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
  }

  test("a class an edited file no longer has is found") {
    fixture { root ->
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

      val removed =
        compiler(root).removedClasses(out, module, listOf(File(root, "src/app/Home.kt")))

      assertEquals(listOf("app/Foo.class", "app/HomeKt\$Home\$1.class"), removed)
      assertFalse(WarmCompiler.anonymous("app/Foo.class"), "a named class other files may use")
      assertTrue(WarmCompiler.anonymous("app/HomeKt\$Home\$1.class"), "a lambda only its file used")
    }
  }

  test("the compiler runs on a java, never the launcher") {
    val java = assertNotNull(WarmCompiler.findJava())
    assertTrue(java.name == "java" || java.name == "java.exe", java.path)
  }

  test("a module an annotation processor reads keeps its declarations and annotations") {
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
  }

  test("a compilation with KSP or kapt output is processed") {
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

  test("build logic is part of the build") {
    fixture { project ->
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
  }

  test("a new enum constant or subtype of the module's types goes to Gradle") {
    fixture { root ->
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
  }

  test("Kotlin's own view of a declaration, from its metadata, counts") {
    fixture { root ->
      val compiler = compiler(root)
      fun check(old: KotlinClassMetadata, new: KotlinClassMetadata): String? {
        val name = if (old is KotlinClassMetadata.Class) "app/Shape" else "app/ValueKt"
        File(root, "module").writeClass("$name.class", kotlinClass(name, old))
        File(root, "out").writeClass("$name.class", kotlinClass(name, new))
        return compiler.abiChange(File(root, "out"), File(root, "module")).also {
          File(root, "module").deleteRecursively()
          File(root, "out").deleteRecursively()
        }
      }
      val value = function("value")
      assertNull(check(file(value), file(function("value"))), "a body edit leaves it as it was")

      // `fun value(): String` to `fun value(): String?`: the same JVM descriptor.
      val nullable =
        assertNotNull(check(file(value), file(function("value", type("kotlin/String", true)))))
      assertTrue("app/ValueKt.value changed" in nullable, nullable)
      assertNotNull(
        check(
          file(function("value", type("kotlin/Unit"), "a" to type("kotlin/Int"))),
          file(function("value", type("kotlin/Unit"), "b" to type("kotlin/Int"))),
        ),
        "a renamed parameter, which a named argument elsewhere uses",
      )
      assertNotNull(
        check(file(value), file(function("value") { isSuspend = true })),
        "now `suspend`",
      )
      assertNotNull(check(file(value, function("other")), file(value)), "removed")
      // `returns(true) implies (x != null)`: callers' smart casts rest on it.
      val checked = function("isSet", type("kotlin/Boolean"), "x" to type("kotlin/String", true))
      val contracted =
        function("isSet", type("kotlin/Boolean"), "x" to type("kotlin/String", true)) {
          contract =
            KmContract().apply {
              effects +=
                KmEffect(KmEffectType.RETURNS_CONSTANT, null).apply {
                  constructorArguments +=
                    KmEffectExpression().apply { constantValue = KmConstantValue(true) }
                  conclusion =
                    KmEffectExpression().apply {
                      parameterIndex = 1
                      isNegated = true
                      isNullCheckPredicate = true
                    }
                }
            }
        }
      assertNotNull(check(file(contracted), file(checked)), "a contract removed")
      val nonNull =
        KmType().apply {
          classifier = KmClassifier.TypeParameter(0)
          isDefinitelyNonNull = true
        }
      val plain = KmType().apply { classifier = KmClassifier.TypeParameter(0) }
      fun generic(returns: KmType) =
        function("value", returns, "x" to plain) {
          typeParameters += KmTypeParameter("T", 0, KmVariance.INVARIANT)
        }
      assertNotNull(check(file(generic(nonNull)), file(generic(plain))), "`T & Any` to `T`")
      // `String!` (inferred from Java) to `String`: the same classifier, but a null check now.
      val platform =
        type("kotlin/String").apply {
          flexibleTypeUpperBound = KmFlexibleTypeUpperBound(type("kotlin/String", true), null)
        }
      assertNotNull(
        check(file(function("value", platform)), file(function("value"))),
        "a platform type made non-null",
      )

      // Added declarations: new tests, new helpers.
      assertNull(check(file(value), file(value, function("other"))), "a new function")
      val overload =
        assertNotNull(
          check(
            file(value),
            file(value, function("value", type("kotlin/String"), "x" to type("kotlin/Int"))),
          ),
        )
      assertTrue("new overload" in overload, overload)
      assertNull(
        check(file(value), file(value, function("hidden") { visibility = Visibility.PRIVATE })),
        "a private function",
      )
      assertNull(
        check(
          file(value, function("hidden") { visibility = Visibility.PRIVATE }),
          file(value, function("hidden", type("kotlin/Int")) { visibility = Visibility.PRIVATE }),
        ),
        "a private function changed",
      )

      assertNull(check(kotlinClass(), kotlinClass(functions = arrayOf(value))), "a new method")
      val abstract =
        assertNotNull(
          check(
            kotlinClass(),
            kotlinClass(functions = arrayOf(function("area") { modality = Modality.ABSTRACT })),
          ),
        )
      assertTrue("new abstract member" in abstract, abstract)
      assertNotNull(
        check(
          kotlinClass(ClassKind.ENUM_CLASS, listOf("CIRCLE")),
          kotlinClass(ClassKind.ENUM_CLASS, listOf("CIRCLE", "SQUARE")),
        ),
        "a new enum entry, which an exhaustive `when` elsewhere lacks",
      )
    }
  }

  test("a new top-level overload of another file's function goes to Gradle") {
    fixture { root ->
      val module = File(root, "module")
      // `pick(Any)` in A.kt; B.kt gains `pick(String)`, which a call `pick("x")` elsewhere now
      // takes.
      module.writeClass(
        "app/AKt.class",
        kotlinClass(
          "app/AKt",
          file(function("pick", type("kotlin/Unit"), "x" to type("kotlin/Any"))),
        ),
      )
      module.writeClass("app/BKt.class", kotlinClass("app/BKt", file(function("other"))))
      File(root, "out")
        .writeClass(
          "app/BKt.class",
          kotlinClass(
            "app/BKt",
            file(
              function("other"),
              function("pick", type("kotlin/Unit"), "x" to type("kotlin/String")),
            ),
          ),
        )
      val change = assertNotNull(compiler(root).abiChange(File(root, "out"), module))
      assertTrue("app/BKt.pick is a new overload" in change, change)

      File(root, "out")
        .writeClass(
          "app/BKt.class",
          kotlinClass("app/BKt", file(function("other"), function("fresh"))),
        )
      assertNull(compiler(root).abiChange(File(root, "out"), module), "a name new to the package")
    }
  }

  test("a new method is checked against what its class inherits") {
    fixture { root ->
      val module = File(root, "module")
      fun kmClass(name: String, supertype: String, vararg functions: KmFunction) =
        KotlinClassMetadata.Class(
          KmClass().apply {
            this.name = name
            visibility = Visibility.PUBLIC
            modality = Modality.OPEN
            supertypes += type(supertype)
            this.functions += functions
          },
          JvmMetadataVersion.LATEST_STABLE_SUPPORTED,
          0,
        )
      val pickAny = function("pick", type("kotlin/Unit"), "x" to type("kotlin/Any"))
      val pickString = function("pick", type("kotlin/Unit"), "x" to type("kotlin/String"))
      module.writeClass(
        "app/Base.class",
        kotlinClass("app/Base", kmClass("app/Base", "kotlin/Any", pickAny)),
      )
      module.writeClass(
        "app/Child.class",
        kotlinClass("app/Child", kmClass("app/Child", "app/Base")),
      )
      val out = File(root, "out")
      fun change(new: KotlinClassMetadata): String? {
        out.writeClass("app/Child.class", kotlinClass("app/Child", new))
        return compiler(root).abiChange(out, module)
      }
      val overload = assertNotNull(change(kmClass("app/Child", "app/Base", pickString)))
      assertTrue("new overload" in overload, overload)
      assertNull(change(kmClass("app/Child", "app/Base", function("fresh"))), "a name new to it")

      // A supertype outside the module: what it declares is not seen, so an addition goes to
      // Gradle.
      val activity = "androidx/activity/ComponentActivity"
      module.writeClass(
        "app/Screen.class",
        kotlinClass("app/Screen", kmClass("app/Screen", activity)),
      )
      out.deleteRecursively()
      out.writeClass(
        "app/Screen.class",
        kotlinClass("app/Screen", kmClass("app/Screen", activity, function("fresh"))),
      )
      val outside = assertNotNull(compiler(root).abiChange(out, module))
      assertTrue("outside the module" in outside, outside)
    }
  }

  test("a lambda added to a Compose file's singletons is the file's own") {
    fixture { root ->
      val name = "app/ComposableSingletons\$HomeKt"
      File(root, "module").writeClass("$name.class", kotlinClass(name, file(function("a"))))
      File(root, "out").writeClass("$name.class", kotlinClass(name, file(function("b"))))
      assertNull(compiler(root).abiChange(File(root, "out"), File(root, "module")))
    }
  }

  test("a new class compiles without a check") {
    fixture { root ->
      val out =
        File(root, "out").apply { writeClass("app/Brand\$New.class", classBytes("app/Brand\$New")) }
      assertNull(compiler(root).abiChange(out, File(root, "module")))
    }
  }

  test("Gradle compiles what the warm compiler cannot") {
    fixture { project ->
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
  }

  test("compilations order by what their class paths reach into") {
    fixture { root ->
      val p = root.path
      val shared =
        compilation("$p/shared/build/classes/kotlin/android/main", listOf("/libs/compose.jar"))
      val app =
        compilation(
          "$p/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes",
          listOf(
            "$p/shared/build/intermediates/compile_library_classes_jar/androidMain/classes.jar",
            "$p/app/build/intermediates/compile_r_class_jar/debug/R.jar",
          ),
        )
      val tests =
        compilation(
          "$p/app/build/intermediates/built_in_kotlinc/debugAndroidTest/compileDebugAndroidTestKotlin/classes",
          listOf(
            "$p/app/build/intermediates/compile_app_classes_jar/debug/classes.jar",
            "$p/app/build/intermediates/compile_r_class_jar/debugAndroidTest/R.jar",
          ),
          friend = "$p/app/build/intermediates/compile_app_classes_jar/debug/classes.jar",
        )

      // An app's tests after the app, the app after the library its class path holds the jar of;
      // each compilation's own R.jar is not a dependency.
      assertEquals(
        listOf(shared, app, tests),
        compiler(root).order(listOf(tests, app, shared)),
      )
      // What each compiles against, so what goes ahead of its jars: never its tests' classes.
      val compiler = compiler(root)
      assertTrue(compiler.reaches(tests, app))
      assertFalse(compiler.reaches(app, tests), "an app does not compile against its tests")
      assertTrue(compiler.reaches(app, shared))
      assertFalse(compiler.reaches(shared, app))
      assertFalse(compiler.reaches(tests, shared), "not on the tests' class path")
    }
  }

  test("what changed since Gradle's jars goes ahead of them, a friend only in its own module") {
    fixture { root ->
      val p = root.path
      val appOut =
        File("$p/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")
      val sharedOut = File("$p/shared/build/classes/kotlin/android/main")
      val tests =
        compilation(
          "$p/app/build/intermediates/built_in_kotlinc/debugAndroidTest/compileDebugAndroidTestKotlin/classes",
          listOf("$p/app/build/intermediates/compile_app_classes_jar/debug/classes.jar"),
          friend = "$p/app/build/intermediates/compile_app_classes_jar/debug/classes.jar",
        )
      val staged = File(root, "staged")

      val args =
        compiler(root)
          .arguments(
            tests,
            listOf(File("$p/app/src/androidTest/kotlin/ATest.kt")),
            File(root, "out"),
            ahead = listOf(staged to appOut, sharedOut to sharedOut),
          )

      val classpath = args[args.indexOf("-classpath") + 1].split(File.pathSeparator)
      assertEquals(listOf(staged.path, sharedOut.path), classpath.take(2), "ahead of the jars")
      val friends =
        args.first { it.startsWith("-Xfriend-paths=") }.removePrefix("-Xfriend-paths=").split(',')
      assertTrue(staged.path in friends, "the app's classes, as its tests' friend: $friends")
      assertFalse(sharedOut.path in friends, "another module's internals stay out of reach")
    }
  }

  test("what it learned carries over to a later process") {
    fixture { project ->
      val home = project.write("shared/src/commonMain/kotlin/Home.kt", "fun Home() {}")
      val state = File(project, "state/warm.json")
      val first = compiler(project)
      first.captured(argumentsLine(project))
      first.built()
      first.save(state)

      val later = compiler(project)
      later.restore(state)
      assertEquals(first.compilations(), later.compilations())
      assertEquals(
        WarmCompiler.Result.Compiled(emptyList(), 0, 0),
        (later.compile() as WarmCompiler.Result.Compiled).copy(ms = 0),
        "nothing changed since the build the first process saw",
      )
      home.writeText("fun Home() { println() }")
      val edit = assertIs<WarmCompiler.Result.Fallback>(later.compile())
      assertTrue("no kotlin-compiler-embeddable" in edit.reason, "an edit it goes on to compile")
    }
  }

  test("a source configured outside src is watched too") {
    fixture { project ->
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
  }

  test("an Android module's compilation owns its variant's source sets") {
    fun roots(output: String) =
      WarmCompiler.Compilation(File(output), emptyList(), emptySet(), "2.4.21").sourceRoots.map {
        it.invariantSeparatorsPath.substringAfter("/app/")
      }
    assertEquals(
      listOf("src/main/kotlin", "src/main/java", "src/debug/kotlin", "src/debug/java"),
      roots("/p/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"),
    )
    assertEquals(
      listOf(
        "src/androidTest/kotlin",
        "src/androidTest/java",
        "src/androidTestDebug/kotlin",
        "src/androidTestDebug/java",
      ),
      roots(
        "/p/app/build/intermediates/built_in_kotlinc/debugAndroidTest/compileDebugAndroidTestKotlin/classes",
      ),
    )
    assertTrue("src/demo/kotlin" in roots("/p/app/build/tmp/kotlin-classes/demoDebug"))
    assertTrue("src/demoDebug/kotlin" in roots("/p/app/build/tmp/kotlin-classes/demoDebug"))
    assertEquals(
      listOf("src/main/kotlin", "src/main/java"),
      roots("/p/app/build/classes/kotlin/main"),
    )

    val app =
      WarmCompiler.Compilation(
        File("/p/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"),
        emptyList(),
        setOf(File("/p/app/build/generated/source/buildConfig/debug/BuildConfig.java")),
        "2.4.21",
      )
    assertTrue(app.lists(File("/p/app/src/main/kotlin/ee/App.kt")), "a listed root's file")
    assertFalse(app.lists(File("/p/app/src/androidTest/kotlin/ee/AppTest.kt")), "its tests'")
  }

  test("a file no compilation lists goes to Gradle") {
    fixture { project ->
      project.write("shared/src/commonMain/kotlin/Home.kt", "fun Home() {}")
      val other = project.write("shared/src/jvmMain/kotlin/Desktop.kt", "fun desktop() {}")
      val warm = compiler(project)
      warm.captured(argumentsLine(project))
      warm.built()

      other.writeText("fun desktop() { println() }")

      assertTrue(
        "no compilation seen lists" in
          assertIs<WarmCompiler.Result.Fallback>(warm.compile()).reason,
      )
    }
  }

  test("the compiler comes from the Gradle cache with what it runs with") {
    fixture { root ->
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
}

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

/** A class [name] whose `@kotlin.Metadata` is [metadata]'s, written as kotlinc writes it. */
private fun kotlinClass(name: String, metadata: KotlinClassMetadata): ByteArray {
  val annotation = metadata.write()
  val writer = ClassWriter(0)
  writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
  writer.visitAnnotation("Lkotlin/Metadata;", true).apply {
    visit("k", annotation.kind)
    visit("mv", annotation.metadataVersion)
    visitArray("d1").apply {
      annotation.data1.forEach { visit(null, it) }
      visitEnd()
    }
    visitArray("d2").apply {
      annotation.data2.forEach { visit(null, it) }
      visitEnd()
    }
    visit("xi", annotation.extraInt)
    visitEnd()
  }
  writer.visitEnd()
  return writer.toByteArray()
}

private fun type(name: String, nullable: Boolean = false) =
  KmType().apply {
    classifier = KmClassifier.Class(name)
    isNullable = nullable
  }

private fun function(
  name: String,
  returns: KmType = type("kotlin/String"),
  vararg parameters: Pair<String, KmType>,
  configure: KmFunction.() -> Unit = {},
) =
  KmFunction(name).apply {
    returnType = returns
    visibility = Visibility.PUBLIC
    parameters.forEach { (n, t) -> valueParameters += KmValueParameter(n).apply { type = t } }
    configure()
  }

private fun file(vararg functions: KmFunction) =
  KotlinClassMetadata.FileFacade(
    KmPackage().apply { this.functions += functions },
    JvmMetadataVersion.LATEST_STABLE_SUPPORTED,
    0,
  )

private fun kotlinClass(
  kind: ClassKind = ClassKind.CLASS,
  entries: List<String> = emptyList(),
  vararg functions: KmFunction,
) =
  KotlinClassMetadata.Class(
    KmClass().apply {
      name = "app/Shape"
      this.kind = kind
      visibility = Visibility.PUBLIC
      modality = Modality.OPEN
      supertypes += type("kotlin/Any")
      entries.forEach { kmEnumEntries += KmEnumEntry(it) }
      this.functions += functions
    },
    JvmMetadataVersion.LATEST_STABLE_SUPPORTED,
    0,
  )

private fun compilation(output: String, classpath: List<String>, friend: String? = null) =
  WarmCompiler.Compilation(
    File(output),
    listOfNotNull("-classpath", classpath.joinToString(File.pathSeparator)) +
      listOfNotNull(friend?.let { "-Xfriend-paths=$it" }),
    emptySet(),
    "2.4.21",
  )

package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import ee.schimke.composeai.simulator.scenario.StoreLayout
import ee.schimke.composeai.simulator.scenario.StoreScreenshots
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * `android-simulator store ...`: Fastlane `supply` and Gradle Play Publisher (AGPP) store
 * screenshot automation.
 *
 * Subcommands:
 * - `update [options] <config-or-scenario.yaml>`: capture/update screenshots into a fastlane or
 *   AGPP directory, prune stale files, and validate Play Store form-factor rules.
 * - `validate [--layout fastlane|gpp|agpp] [--json] <dir>`: validate an existing store tree against
 *   Google Play requirements (24-bit no-alpha PNG, dimensions, aspect ratio, Wear OS black circular
 *   crop, max 8 per device class).
 * - `init [--layout fastlane|gpp|agpp] [--form-factors phone,tablet,wear] [dir]`: scaffold scenario
 *   YAML, Fastlane custom action, or AGPP Gradle tasks.
 */
internal class StoreCommand(
  private val args: List<String>,
  private val runSimulator: (List<String>) -> Int = ::launchSimulatorSubprocess,
) {

  data class TargetSpec(
    val name: String,
    val scenario: File,
    val apk: File? = null,
    val project: File? = null,
    val module: String? = null,
    val variant: String? = null,
    val formFactor: String? = null,
    val device: String? = null,
    val qualifiers: String? = null,
    val state: File? = null,
    val locale: String? = null,
    val layout: StoreLayout? = null,
    val outDir: File? = null,
    val extraArgs: List<String> = emptyList(),
  )

  data class StoreManifest(
    val layout: StoreLayout = StoreLayout.FASTLANE,
    val outDir: File? = null,
    val module: String? = null,
    val variant: String? = null,
    val clean: Boolean = true,
    val targets: List<TargetSpec>,
  )

  fun run() {
    if (args.isEmpty() || args.first() in setOf("-h", "--help", "help")) {
      println(USAGE)
      return
    }
    when (val verb = args.first()) {
      "update",
      "run",
      "capture" -> exitProcess(update(args.drop(1)))
      "validate",
      "check" -> exitProcess(validate(args.drop(1)))
      "init",
      "scaffold" -> exitProcess(init(args.drop(1)))
      else -> {
        System.err.println("android-simulator store: unknown subcommand '$verb'")
        System.err.println(USAGE)
        exitProcess(2)
      }
    }
  }

  internal fun update(rest: List<String>): Int {
    if (rest.isEmpty() || "-h" in rest || "--help" in rest) {
      println(USAGE)
      return 0
    }
    val layoutOverride =
      rest.flagValue("--layout")?.let { raw ->
        runCatching { StoreLayout.parse(raw) }
          .getOrElse {
            System.err.println("android-simulator store update: ${it.message}")
            return 2
          }
      }
    val outOverride = rest.flagValue("--out")?.let(::File)
    val projectDir = rest.flagValue("--project")?.let(::File)
    val moduleName = rest.flagValue("--module")
    val variantName = rest.flagValue("--variant")
    val cleanOverride =
      when {
        "--no-clean" in rest -> false
        "--clean" in rest -> true
        else -> null
      }
    val validateAfter = "--no-validate" !in rest
    val reportRoot =
      rest.flagValue("--report-dir")?.let(::File)
        ?: Files.createTempDirectory("android-simulator-store-report").toFile()

    val storeOnlyValueFlags = setOf("--layout", "--out", "--module", "--variant", "--report-dir")
    val storeOnlyBoolFlags = setOf("--clean", "--no-clean", "--validate", "--no-validate")
    val passthrough = mutableListOf<String>()
    val positionals = mutableListOf<String>()
    var i = 0
    while (i < rest.size) {
      val a = rest[i]
      when {
        a in storeOnlyValueFlags -> i += 2
        storeOnlyValueFlags.any { a.startsWith("$it=") } -> i++
        a in storeOnlyBoolFlags -> i++
        a == "--project" -> {
          // Keep --project for forwarding only when no --apk is provided in single-scenario mode.
          if (i + 1 < rest.size) {
            passthrough += a
            passthrough += rest[i + 1]
          }
          i += 2
        }
        a.startsWith("--project=") -> {
          passthrough += a
          i++
        }
        a == "--apk" -> {
          if (i + 1 < rest.size) passthrough += rest[i + 1]
          i += 2
        }
        a.startsWith("--apk=") -> {
          passthrough += a.removePrefix("--apk=")
          i++
        }
        a == "--device" ||
          a == "--form-factor" ||
          a == "--qualifiers" ||
          a == "--state" ||
          a == "--store-locale" ||
          a == "--store-device" ||
          a == "--sdk" ||
          a == "--android-jar" -> {
          if (i + 1 < rest.size) {
            passthrough += a
            passthrough += rest[i + 1]
          }
          i += 2
        }
        a.startsWith("-") -> {
          passthrough += a
          i++
        }
        else -> {
          positionals += a
          i++
        }
      }
    }

    val configPath = positionals.firstOrNull()
    if (configPath == null) {
      System.err.println("android-simulator store update: missing <config-or-scenario.yaml>")
      return 2
    }
    val configFile = File(configPath)
    if (!configFile.isFile) {
      System.err.println("android-simulator store update: file not found: $configFile")
      return 2
    }

    val manifest = runCatching {
      parseManifestOrSingle(configFile)
    }
      .getOrElse {
        System.err.println("android-simulator store update: ${it.message}")
        return 2
      }

    val effectiveLayout = layoutOverride ?: manifest.layout
    val effectiveModule = (moduleName ?: manifest.module ?: "app").trimStart(':')
    val effectiveVariant = variantName ?: manifest.variant ?: "main"
    val effectiveClean = cleanOverride ?: manifest.clean
    val effectiveOutRoot =
      outOverride
        ?: manifest.outDir
        ?: effectiveLayout.defaultProjectOutRoot(
          projectDir ?: File(".").absoluteFile.normalize(),
          module = effectiveModule,
          variant = effectiveVariant,
        )

    val touchedRoots = LinkedHashSet<Pair<File, StoreLayout>>()
    for ((idx, target) in manifest.targets.withIndex()) {
      val targetLayout = layoutOverride ?: target.layout ?: effectiveLayout
      val targetOut = outOverride ?: target.outDir ?: effectiveOutRoot
      val targetReport = File(reportRoot, "${idx + 1}_${target.name}")
      val cliArgs = buildList {
        target.apk?.let { add(it.path) }
        target.project?.let {
          add("--project")
          add(it.path)
        }
        target.module?.let {
          add("--module")
          add(it)
        }
        target.variant?.let {
          add("--variant")
          add(it)
        }
        target.formFactor?.let {
          add("--form-factor")
          add(it)
        }
        target.device?.let {
          add("--device")
          add(it)
        }
        target.qualifiers?.let {
          add("--qualifiers")
          add(it)
        }
        target.state?.let {
          add("--state")
          add(it.path)
        }
        target.locale?.let {
          add("--store-locale")
          add(it)
        }
        addAll(target.extraArgs)
        addAll(passthrough)
        add("--scenario")
        add(target.scenario.path)
        add("--report-dir")
        add(targetReport.path)
        add("--store-layout")
        add(targetLayout.name.lowercase())
        add("--store-out")
        add(targetOut.path)
        add(if (effectiveClean) "--store-clean" else "--no-store-clean")
      }
      System.err.println(
        "android-simulator store update: [${idx + 1}/${manifest.targets.size}] ${target.name} -> ${targetOut.path} (${targetLayout.name.lowercase()})",
      )
      val code = runSimulator(cliArgs)
      if (code != 0) {
        System.err.println(
          "android-simulator store update: target '${target.name}' failed with exit $code",
        )
        return code
      }
      touchedRoots += targetOut to targetLayout
    }

    if (validateAfter) {
      var anyError = false
      for ((root, layout) in touchedRoots) {
        val report = StoreScreenshots.validateDirectory(root, layout)
        printValidationReport(report, asJson = false)
        if (!report.ok) anyError = true
      }
      if (anyError) return 2
    }
    return 0
  }

  internal fun validate(rest: List<String>): Int {
    if (rest.isEmpty() || "-h" in rest || "--help" in rest) {
      println(USAGE)
      return 0
    }
    val asJson = "--json" in rest
    val layoutFlag =
      rest.flagValue("--layout")?.let { raw ->
        runCatching { StoreLayout.parse(raw) }
          .getOrElse {
            System.err.println("android-simulator store validate: ${it.message}")
            return 2
          }
      }
    val positionals = buildList {
      var i = 0
      while (i < rest.size) {
        val a = rest[i]
        when {
          a == "--layout" -> i += 2
          a.startsWith("-") -> i++
          else -> {
            add(a)
            i++
          }
        }
      }
    }
    val dirPath = positionals.firstOrNull()
    if (dirPath == null) {
      System.err.println("android-simulator store validate: missing <store-dir>")
      return 2
    }
    val root = File(dirPath)
    val layout = layoutFlag ?: StoreLayout.detect(root) ?: StoreLayout.FASTLANE
    val report = StoreScreenshots.validateDirectory(root, layout)
    printValidationReport(report, asJson)
    return if (report.ok) 0 else 2
  }

  internal fun init(rest: List<String>): Int {
    if ("-h" in rest || "--help" in rest) {
      println(USAGE)
      return 0
    }
    val layout = runCatching {
      StoreLayout.parse(rest.flagValue("--layout"))
    }
      .getOrElse {
        System.err.println("android-simulator store init: ${it.message}")
        return 2
      }
    val module = (rest.flagValue("--module") ?: "app").trimStart(':')
    val variant = rest.flagValue("--variant") ?: "main"
    val force = "--force" in rest
    val formFactors =
      (rest.flagValue("--form-factors") ?: "phone")
        .split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .distinct()
    if (formFactors.isEmpty()) {
      System.err.println("android-simulator store init: --form-factors cannot be empty")
      return 2
    }
    val positionals = buildList {
      var i = 0
      while (i < rest.size) {
        val a = rest[i]
        when {
          a in setOf("--layout", "--form-factors", "--module", "--variant") -> i += 2
          a.startsWith("-") -> i++
          else -> {
            add(a)
            i++
          }
        }
      }
    }
    val projectDir = File(positionals.firstOrNull() ?: ".").absoluteFile.normalize()
    val written = scaffoldProject(projectDir, layout, formFactors, module, variant, force)
    for (file in written) {
      println("Created ${file.relativeTo(projectDir).path}")
    }
    if (written.isEmpty()) {
      println("No files created (all target files already exist; pass --force to overwrite).")
    }
    println()
    println(nextStepsMessage(layout, module, variant))
    return 0
  }

  companion object {

    /**
     * Parses either a multi-target store manifest (`targets:` list) or a single scenario YAML
     * (`steps:` list) into a [StoreManifest].
     */
    internal fun parseManifestOrSingle(file: File): StoreManifest {
      val text = file.readText()
      val baseDir = file.absoluteFile.parentFile
      val root =
        if (file.extension.equals("json", ignoreCase = true) || text.trimStart().startsWith("{")) {
          Json.parseToJsonElement(text).jsonObject
        } else {
          ScenarioRunner.parseYamlObject(text)
        }
      val targetsEl = root["targets"]
      if (targetsEl == null) {
        val storeObj = root["store"] as? JsonObject
        val layout = StoreLayout.parse((storeObj?.get("layout") as? JsonPrimitive)?.contentOrNull)
        val outDir =
          (storeObj?.get("out") as? JsonPrimitive)
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?.let { resolveFile(baseDir, it) }
        val module = (storeObj?.get("module") as? JsonPrimitive)?.contentOrNull
        val variant = (storeObj?.get("variant") as? JsonPrimitive)?.contentOrNull
        val clean = (storeObj?.get("clean") as? JsonPrimitive)?.booleanOrNull ?: true
        val name = (root["name"] as? JsonPrimitive)?.contentOrNull ?: file.nameWithoutExtension
        return StoreManifest(
          layout = layout,
          outDir = outDir,
          module = module,
          variant = variant,
          clean = clean,
          targets = listOf(TargetSpec(name = name, scenario = file)),
        )
      }

      require(targetsEl is JsonArray && targetsEl.isNotEmpty()) {
        "${file.name}: 'targets' must be a non-empty list"
      }
      val layout = StoreLayout.parse((root["layout"] as? JsonPrimitive)?.contentOrNull)
      val outDir =
        (root["out"] as? JsonPrimitive)
          ?.contentOrNull
          ?.takeIf { it.isNotBlank() }
          ?.let { resolveFile(baseDir, it) }
      val module = (root["module"] as? JsonPrimitive)?.contentOrNull
      val variant = (root["variant"] as? JsonPrimitive)?.contentOrNull
      val clean = (root["clean"] as? JsonPrimitive)?.booleanOrNull ?: true

      val targets = targetsEl.mapIndexed { idx, el ->
        val obj =
          el as? JsonObject
            ?: throw IllegalArgumentException("${file.name}: targets[$idx] must be an object")
        val scenarioRaw =
          (obj["scenario"] as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalArgumentException(
              "${file.name}: targets[$idx] requires 'scenario' path",
            )
        val scenarioFile = resolveFile(baseDir, scenarioRaw)
        val name =
          (obj["name"] as? JsonPrimitive)?.contentOrNull ?: scenarioFile.nameWithoutExtension
        val extraArgs =
          (obj["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: emptyList()
        TargetSpec(
          name = name,
          scenario = scenarioFile,
          apk = (obj["apk"] as? JsonPrimitive)?.contentOrNull?.let { resolveFile(baseDir, it) },
          project =
            (obj["project"] as? JsonPrimitive)?.contentOrNull?.let { resolveFile(baseDir, it) },
          module = (obj["module"] as? JsonPrimitive)?.contentOrNull,
          variant = (obj["variant"] as? JsonPrimitive)?.contentOrNull,
          formFactor = (obj["formFactor"] as? JsonPrimitive)?.contentOrNull,
          device = (obj["device"] as? JsonPrimitive)?.contentOrNull,
          qualifiers = (obj["qualifiers"] as? JsonPrimitive)?.contentOrNull,
          state = (obj["state"] as? JsonPrimitive)?.contentOrNull?.let { resolveFile(baseDir, it) },
          locale = (obj["locale"] as? JsonPrimitive)?.contentOrNull,
          layout = (obj["layout"] as? JsonPrimitive)?.contentOrNull?.let { StoreLayout.parse(it) },
          outDir = (obj["out"] as? JsonPrimitive)?.contentOrNull?.let { resolveFile(baseDir, it) },
          extraArgs = extraArgs,
        )
      }
      return StoreManifest(
        layout = layout,
        outDir = outDir,
        module = module,
        variant = variant,
        clean = clean,
        targets = targets,
      )
    }

    internal fun scaffoldProject(
      projectDir: File,
      layout: StoreLayout,
      formFactors: List<String>,
      module: String,
      variant: String,
      force: Boolean,
    ): List<File> {
      val created = mutableListOf<File>()
      fun writeIfNeeded(file: File, content: String) {
        if (file.exists() && !force) return
        file.parentFile?.mkdirs()
        file.writeText(content)
        created += file
      }

      val storeDir = File(projectDir, "store")
      val outRel =
        when (layout) {
          StoreLayout.FASTLANE -> "../fastlane/metadata/android"
          StoreLayout.GPP -> "../$module/src/$variant/play/listings"
        }
      val layoutName = layout.name.lowercase()
      val separateFormFactors = formFactors.filter {
        it in setOf("wear", "tv", "auto", "car", "xr")
      }
      val phoneAndTablet = formFactors.filter { it !in setOf("wear", "tv", "auto", "car", "xr") }

      if (separateFormFactors.isEmpty()) {
        val devices =
          phoneAndTablet
            .map { if (it == "tablet7" || it == "tablet10") "tablet" else it }
            .distinct()
            .ifEmpty { listOf("phone") }
        writeIfNeeded(
          File(storeDir, "screenshots.yaml"),
          phoneScenarioTemplate(layoutName, outRel, devices),
        )
      } else {
        val targetsBlock = buildString {
          if (phoneAndTablet.isNotEmpty()) {
            val devices =
              phoneAndTablet
                .map { if (it == "tablet7" || it == "tablet10") "tablet" else it }
                .distinct()
            writeIfNeeded(
              File(storeDir, "phone.yaml"),
              phoneScenarioTemplate(layoutName, outRel, devices),
            )
            appendLine("  - name: phone")
            appendLine("    apk: ../$module/build/outputs/apk/debug/$module-debug.apk")
            appendLine("    scenario: phone.yaml")
          }
          for (ff in separateFormFactors) {
            val norm = if (ff == "car") "auto" else ff
            val scenarioName = "$norm.yaml"
            writeIfNeeded(
              File(storeDir, scenarioName),
              formFactorScenarioTemplate(norm, layoutName, outRel),
            )
            val ffFlag = if (norm == "auto") "car" else norm
            appendLine("  - name: $norm")
            appendLine("    apk: ../$norm/build/outputs/apk/debug/$norm-debug.apk")
            appendLine("    formFactor: $ffFlag")
            if (norm == "wear") {
              appendLine("    args: [--no-auto-surfaces]")
            }
            appendLine("    scenario: $scenarioName")
          }
        }
        val manifestYaml = buildString {
          appendLine("# Multi-form-factor Play Store screenshot manifest.")
          appendLine("# Run: android-simulator store update store/screenshots.yaml")
          appendLine("layout: $layoutName")
          appendLine("out: $outRel")
          appendLine("clean: true")
          appendLine("targets:")
          append(targetsBlock)
        }
        writeIfNeeded(File(storeDir, "screenshots.yaml"), manifestYaml)
      }

      when (layout) {
        StoreLayout.FASTLANE -> {
          writeIfNeeded(
            File(projectDir, "fastlane/actions/android_simulator_screenshots.rb"),
            fastlaneActionTemplate(),
          )
        }
        StoreLayout.GPP -> {
          writeIfNeeded(
            File(storeDir, "play-screenshots.gradle.kts"),
            agppGradleTemplate(module, variant),
          )
        }
      }
      return created
    }

    private fun phoneScenarioTemplate(
      layoutName: String,
      outRel: String,
      devices: List<String>,
    ): String {
      val deviceList = devices.joinToString(", ")
      return """
        name: store-phone-screenshots
        matrix:
          device: [$deviceList]
          locale: [en-US]
        store:
          layout: $layoutName
          out: $outRel
          clean: true
          frame: true
          background: "#1A1C1E"
          captionColor: "#FFFFFF"
          demoState: true
          captions:
            en-US:
              01_home: "Your app at a glance"
              02_detail: "Fast, clean, and reliable"
        steps:
          - wait: { until: still, ms: 3000 }
          - storeShot: 01_home
          # Navigate to your next screen and capture more shots (Play requires >= 2, max 8):
          # - tap: "Explore"
          # - wait: { until: still, ms: 2000 }
          - storeShot: 02_detail
      """
        .trimIndent() + "\n"
    }

    private fun formFactorScenarioTemplate(
      formFactor: String,
      layoutName: String,
      outRel: String,
    ): String {
      val note =
        when (formFactor) {
          "wear" ->
            "# Wear OS (WO-G5): 1:1 square >= 384px, circular crop on solid #000000 black\n" +
              "# background, 24-bit PNG (no alpha), UI-only (frame defaults to false)."
          "tv" -> "# Android TV: 16:9 landscape, 24-bit PNG (no alpha), UI-only (no frame)."
          "auto" -> "# Android Automotive OS: landscape, 24-bit PNG (no alpha), UI-only (no frame)."
          "xr" -> "# Android XR: 8:5 landscape (4-8 shots), 24-bit PNG (no alpha), UI-only."
          else -> "# UI-only form factor screenshot."
        }
      return buildString {
        appendLine("name: store-$formFactor-screenshots")
        appendLine(note)
        appendLine("matrix:")
        appendLine("  locale: [en-US]")
        appendLine("store:")
        appendLine("  layout: $layoutName")
        appendLine("  out: $outRel")
        appendLine("  clean: true")
        appendLine("  demoState: true")
        appendLine("steps:")
        appendLine("  - wait: { until: still, ms: 3000 }")
        appendLine("  - storeShot: 01_${formFactor}_home")
      }
    }

    private fun fastlaneActionTemplate(): String =
      """
      module Fastlane
        module Actions
          class AndroidSimulatorScreenshotsAction < Action
            INSTALL_URL = "https://raw.githubusercontent.com/yschimke/android-simulator/main/scripts/install.sh"

            def self.run(params)
              cli = resolve_cli(params[:cli], params[:auto_install])
              cmd = [cli, "store", "update", "--layout", "fastlane"]
              cmd += ["--out", params[:out]] if params[:out]
              cmd += ["--apk", params[:apk]] if params[:apk]
              cmd += ["--no-clean"] unless params[:clean]
              cmd += ["--no-validate"] unless params[:validate]
              cmd << params[:config]
              Actions.sh(*cmd)
            end

            def self.resolve_cli(cli, auto_install)
              return cli if File.executable?(cli)
              which_path = `command -v #{cli} 2>/dev/null`.strip
              return which_path unless which_path.empty?

              local_bin = File.expand_path("~/.local/bin/android-simulator")
              return local_bin if File.executable?(local_bin)

              unless auto_install
                UI.user_error!(
                  "android-simulator not found (looked for '#{cli}' and '#{local_bin}'). " \
                  "Install it with: curl -fsSL #{INSTALL_URL} | bash"
                )
              end

              UI.message("Installing android-simulator via #{INSTALL_URL}...")
              Actions.sh("curl", "-fsSL", INSTALL_URL, "-o", "/tmp/install-android-simulator.sh")
              Actions.sh("bash", "/tmp/install-android-simulator.sh")
              return local_bin if File.executable?(local_bin)

              cli
            end

            def self.description
              "Capture and validate Google Play Store screenshots using android-simulator"
            end

            def self.available_options
              [
                FastlaneCore::ConfigItem.new(
                  key: :config,
                  description: "Path to store screenshots manifest or scenario YAML",
                  default_value: "store/screenshots.yaml"
                ),
                FastlaneCore::ConfigItem.new(
                  key: :apk,
                  description: "Optional APK path for single-scenario mode",
                  optional: true
                ),
                FastlaneCore::ConfigItem.new(
                  key: :out,
                  description: "Fastlane Android metadata directory",
                  default_value: "fastlane/metadata/android"
                ),
                FastlaneCore::ConfigItem.new(
                  key: :clean,
                  description: "Prune stale screenshots in updated directories",
                  is_string: false,
                  default_value: true
                ),
                FastlaneCore::ConfigItem.new(
                  key: :validate,
                  description: "Validate generated screenshots against Play Store rules",
                  is_string: false,
                  default_value: true
                ),
                FastlaneCore::ConfigItem.new(
                  key: :auto_install,
                  description: "Automatically install android-simulator if not already on PATH",
                  is_string: false,
                  default_value: true
                ),
                FastlaneCore::ConfigItem.new(
                  key: :cli,
                  description: "Path to android-simulator executable",
                  default_value: ENV.fetch("ANDROID_SIMULATOR_CLI", "android-simulator")
                )
              ]
            end

            def self.is_supported?(platform)
              platform == :android
            end
          end
        end
      end
      """
        .trimIndent() + "\n"

    private fun agppGradleTemplate(module: String, variant: String): String =
      """
      // Gradle Play Publisher (AGPP / com.github.triplet.play) integration for android-simulator.
      // Apply from your root or :$module build.gradle.kts:
      //   apply(from = rootProject.file("store/play-screenshots.gradle.kts"))

      val simulatorCli = providers.environmentVariable("ANDROID_SIMULATOR_CLI")
        .orElse("android-simulator")

      val updatePlayScreenshots = tasks.register<Exec>("updatePlayScreenshots") {
        group = "publishing"
        description = "Capture and validate Play Store screenshots into $module/src/$variant/play/listings"
        workingDir = rootProject.projectDir
        commandLine(
          simulatorCli.get(),
          "store",
          "update",
          "--layout", "agpp",
          "--project", rootProject.projectDir.absolutePath,
          "--module", "$module",
          "--variant", "$variant",
          rootProject.file("store/screenshots.yaml").absolutePath,
        )
      }

      tasks.register<Exec>("validatePlayScreenshots") {
        group = "verification"
        description = "Validate $module/src/$variant/play/listings screenshots against Play Store rules"
        workingDir = rootProject.projectDir
        commandLine(
          simulatorCli.get(),
          "store",
          "validate",
          "--layout", "agpp",
          rootProject.file("$module/src/$variant/play/listings").absolutePath,
        )
      }

      // Optional: automatically refresh screenshots before publishing listings:
      // tasks.matching { it.name == "publishReleaseListing" }.configureEach {
      //   dependsOn(updatePlayScreenshots)
      // }
      """
        .trimIndent() + "\n"

    private fun nextStepsMessage(layout: StoreLayout, module: String, variant: String): String =
      when (layout) {
        StoreLayout.FASTLANE ->
          """
          Next steps (Fastlane):
            1. Add a lane in fastlane/Fastfile:
                 lane :screenshots do
                   gradle(task: "assembleDebug")
                   android_simulator_screenshots(config: "store/screenshots.yaml")
                 end
                 lane :update_play_screenshots do
                   screenshots
                   upload_to_play_store(skip_upload_apk: true, skip_upload_aab: true, skip_upload_metadata: true)
                 end
            2. Run: fastlane android screenshots
               or:  android-simulator store update store/screenshots.yaml
          """
            .trimIndent()
        StoreLayout.GPP ->
          """
          Next steps (Gradle Play Publisher / AGPP):
            1. Apply store/play-screenshots.gradle.kts in your build.gradle.kts:
                 apply(from = rootProject.file("store/play-screenshots.gradle.kts"))
            2. Run: ./gradlew assembleDebug updatePlayScreenshots
               or:  android-simulator store update --layout agpp --project . --module $module --variant $variant store/screenshots.yaml
            3. Publish listings: ./gradlew :$module:publishReleaseListing
          """
            .trimIndent()
      }

    private fun resolveFile(baseDir: File?, raw: String): File {
      val f = File(raw)
      return if (f.isAbsolute || baseDir == null) f else File(baseDir, raw).normalize()
    }

    private val prettyJson = Json { prettyPrint = true }

    internal fun resolveJavaExecutable(
      javaHome: String? = System.getProperty("java.home"),
      osName: String = System.getProperty("os.name", ""),
    ): String {
      if (!javaHome.isNullOrBlank()) {
        val isWindows = osName.contains("win", ignoreCase = true)
        val candidate = File(javaHome, if (isWindows) "bin/java.exe" else "bin/java")
        if (candidate.isFile) return candidate.absolutePath
      }
      return ProcessHandle.current().info().command().orElse("java")
    }

    private fun launchSimulatorSubprocess(cliArgs: List<String>): Int {
      val java = resolveJavaExecutable()
      val jvmArgs = ManagementFactory.getRuntimeMXBean().inputArguments
      val command =
        listOf(java) +
          jvmArgs +
          listOf(
            "-cp",
            System.getProperty("java.class.path"),
            "ee.schimke.composeai.cli.simulator.SimulatorMainKt",
          ) +
          cliArgs
      return ProcessBuilder(command).inheritIO().start().waitFor()
    }

    private fun printValidationReport(
      report: StoreScreenshots.ValidationReport,
      asJson: Boolean,
    ) {
      if (asJson) {
        println(prettyJson.encodeToString(JsonObject.serializer(), report.toJson()))
        return
      }
      val status = if (report.ok) "PASS" else "FAIL"
      println(
        "Store screenshot validation [$status]: ${report.checkedFiles} file(s), " +
          "${report.errors.size} error(s), ${report.warnings.size} warning(s) " +
          "(${report.layout.name.lowercase()} @ ${report.root.path})",
      )
      for (issue in report.issues) {
        val tag = if (issue.severity == StoreScreenshots.IssueSeverity.ERROR) "ERROR" else "WARN"
        val loc = issue.file?.path?.let { "$it: " } ?: ""
        println("  [$tag] $loc${issue.message}")
      }
    }

    val USAGE =
      """
      Usage:
        android-simulator store update [options] <config-or-scenario.yaml>
        android-simulator store validate [--layout fastlane|gpp|agpp] [--json] <store-dir>
        android-simulator store init [--layout fastlane|gpp|agpp] [--form-factors phone,tablet,wear] [dir]

      Subcommands:
        update     Capture Play Store screenshots into a fastlane or AGPP directory, prune stale
                   files in updated directories, and validate Play Store form-factor rules.
        validate   Validate an existing fastlane (fastlane/metadata/android) or AGPP
                   (<module>/src/<variant>/play/listings) tree against Google Play rules.
        init       Scaffold store/screenshots.yaml plus a Fastlane action or AGPP Gradle tasks.

      Update options:
        --layout fastlane|gpp|agpp   Override output directory layout
        --out <dir>                  Override output root directory
        --project <dir>              Project root for default fastlane/AGPP output paths
        --module <name>              Android module name for AGPP layout (default: app)
        --variant <name>             Android source set for AGPP layout (default: main)
        --clean / --no-clean         Prune stale screenshots in updated dirs (default: --clean)
        --validate / --no-validate   Validate screenshots after capture (default: --validate)
        --report-dir <dir>           Directory for scenario reports
        (Any simulator flags such as --apk, --form-factor, --device, --state are forwarded.)
      """
        .trimIndent()
  }
}

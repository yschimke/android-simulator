package ee.schimke.composeai.cli.simulator

/** Extracts the first value for [flag] from `--flag value` or `--flag=value`. */
internal fun List<String>.flagValue(flag: String): String? {
  val prefix = "$flag="
  for (i in indices) {
    val arg = this[i]
    if (arg == flag && i + 1 < size) return this[i + 1]
    if (arg.startsWith(prefix)) return arg.removePrefix(prefix)
  }
  return null
}

/** Extracts every value for a repeatable [flag] from `--flag value` or `--flag=value`. */
internal fun List<String>.flagValuesAll(flag: String): List<String> = buildList {
  val prefix = "$flag="
  var i = 0
  while (i < this@flagValuesAll.size) {
    val arg = this@flagValuesAll[i]
    when {
      arg == flag && i + 1 < this@flagValuesAll.size -> {
        add(this@flagValuesAll[i + 1])
        i += 2
      }
      arg.startsWith(prefix) -> {
        add(arg.removePrefix(prefix))
        i++
      }
      else -> i++
    }
  }
}

/** Positional arguments of `dwf-runtime`, skipping its value-consuming flags. */
internal fun dwfRuntimePositionals(args: List<String>): List<String> {
  val valueFlags = setOf("--apk", "--serial", "--output", "-o")
  return buildList {
    var i = 0
    while (i < args.size) {
      val arg = args[i]
      when {
        arg in valueFlags -> i += 2
        arg.startsWith("-") -> i++
        else -> {
          add(arg)
          i++
        }
      }
    }
  }
}

/** First positional argument of `android-simulator`, skipping known value-consuming flags. */
internal fun firstSimulatorPositional(args: List<String>): String? {
  var i = 0
  while (i < args.size) {
    val arg = args[i]
    when {
      arg == "--" -> return args.getOrNull(i + 1)
      arg in SIMULATOR_VALUE_FLAGS -> i += 2
      arg.startsWith("-") -> i++
      else -> return arg
    }
  }
  return null
}

/**
 * Validates [args] for [AndroidSimulatorCommand], returning the first unknown option or missing
 * option value, or null when every option is recognized.
 */
internal fun findSimulatorOptionError(args: List<String>): String? {
  var i = 0
  while (i < args.size) {
    val arg = args[i]
    if (arg == "--") break
    if (!arg.startsWith("-") || arg == "-") {
      i++
      continue
    }
    val eq = arg.indexOf('=')
    val flag = if (eq >= 0) arg.substring(0, eq) else arg
    when {
      eq >= 0 && flag in LAUNCH_VALUE_FLAGS -> i++
      eq < 0 && arg in LAUNCH_VALUE_FLAGS -> {
        if (i + 1 >= args.size) return "option $arg requires a value"
        i += 2
      }
      arg in LAUNCH_SWITCH_FLAGS -> i++
      else -> return "unknown option: $arg"
    }
  }
  return null
}

internal val LAUNCH_VALUE_FLAGS: Set<String> =
  setOf(
    "--additional-test-output-dir",
    "--allow-host",
    "--allow-host-ports",
    "--ambient-after",
    "--anr-timeout",
    "--aot-out",
    "--flat-out",
    "--app",
    "--apps",
    "--asset-links",
    "--asset-links-file",
    "--audio",
    "--audio-record",
    "--backend",
    "--browser",
    "--bundle-out",
    "--complication",
    "--control",
    "--coverage-out",
    "--cutout",
    "--data-layer",
    "--debug-port",
    "--device",
    "--disable-plugin",
    "--display",
    "--dwf-runtime",
    "--fake-services",
    "--findings",
    "--findings-ignore",
    "--fingerprint",
    "--firebase-emulator",
    "--firebase-project",
    "--flavor",
    "--font-scale",
    "--form-factor",
    "--from-snapshot",
    "--gradle-arg",
    "--grpc-port",
    "--home",
    "--host-approval",
    "--http-proxy",
    "--image",
    "--input-mode",
    "--install",
    "--instrument",
    "--jar",
    "--java",
    "--jvm-opt",
    "--links",
    "--location",
    "--log-network",
    "--map-tiles",
    "--max-heap",
    "--model",
    "--module",
    "--network",
    "--network-replay",
    "--network-replay-miss",
    "--peer",
    "--pair",
    "--pair-module",
    "--pair-qualifiers",
    "--pcap",
    "--play-services",
    "--plugin",
    "--profile",
    "--project",
    "--prop",
    "--proxy-ca",
    "--qualifiers",
    "--record",
    "--report-dir",
    "--sandbox",
    "--sandbox-network",
    "--scenario",
    "--screen-size",
    "--sdk",
    "--serial",
    "--shards",
    "--size",
    "--state",
    "--still",
    "--still-canvas",
    "--still-every",
    "--still-size",
    "--still-window",
    "--store-device",
    "--store-layout",
    "--store-locale",
    "--store-out",
    "--style",
    "--test-json",
    "--test-report",
    "--tests",
    "--tile",
    "--user-ca",
    "--variant",
    "--watchface",
    "--wear-companion",
    "--weather",
    "--webview",
    "--widget",
    "--window-shape",
  )

private val LAUNCH_SWITCH_FLAGS: Set<String> =
  setOf(
    "--adb",
    "--android-test",
    "--experimental",
    "--firebase-live",
    "--fresh",
    "--uninstall",
    "--blockers",
    "--debug",
    "--desk-clock",
    "--desktop",
    "--detect-leaks",
    "--dont-keep-activities",
    "--global-status-bar",
    "--headless",
    "--help",
    "--hide-agent",
    "--host-status-bar",
    "--index",
    "--inspect-network",
    "--launcher",
    "--live",
    "--no-auto-surfaces",
    "--no-inspect-network",
    "--no-on-top",
    "--no-profile",
    "--no-providers",
    "--no-sandbox",
    "--no-standby",
    "--no-store-clean",
    "--no-system-apps",
    "--no-theme-from-watchface",
    "--no-warm-compile",
    "--no-world",
    "--one-process",
    "--pool",
    "--pool-stop",
    "--prepare",
    "--prepare-runtime",
    "--privacy-canaries",
    "--relaunch",
    "--screen-lock",
    "--screen-reader",
    "--screensaver",
    "--standby",
    "--still-ambient",
    "--still-awake",
    "--still-square",
    "--store-clean",
    "--strict-mode",
    "--system-apps",
    "--theme-from-watchface",
    "--train-aot",
    "--flatten-framework",
    "--tray",
    "--update-goldens",
    "--verbose",
    "--version",
    "--wait-for-debugger",
    "--wear-renderers",
    "--window",
    "-V",
    "-h",
    "-v",
  )

private val SIMULATOR_VALUE_FLAGS: Set<String> =
  LAUNCH_VALUE_FLAGS +
    setOf(
      "--adb-port",
      "--android-jar",
      "--apk",
      "--flat-out",
      "--build-dir",
      "--data-dir",
      "--dwf-renderer-apk",
      "--output",
      "--serial",
      "-o",
    )

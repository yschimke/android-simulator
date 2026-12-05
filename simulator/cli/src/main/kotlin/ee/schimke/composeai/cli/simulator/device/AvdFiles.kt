package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import java.io.File

/**
 * The files an emulator leaves for Android Studio to find it by: an AVD directory with a
 * `config.ini` (the display size and density, and `tag.id` saying phone or watch), the
 * `hardware-qemu.ini` a running emulator writes beside it, and a system image directory whose
 * `source.properties` gives the API level — Studio's `EmulatorConfiguration.readAvdDefinition`
 * reads all three and drops the device from Running Devices if any is missing — and a discovery
 * file, `pid_<pid>.ini`, in the registration directory every running emulator writes to, naming its
 * console, adb and gRPC ports and the gRPC token. Studio's emulator catalog reads the directory and
 * connects to the gRPC endpoint of each live process listed there.
 */
internal object AvdFiles {

  /** `config.ini`'s hardware entries, also `EmulatorStatus.hardwareConfig`. */
  fun hardware(config: VirtualDevice.Config): List<Pair<String, String>> {
    val formFactor = config.formFactor
    val preset = config.devicePreset?.lowercase()
    val foldable = config.isFoldable
    val deviceName =
      when {
        formFactor == ApkFormFactor.WEAR -> "wearos_large_round"
        formFactor == ApkFormFactor.TV -> "tv_1080p"
        formFactor == ApkFormFactor.GLIMMER -> "ai_glasses_device"
        formFactor == ApkFormFactor.XR || formFactor == ApkFormFactor.QUEST -> "xr_headset_device"
        formFactor == ApkFormFactor.CAR -> "automotive_1024p_landscape"
        foldable -> "pixel_fold"
        preset == "tablet" -> "medium_tablet"
        preset == "desktop" -> "desktop_medium"
        else -> "medium_phone"
      }
    val orientation = if (config.widthPx > config.heightPx) "landscape" else "portrait"
    val (tagId, tagDisplay) =
      when (formFactor) {
        ApkFormFactor.WEAR -> "android-wear" to "Wear OS"
        ApkFormFactor.TV -> "android-tv" to "Android TV"
        ApkFormFactor.GLIMMER -> "ai-glasses" to "Android XR AI Glasses"
        ApkFormFactor.XR -> "google-xr" to "Android XR"
        ApkFormFactor.CAR -> "android-automotive" to "Automotive"
        else -> "google_apis" to "Google APIs"
      }
    val entries =
      mutableListOf(
        "AvdId" to config.avdName,
        "avd.ini.displayname" to config.avdName.replace('_', ' '),
        "abi.type" to "x86_64",
        "hw.device.manufacturer" to "Compose Preview",
        "hw.device.name" to deviceName,
        "hw.lcd.width" to config.widthPx.toString(),
        "hw.lcd.height" to config.heightPx.toString(),
        "hw.lcd.density" to config.densityDpi.toString(),
        "hw.initialOrientation" to orientation,
        "hw.keyboard" to "yes",
        "hw.arc" to "false",
        "hw.audioInput" to "yes",
        "hw.battery" to "yes",
        "hw.gps" to "yes",
        "hw.accelerometer" to "yes",
        "hw.gyroscope" to "yes",
        "hw.sensors.orientation" to "yes",
        "hw.sensors.proximity" to "yes",
        "hw.sensors.light" to "yes",
        "hw.sensors.pressure" to "yes",
        "hw.sensors.humidity" to "yes",
        "hw.sensors.magnetic_field" to "yes",
        "hw.sensors.temperature" to "yes",
        "hw.sensors.heart_rate" to "yes",
        "showDeviceFrame" to "no",
        "tag.id" to tagId,
        "tag.display" to tagDisplay,
        "target" to "android-${config.sdk}",
        "image.sysdir.1" to "$SYSTEM_IMAGE/",
      )
    if (formFactor == ApkFormFactor.WEAR) {
      entries += "hw.rotary_input" to "yes"
    }
    if (formFactor == ApkFormFactor.TV) {
      entries += "hw.dPad" to "yes"
    }
    if (formFactor == ApkFormFactor.GLIMMER) {
      entries += "hw.dPad" to "yes"
      entries += "hw.touchpad" to "yes"
    }
    if (foldable) {
      val folded = preset == "foldable-folded"
      val innerW = if (folded) 673 * config.densityDpi / 160 else config.widthPx
      val innerH = if (folded) 841 * config.densityDpi / 160 else config.heightPx
      val coverW = if (folded) config.widthPx else 411 * config.densityDpi / 160
      val coverH = if (folded) config.heightPx else minOf(innerH, 891 * config.densityDpi / 160)
      entries +=
        listOf(
          "hw.sensor.hinge" to "yes",
          "hw.sensor.hinge.count" to "1",
          "hw.sensor.hinge.type" to "1",
          "hw.sensor.hinge.sub_type" to "1",
          "hw.sensor.hinge.ranges" to "0-180",
          "hw.sensor.hinge.defaults" to (if (folded) "0" else "180"),
          "hw.sensor.hinge.areas" to "${innerW / 2}-0-0-$innerH",
          "hw.sensor.posture_list" to "1, 2, 3",
          "hw.sensor.hinge_angles_posture_definitions" to "0-30, 30-150, 150-180",
          "hw.sensor.hinge.fold_to_displayRegion.0.1_at_posture" to "1",
          "hw.displayRegion.0.1.xOffset" to "0",
          "hw.displayRegion.0.1.yOffset" to "0",
          "hw.displayRegion.0.1.width" to coverW.toString(),
          "hw.displayRegion.0.1.height" to coverH.toString(),
        )
    } else {
      entries += "hw.sensor.hinge" to "no"
    }
    return entries
  }

  /** Where `image.sysdir.1` points, relative to the AVD directory standing in as the SDK root. */
  private const val SYSTEM_IMAGE = "system-image"

  /** Writes the AVD directory and returns it. */
  fun writeAvd(config: VirtualDevice.Config): File {
    val dir = File(config.dir, "${config.avdName}.avd")
    dir.mkdirs()
    val hardware = hardware(config)
    File(dir, "config.ini").writeIni(hardware)
    File(dir, "hardware-qemu.ini").writeIni(hardware + ("android.sdk.root" to dir.absolutePath))
    File(dir, "$SYSTEM_IMAGE/source.properties")
      .apply { parentFile.mkdirs() }
      .writeIni(listOf("AndroidVersion.ApiLevel" to config.sdk.toString()))
    return dir
  }

  private fun File.writeIni(entries: List<Pair<String, String>>) =
    writeText(entries.joinToString("\n", postfix = "\n") { (k, v) -> "$k=$v" })

  /** The emulator's registration directory on this host, as the emulator and Studio compute it. */
  fun registrationDirectory(env: Map<String, String> = System.getenv()): File {
    val os = System.getProperty("os.name").lowercase()
    val home = System.getProperty("user.home")
    return when {
      os.contains("mac") -> File(home, "Library/Caches/TemporaryItems/avd/running")
      os.contains("win") ->
        File(env["LOCALAPPDATA"] ?: "$home\\AppData\\Local", "Temp\\avd\\running")
      !env["XDG_RUNTIME_DIR"].isNullOrBlank() -> File(env["XDG_RUNTIME_DIR"], "avd/running")
      else -> File("/tmp/android-${System.getProperty("user.name")}/avd/running")
    }
  }

  /**
   * Writes `pid_<pid>.ini` for this process. `-qt-hide-window` in `cmdline` is how an embedded
   * emulator is told apart from one with its own window: Studio shows that kind in Running Devices.
   */
  fun writeDiscovery(
    config: VirtualDevice.Config,
    avdDir: File,
    grpcPort: Int,
    token: String,
  ): File {
    val dir = registrationDirectory()
    dir.mkdirs()
    val file = File(dir, "pid_${ProcessHandle.current().pid()}.ini")
    file.writeText(
      discovery(config, avdDir, grpcPort, token).joinToString("\n", postfix = "\n") { (k, v) ->
        "$k=$v"
      },
    )
    file.deleteOnExit()
    return file
  }

  fun discovery(
    config: VirtualDevice.Config,
    avdDir: File,
    grpcPort: Int,
    token: String,
  ): List<Pair<String, String>> =
    listOf(
      "port.serial" to config.consolePort.toString(),
      "port.adb" to config.adbPort.toString(),
      "avd.name" to config.avdName,
      "avd.dir" to avdDir.absolutePath,
      "avd.id" to config.avdName,
      "cmdline" to
        "\"compose-preview\" \"launch\" \"-avd\" \"${config.avdName}\" \"-qt-hide-window\" \"-grpc-use-token\"",
      "grpc.port" to grpcPort.toString(),
      "grpc.token" to token,
    )
}

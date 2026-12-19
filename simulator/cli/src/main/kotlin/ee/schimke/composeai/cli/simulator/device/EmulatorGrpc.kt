package ee.schimke.composeai.cli.simulator.device

import com.android.emulator.control.AndroidEvent
import com.android.emulator.control.AngularVelocity
import com.android.emulator.control.AudioFormat
import com.android.emulator.control.AudioPacket
import com.android.emulator.control.BatteryState
import com.android.emulator.control.BootCompletedNotification
import com.android.emulator.control.BrightnessValue
import com.android.emulator.control.Camera
import com.android.emulator.control.CameraList
import com.android.emulator.control.ClipData
import com.android.emulator.control.DisplayConfiguration
import com.android.emulator.control.DisplayConfigurations
import com.android.emulator.control.DisplayConfigurationsChangedNotification
import com.android.emulator.control.DisplayMode
import com.android.emulator.control.DisplayModeValue
import com.android.emulator.control.DisplayPowerModeNotification
import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.EmulatorStatus
import com.android.emulator.control.Entry
import com.android.emulator.control.EntryList
import com.android.emulator.control.Environment
import com.android.emulator.control.ExtendedControlsStatus
import com.android.emulator.control.Fingerprint
import com.android.emulator.control.FoldedDisplay
import com.android.emulator.control.GpsState
import com.android.emulator.control.Image
import com.android.emulator.control.ImageFormat
import com.android.emulator.control.ImageTransport
import com.android.emulator.control.InputEvent
import com.android.emulator.control.KeyboardEvent
import com.android.emulator.control.LogMessage
import com.android.emulator.control.LogcatEntry as ProtoLogcatEntry
import com.android.emulator.control.MicrophoneState
import com.android.emulator.control.MouseEvent
import com.android.emulator.control.Notification
import com.android.emulator.control.PaneEntry
import com.android.emulator.control.ParameterValue
import com.android.emulator.control.PenEvent
import com.android.emulator.control.PhoneCall
import com.android.emulator.control.PhoneNumber
import com.android.emulator.control.PhoneResponse
import com.android.emulator.control.PhysicalModelValue
import com.android.emulator.control.Posture
import com.android.emulator.control.Rotation
import com.android.emulator.control.RotationRadian
import com.android.emulator.control.SensorValue
import com.android.emulator.control.SmsMessage
import com.android.emulator.control.ThemingStyle
import com.android.emulator.control.TouchEvent
import com.android.emulator.control.TouchpadEvent
import com.android.emulator.control.Translation
import com.android.emulator.control.UiControllerGrpc
import com.android.emulator.control.UserConfig
import com.android.emulator.control.UserConfigEntry
import com.android.emulator.control.Velocity
import com.android.emulator.control.VmConfiguration
import com.android.emulator.control.VmRunState
import com.android.emulator.control.WheelEvent
import com.android.emulator.control.XrCommand
import com.android.emulator.control.XrOptions
import com.google.protobuf.ByteString
import com.google.protobuf.Empty
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.desktop.FfmpegMicrophone
import ee.schimke.composeai.cli.simulator.desktop.HostMicrophone
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.StreamObserver
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import javax.imageio.ImageIO
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The emulator's gRPC `EmulatorController` and `UiController` services (Android Studio's
 * `emulator_controller.proto` and `ui_controller_service.proto`, from
 * `com.android.tools.emulator:proto`), served for the simulator: what Studio's Running Devices
 * window and Extended Controls use to show displays, fold/unfold foldables, switch resizable
 * display modes, drive Glimmer (AI glasses) touchpad clicks/swipes, pass mouse/touch/pen/wheel/key
 * input, configure battery, GPS, clipboard, SMS, fingerprint, virtual sensors, brightness,
 * microphone, audio streaming/injection, multi-display, and stream notifications and logcat.
 *
 * Calls must carry `authorization: Bearer <token>`, the token the discovery file names, as the
 * emulator's do.
 */
internal class EmulatorGrpc(
  private val device: VirtualDevice,
  port: Int,
  private val token: String,
  private val hostMicrophone: HostMicrophone = FfmpegMicrophone,
  private val clockMs: () -> Long = System::currentTimeMillis,
  private val micRingHeadroomNanos: Long = MIC_RING_HEADROOM_NANOS,
) : AutoCloseable {

  private val notificationSubscribers =
    CopyOnWriteArraySet<ServerCallStreamObserver<Notification>>()
  private val clipboardSubscribers = CopyOnWriteArraySet<ServerCallStreamObserver<ClipData>>()
  private val sensorSubscribers =
    ConcurrentHashMap<
      SensorValue.SensorType,
      CopyOnWriteArraySet<ServerCallStreamObserver<SensorValue>>,
    >()
  private val physicalSubscribers =
    ConcurrentHashMap<
      PhysicalModelValue.PhysicalType,
      CopyOnWriteArraySet<ServerCallStreamObserver<PhysicalModelValue>>,
    >()
  private val streamStateLock = Any()
  private val physicalOverrides = ConcurrentHashMap<PhysicalModelValue.PhysicalType, List<Float>>()
  private val secondaryBrightness = ConcurrentHashMap<BrightnessValue.LightType, Int>()
  private val micLock = Any()
  private val micDeliveryLock = Any()
  private var activeHostMic: AutoCloseable? = null
  private var hostMicGeneration = 0

  @Volatile
  private var currentPosture: Posture.PostureValue =
    when {
      device.config.devicePreset.equals("foldable-folded", ignoreCase = true) ->
        Posture.PostureValue.POSTURE_CLOSED
      device.config.isFoldable -> Posture.PostureValue.POSTURE_OPENED
      else -> Posture.PostureValue.POSTURE_UNKNOWN
    }

  @Volatile
  private var currentDisplayMode: DisplayModeValue =
    when (device.config.devicePreset?.lowercase()) {
      "foldable",
      "foldable-folded" -> DisplayModeValue.FOLDABLE
      "tablet" -> DisplayModeValue.TABLET
      "desktop" -> DisplayModeValue.DESKTOP
      else -> DisplayModeValue.PHONE
    }

  @Volatile private var displayPowerMode = DisplayPowerModeNotification.PowerMode.ON
  @Volatile private var microphoneEnabled = true
  @Volatile private var extendedControlsVisible = false
  @Volatile private var uiTheme = ThemingStyle.Style.LIGHT

  private val xrLock = Any()
  private var xrEnvironment = XrOptions.Environment.LIVING_ROOM_DAY
  private var xrPassthroughCoefficient = 0f
  private var xrDimmingValue = 0f
  private var xrHeadYawDeg = 0f
  private var xrHeadPitchDeg = 0f
  private var xrHeadX = 0f
  private var xrHeadY = 0f
  private var xrHeadZ = DEFAULT_XR_HEAD_Z
  private var xrDefaultHeadZ = DEFAULT_XR_HEAD_Z
  private var xrPoseSyncedLink: SimulatorLink? = null
  private var xrLinearVelX = 0f
  private var xrLinearVelY = 0f
  private var xrLinearVelZ = 0f
  private var xrAngularVelX = 0f
  private var xrAngularVelY = 0f
  private var xrAngularVelZ = 0f
  private var xrVelocityThread: Thread? = null
  @Volatile private var closed = false

  private val server: Server =
    IdentityEncoding.install(NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", port)))
      .maxInboundMessageSize(16 * 1024 * 1024)
      .addService(ServerInterceptors.intercept(Controller(), Auth()))
      .addService(ServerInterceptors.intercept(UiController(), Auth()))
      .addService(ServerInterceptors.intercept(EmulatorSnapshots(device), Auth()))
      .build()

  val port: Int
    get() = server.port

  fun start(): EmulatorGrpc {
    server.start()
    return this
  }

  override fun close() {
    closed = true
    stopXrVelocity()
    stopHostMicrophone(notifySimulator = false)
    server.shutdownNow()
  }

  private fun stopXrVelocity() {
    synchronized(xrLock) {
      xrLinearVelX = 0f
      xrLinearVelY = 0f
      xrLinearVelZ = 0f
      xrAngularVelX = 0f
      xrAngularVelY = 0f
      xrAngularVelZ = 0f
      xrVelocityThread?.interrupt()
      xrVelocityThread = null
    }
  }

  /** Called when an external transport (e.g. `adb emu fold`) changes the device's posture. */
  fun notifyPosture(postureName: String, hingeAngle: Float? = null) {
    val value = postureValueOf(postureName)
    synchronized(streamStateLock) {
      currentPosture = value
      broadcastNotification(
        Notification.newBuilder().setPosture(Posture.newBuilder().setValue(value)).build(),
      )
      broadcastPhysicalModel(
        PhysicalModelValue.PhysicalType.POSTURE,
        listOf(value.number.toFloat()),
      )
      (hingeAngle ?: defaultHingeAngleFor(value))?.let { broadcastHingeAngle(it) }
    }
  }

  private fun defaultHingeAngleFor(posture: Posture.PostureValue): Float? =
    when (posture) {
      Posture.PostureValue.POSTURE_CLOSED,
      Posture.PostureValue.POSTURE_FLIPPED,
      Posture.PostureValue.POSTURE_TENT -> 0f
      Posture.PostureValue.POSTURE_HALF_OPENED -> 90f
      Posture.PostureValue.POSTURE_OPENED -> 180f
      else -> null
    }

  private fun broadcastHingeAngle(angle: Float) {
    val values = listOf(angle)
    broadcastPhysicalModel(PhysicalModelValue.PhysicalType.HINGE_ANGLE0, values)
    broadcastPhysicalModel(PhysicalModelValue.PhysicalType.HINGE_ANGLE1, values)
    broadcastPhysicalModel(PhysicalModelValue.PhysicalType.HINGE_ANGLE2, values)
  }

  private fun logcatTimestampMs(stamp: String?): Long {
    val parsed = stamp?.let { LogcatOptions.parseStamp(it) } ?: return System.currentTimeMillis()
    return parsed.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
  }

  private fun broadcastNotification(notification: Notification) {
    for (subscriber in notificationSubscribers) {
      if (subscriber.isCancelled) {
        notificationSubscribers.remove(subscriber)
        continue
      }
      runCatching { synchronized(subscriber) { subscriber.onNext(notification) } }
        .onFailure { notificationSubscribers.remove(subscriber) }
    }
  }

  private fun maybeNotifyDisplayPower(reply: JsonObject) {
    val mode =
      when (reply["state"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
        "on",
        "interactive" -> DisplayPowerModeNotification.PowerMode.ON
        "ambient",
        "doze" -> DisplayPowerModeNotification.PowerMode.DOZE
        "off" -> DisplayPowerModeNotification.PowerMode.OFF
        else -> null
      } ?: return
    if (mode != displayPowerMode) {
      displayPowerMode = mode
      broadcastNotification(
        Notification.newBuilder()
          .setDisplayPowerMode(DisplayPowerModeNotification.newBuilder().setPowerMode(mode))
          .build(),
      )
    }
  }

  private fun broadcastSensor(sensorName: String, values: List<Float>) {
    for ((target, subscribers) in sensorSubscribers) {
      if (sensorNameFor(target) != sensorName) continue
      val update =
        SensorValue.newBuilder()
          .setTarget(target)
          .setStatus(SensorValue.State.OK)
          .setValue(ParameterValue.newBuilder().addAllData(values))
          .build()
      for (subscriber in subscribers) {
        if (subscriber.isCancelled) {
          subscribers.remove(subscriber)
          continue
        }
        runCatching { synchronized(subscriber) { subscriber.onNext(update) } }
          .onFailure { subscribers.remove(subscriber) }
      }
    }
  }

  private fun broadcastPhysicalModel(
    target: PhysicalModelValue.PhysicalType,
    values: List<Float>,
  ) {
    val subscribers = physicalSubscribers[target] ?: return
    val update =
      PhysicalModelValue.newBuilder()
        .setTarget(target)
        .setStatus(PhysicalModelValue.State.OK)
        .setValue(ParameterValue.newBuilder().addAllData(values))
        .build()
    for (subscriber in subscribers) {
      if (subscriber.isCancelled) {
        subscribers.remove(subscriber)
        continue
      }
      runCatching { synchronized(subscriber) { subscriber.onNext(update) } }
        .onFailure { subscribers.remove(subscriber) }
    }
  }

  private fun broadcastPhysicalSensor(sensorName: String, values: List<Float>) {
    for ((target, _) in physicalSubscribers) {
      if (physicalSensorNameFor(target) == sensorName) {
        broadcastPhysicalModel(target, values)
      }
    }
  }

  private fun broadcastClipboard(text: String) {
    val clip = ClipData.newBuilder().setText(text).build()
    for (subscriber in clipboardSubscribers) {
      if (subscriber.isCancelled) {
        clipboardSubscribers.remove(subscriber)
        continue
      }
      runCatching { synchronized(subscriber) { subscriber.onNext(clip) } }
        .onFailure { clipboardSubscribers.remove(subscriber) }
    }
  }

  private inner class Auth : ServerInterceptor {
    override fun <ReqT, RespT> interceptCall(
      call: ServerCall<ReqT, RespT>,
      headers: Metadata,
      next: ServerCallHandler<ReqT, RespT>,
    ): ServerCall.Listener<ReqT> {
      val value = headers.get(AUTHORIZATION)
      val expected = "Bearer $token".toByteArray(Charsets.UTF_8)
      if (
        value == null ||
          !java.security.MessageDigest.isEqual(value.toByteArray(Charsets.UTF_8), expected)
      ) {
        call.close(Status.UNAUTHENTICATED.withDescription("bad or missing token"), Metadata())
        return object : ServerCall.Listener<ReqT>() {}
      }
      return next.startCall(call, headers)
    }
  }

  private inner class UiController : UiControllerGrpc.UiControllerImplBase() {

    override fun showExtendedControls(
      request: PaneEntry,
      response: StreamObserver<ExtendedControlsStatus>,
    ) =
      answer(response) {
        val changed = !extendedControlsVisible
        extendedControlsVisible = true
        ExtendedControlsStatus.newBuilder().setVisibilityChanged(changed).build()
      }

    override fun closeExtendedControls(
      request: Empty,
      response: StreamObserver<ExtendedControlsStatus>,
    ) =
      answer(response) {
        val changed = extendedControlsVisible
        extendedControlsVisible = false
        ExtendedControlsStatus.newBuilder().setVisibilityChanged(changed).build()
      }

    override fun setUiTheme(request: ThemingStyle, response: StreamObserver<Empty>) =
      answer(response) {
        uiTheme = request.style
        Empty.getDefaultInstance()
      }

    override fun getUserConfig(request: Empty, response: StreamObserver<UserConfig>) =
      answer(response) {
        UserConfig.newBuilder()
          .addEntries(UserConfigEntry.newBuilder().setKey("window.x").setValue("100"))
          .addEntries(UserConfigEntry.newBuilder().setKey("window.y").setValue("100"))
          .addEntries(UserConfigEntry.newBuilder().setKey("ui.theme").setValue(uiTheme.name))
          .build()
      }
  }

  private inner class Controller : EmulatorControllerGrpc.EmulatorControllerImplBase() {

    @Volatile private var mouseDown = false
    private val touchLock = Any()
    private val activeTouches = LinkedHashMap<Int, Pair<Int, Int>>()
    private var activeTouchDisplay = 0
    @Volatile private var touchpadDown = false
    @Volatile private var penDown = false
    private val keyDownAtMs = ConcurrentHashMap<String, Long>()

    override fun getStatus(request: Empty, response: StreamObserver<EmulatorStatus>) =
      answer(response) {
        val config = device.config
        val hardware = AvdFiles.hardware(config)
        val guestConfig =
          linkedMapOf<String, String>().apply {
            putAll(device.properties())
            put("multidisplay", "available")
            put("androidVersion", config.sdk.toString())
          }
        EmulatorStatus.newBuilder()
          .setVersion(VERSION)
          .setUptime(System.currentTimeMillis() - device.bootTimeMs)
          .setBooted(device.booted)
          .setHeartbeat(System.currentTimeMillis() - device.bootTimeMs)
          .setVmConfig(
            VmConfiguration.newBuilder()
              .setHypervisorTypeValue(VmConfiguration.VmHypervisorType.NONE_VALUE)
              .setNumberOfCpuCores(Runtime.getRuntime().availableProcessors())
              .setRamSizeBytes(Runtime.getRuntime().maxMemory()),
          )
          .setHardwareConfig(
            EntryList.newBuilder()
              .addAllEntry(
                hardware.map { (k, v) -> Entry.newBuilder().setKey(k).setValue(v).build() },
              ),
          )
          .putAllPlatformConfig(hardware.toMap())
          .putAllGuestConfig(guestConfig)
          .build()
      }

    override fun getVmState(request: Empty, response: StreamObserver<VmRunState>) =
      answer(response) {
        VmRunState.newBuilder()
          .setState(if (device.booted) VmRunState.RunState.RUNNING else VmRunState.RunState.START)
          .build()
      }

    override fun setVmState(request: VmRunState, response: StreamObserver<Empty>) =
      answer(response) {
        when (request.state) {
          VmRunState.RunState.SHUTDOWN,
          VmRunState.RunState.TERMINATE -> Thread { device.stop() }.start()
          VmRunState.RunState.RESET,
          VmRunState.RunState.RESTART -> Thread { device.reboot() }.start()
          else -> Unit
        }
        Empty.getDefaultInstance()
      }

    override fun getDisplayConfigurations(
      request: Empty,
      response: StreamObserver<DisplayConfigurations>,
    ) = answer(response) { readDisplayConfigurations() }

    override fun setDisplayConfigurations(
      request: DisplayConfigurations,
      response: StreamObserver<DisplayConfigurations>,
    ) =
      answer(response) {
        val existing =
          readDisplayConfigurations()
            .displaysList
            .filter { it.display != 0 }
            .associateBy { it.display }
        val requested = request.displaysList.filter { it.display != 0 }.associateBy { it.display }
        for (id in existing.keys - requested.keys) {
          val simId = device.displayIds.toSimulatorId(id)
          device
            .simulator()
            .request(
              "displays",
              "action" to JsonPrimitive("remove"),
              "display" to JsonPrimitive(simId),
            )
          device.displayIds.unbindClient(id)
        }
        for ((id, cfg) in requested) {
          val dpi = if (cfg.dpi > 0) cfg.dpi else 160
          val widthDp = maxOf(1, cfg.width * 160 / dpi)
          val heightDp = maxOf(1, cfg.height * 160 / dpi)
          if (id in existing) {
            val simId = device.displayIds.toSimulatorId(id)
            device
              .simulator()
              .request(
                "displays",
                "action" to JsonPrimitive("change"),
                "display" to JsonPrimitive(simId),
                "widthDp" to JsonPrimitive(widthDp),
                "heightDp" to JsonPrimitive(heightDp),
                "density" to JsonPrimitive(dpi),
              )
          } else {
            val added =
              device
                .simulator()
                .request(
                  "displays",
                  "action" to JsonPrimitive("add"),
                  "widthDp" to JsonPrimitive(widthDp),
                  "heightDp" to JsonPrimitive(heightDp),
                  "density" to JsonPrimitive(dpi),
                )
            val simId = added["id"]?.jsonPrimitive?.intOrNull
            if (simId != null && simId != 0) {
              device.displayIds.bind(id, simId)
            }
          }
        }
        val updated = readDisplayConfigurations()
        broadcastNotification(
          Notification.newBuilder()
            .setDisplayConfigurationsChangedNotification(
              DisplayConfigurationsChangedNotification.newBuilder()
                .setDisplayConfigurations(updated),
            )
            .build(),
        )
        updated
      }

    override fun getDisplayMode(request: Empty, response: StreamObserver<DisplayMode>) =
      answer(response) {
        val now = runCatching {
          device.simulator(timeoutMs = 2_000).request("display", "settleMs" to JsonPrimitive(0))
        }
          .getOrNull()
        val preset = now?.get("preset")?.jsonPrimitive?.contentOrNull?.lowercase()
        val mode =
          when (preset) {
            "phone" -> DisplayModeValue.PHONE
            "foldable",
            "foldable-folded" -> DisplayModeValue.FOLDABLE
            "tablet" -> DisplayModeValue.TABLET
            "desktop" -> DisplayModeValue.DESKTOP
            else -> currentDisplayMode
          }
        currentDisplayMode = mode
        DisplayMode.newBuilder().setValue(mode).build()
      }

    override fun setDisplayMode(request: DisplayMode, response: StreamObserver<Empty>) =
      answer(response) {
        val preset =
          when (request.value) {
            DisplayModeValue.PHONE -> "phone"
            DisplayModeValue.FOLDABLE -> "foldable"
            DisplayModeValue.TABLET -> "tablet"
            DisplayModeValue.DESKTOP -> "desktop"
            else -> throw IllegalArgumentException("unsupported display mode ${request.value}")
          }
        device.simulator().request("device", "value" to JsonPrimitive(preset))
        currentDisplayMode = request.value
        if (request.value == DisplayModeValue.FOLDABLE) {
          currentPosture = Posture.PostureValue.POSTURE_OPENED
        }
        val updated = readDisplayConfigurations()
        broadcastNotification(
          Notification.newBuilder()
            .setDisplayConfigurationsChangedNotification(
              DisplayConfigurationsChangedNotification.newBuilder()
                .setDisplayConfigurations(updated),
            )
            .build(),
        )
        Empty.getDefaultInstance()
      }

    override fun setPosture(request: Posture, response: StreamObserver<Empty>) =
      answer(response) {
        applyPosture(request.value)
        Empty.getDefaultInstance()
      }

    override fun getScreenshot(request: ImageFormat, response: StreamObserver<Image>) =
      answer(response) { frame(request, 0)?.image ?: throw IllegalStateException("no frame") }

    override fun streamScreenshot(request: ImageFormat, response: StreamObserver<Image>) {
      val observer = response as ServerCallStreamObserver<Image>
      Thread(
          {
            var seq = 0
            var last: ByteArray? = null
            try {
              while (!observer.isCancelled && !device.exit.isDone) {
                val frame = frame(request, seq, skipIfEqual = last)
                if (frame != null) {
                  last = frame.png
                  observer.onNext(frame.image)
                  seq++
                }
                Thread.sleep(FRAME_INTERVAL_MS)
              }
              if (!observer.isCancelled) observer.onCompleted()
            } catch (e: Exception) {
              if (!observer.isCancelled)
                observer.onError(Status.INTERNAL.withDescription(e.message).asException())
            }
          },
          "grpc-screenshots",
        )
        .apply {
          isDaemon = true
          start()
        }
    }

    override fun sendTouch(request: TouchEvent, response: StreamObserver<Empty>) =
      answer(response) {
        touch(request)
        Empty.getDefaultInstance()
      }

    override fun sendMouse(request: MouseEvent, response: StreamObserver<Empty>) =
      answer(response) {
        mouse(request)
        Empty.getDefaultInstance()
      }

    override fun sendKey(request: KeyboardEvent, response: StreamObserver<Empty>) =
      answer(response) {
        key(request)
        Empty.getDefaultInstance()
      }

    override fun streamInputEvent(response: StreamObserver<Empty>): StreamObserver<InputEvent> =
      object : StreamObserver<InputEvent> {
        override fun onNext(value: InputEvent) {
          runCatching {
            when {
              value.hasTouchpadEvent() -> touchpad(value.touchpadEvent)
              value.hasTouchEvent() -> touch(value.touchEvent)
              value.hasMouseEvent() -> mouse(value.mouseEvent)
              value.hasKeyEvent() -> key(value.keyEvent)
              value.hasWheelEvent() -> wheel(value.wheelEvent)
              value.hasPenEvent() -> pen(value.penEvent)
              value.hasAndroidEvent() -> androidEvent(value.androidEvent)
              value.hasXrHandEvent() -> mouse(value.xrHandEvent)
              value.hasXrEyeEvent() -> mouse(value.xrEyeEvent)
              value.hasXrCommand() -> xrCommand(value.xrCommand)
              value.hasXrHeadRotationEvent() -> xrHeadRotation(value.xrHeadRotationEvent)
              value.hasXrHeadMovementEvent() -> xrHeadMovement(value.xrHeadMovementEvent)
              value.hasXrHeadAngularVelocityEvent() ->
                xrHeadAngularVelocity(value.xrHeadAngularVelocityEvent)
              value.hasXrHeadVelocityEvent() -> xrHeadVelocity(value.xrHeadVelocityEvent)
            }
          }
            .onFailure { device.log("gRPC input: ${it.message}") }
        }

        override fun onError(t: Throwable) = Unit

        override fun onCompleted() {
          response.onNext(Empty.getDefaultInstance())
          response.onCompleted()
        }
      }

    override fun injectWheel(response: StreamObserver<Empty>): StreamObserver<WheelEvent> =
      object : StreamObserver<WheelEvent> {
        override fun onNext(value: WheelEvent) {
          runCatching { wheel(value) }
        }

        override fun onError(t: Throwable) = Unit

        override fun onCompleted() {
          response.onNext(Empty.getDefaultInstance())
          response.onCompleted()
        }
      }

    override fun getBattery(request: Empty, response: StreamObserver<BatteryState>) =
      answer(response) {
        val b = device.simulator().request("battery", "settleMs" to JsonPrimitive(0))
        val level = b["level"]?.jsonPrimitive?.intOrNull ?: 100
        val present = b["present"]?.jsonPrimitive?.booleanOrNull ?: true
        val charger =
          when (b["plugged"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "ac" -> BatteryState.BatteryCharger.AC
            "usb" -> BatteryState.BatteryCharger.USB
            "wireless" -> BatteryState.BatteryCharger.WIRELESS
            else -> BatteryState.BatteryCharger.NONE
          }
        val status =
          when (b["status"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "charging" -> BatteryState.BatteryStatus.CHARGING
            "discharging" -> BatteryState.BatteryStatus.DISCHARGING
            "not-charging" -> BatteryState.BatteryStatus.NOT_CHARGING
            "full" -> BatteryState.BatteryStatus.FULL
            else -> BatteryState.BatteryStatus.UNKNOWN
          }
        val health =
          when (b["health"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "overheat",
            "overheated" -> BatteryState.BatteryHealth.OVERHEATED
            "dead" -> BatteryState.BatteryHealth.DEAD
            "overvoltage" -> BatteryState.BatteryHealth.OVERVOLTAGE
            "failure",
            "failed" -> BatteryState.BatteryHealth.FAILED
            else -> BatteryState.BatteryHealth.GOOD
          }
        BatteryState.newBuilder()
          .setHasBattery(true)
          .setIsPresent(present)
          .setChargeLevel(level)
          .setCharger(charger)
          .setStatus(status)
          .setHealth(health)
          .build()
      }

    override fun setBattery(request: BatteryState, response: StreamObserver<Empty>) =
      answer(response) {
        val charger =
          when (request.charger) {
            BatteryState.BatteryCharger.AC -> "ac"
            BatteryState.BatteryCharger.USB -> "usb"
            BatteryState.BatteryCharger.WIRELESS -> "wireless"
            else -> "none"
          }
        val health =
          when (request.health) {
            BatteryState.BatteryHealth.FAILED -> "failure"
            BatteryState.BatteryHealth.DEAD -> "dead"
            BatteryState.BatteryHealth.OVERVOLTAGE -> "overvoltage"
            BatteryState.BatteryHealth.OVERHEATED -> "overheat"
            else -> "good"
          }
        val args =
          mutableListOf<Pair<String, JsonPrimitive>>(
            "level" to JsonPrimitive(request.chargeLevel),
            "plugged" to JsonPrimitive(charger),
            "health" to JsonPrimitive(health),
            "present" to JsonPrimitive(request.isPresent),
          )
        when (request.status) {
          BatteryState.BatteryStatus.CHARGING -> args += "status" to JsonPrimitive("charging")
          BatteryState.BatteryStatus.DISCHARGING -> args += "status" to JsonPrimitive("discharging")
          BatteryState.BatteryStatus.NOT_CHARGING ->
            args += "status" to JsonPrimitive("not-charging")
          BatteryState.BatteryStatus.FULL -> args += "status" to JsonPrimitive("full")
          else -> Unit
        }
        device.simulator().request("battery", *args.toTypedArray())
        Empty.getDefaultInstance()
      }

    override fun getGps(request: Empty, response: StreamObserver<GpsState>) =
      answer(response) {
        val loc =
          device
            .simulator()
            .request("location", "op" to JsonPrimitive("get"), "settleMs" to JsonPrimitive(0))
        GpsState.newBuilder()
          .setPassiveUpdate(true)
          .setLatitude(loc["lat"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
          .setLongitude(loc["lng"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
          .setAltitude(loc["altitude"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
          .setSpeed(loc["speed"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
          .setBearing(loc["bearing"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
          .setSatellites(8)
          .build()
      }

    override fun setGps(request: GpsState, response: StreamObserver<Empty>) =
      answer(response) {
        device
          .simulator()
          .request(
            "location",
            "lat" to JsonPrimitive(request.latitude),
            "lng" to JsonPrimitive(request.longitude),
            "altitude" to JsonPrimitive(request.altitude),
            "speed" to JsonPrimitive(request.speed),
            "bearing" to JsonPrimitive(request.bearing),
          )
        Empty.getDefaultInstance()
      }

    override fun getClipboard(request: Empty, response: StreamObserver<ClipData>) =
      answer(response) { ClipData.newBuilder().setText(readClipboardText()).build() }

    override fun setClipboard(request: ClipData, response: StreamObserver<Empty>) =
      answer(response) {
        device.simulator().request("clipboard", "text" to JsonPrimitive(request.text))
        broadcastClipboard(request.text)
        Empty.getDefaultInstance()
      }

    override fun streamClipboard(request: Empty, response: StreamObserver<ClipData>) {
      val observer = response as ServerCallStreamObserver<ClipData>
      clipboardSubscribers += observer
      Thread(
          {
            try {
              val initial = runCatching { readClipboardText() }.getOrDefault("")
              if (!observer.isCancelled) {
                synchronized(observer) {
                  observer.onNext(ClipData.newBuilder().setText(initial).build())
                }
              }
              while (!observer.isCancelled && !device.exit.isDone) Thread.sleep(500)
              if (!observer.isCancelled) observer.onCompleted()
            } catch (_: Exception) {
              // Stream ended.
            } finally {
              clipboardSubscribers.remove(observer)
            }
          },
          "grpc-clipboard",
        )
        .apply {
          isDaemon = true
          start()
        }
    }

    override fun sendSms(request: SmsMessage, response: StreamObserver<PhoneResponse>) =
      answer(response) {
        try {
          device
            .simulator()
            .request(
              "sms",
              "from" to JsonPrimitive(request.srcAddress),
              "body" to JsonPrimitive(request.text),
            )
          PhoneResponse.newBuilder().setResponse(PhoneResponse.Response.OK).build()
        } catch (_: Exception) {
          PhoneResponse.newBuilder().setResponse(PhoneResponse.Response.ActionFailed).build()
        }
      }

    override fun sendFingerprint(request: Fingerprint, response: StreamObserver<Empty>) =
      answer(response) {
        if (request.isTouching) {
          val answer = if (request.touchId > 0) "succeed" else "fail"
          try {
            device.simulator().request("biometric", "answer" to JsonPrimitive(answer))
          } catch (e: SimulatorLink.SimulatorError) {
            if (e.message?.contains("no biometric prompt is waiting") != true) throw e
          }
        }
        Empty.getDefaultInstance()
      }

    override fun sendPhone(request: PhoneCall, response: StreamObserver<PhoneResponse>) =
      answer(response) {
        val outcome =
          when (request.operation) {
            PhoneCall.Operation.InitCall -> device.phoneCalls.initCall(request.number)
            PhoneCall.Operation.AcceptCall -> device.phoneCalls.accept(request.number)
            PhoneCall.Operation.PlaceCallOnHold -> device.phoneCalls.hold(request.number)
            PhoneCall.Operation.TakeCallOffHold -> device.phoneCalls.resume(request.number)
            PhoneCall.Operation.RejectCallExplicit,
            PhoneCall.Operation.RejectCallBusy,
            PhoneCall.Operation.DisconnectCall -> device.phoneCalls.cancel(request.number)
            else -> null
          }
        val code =
          when (outcome) {
            null -> PhoneResponse.Response.BadOperation
            PhoneCalls.Outcome.OK -> PhoneResponse.Response.OK
            PhoneCalls.Outcome.BAD_NUMBER -> PhoneResponse.Response.BadNumber
            PhoneCalls.Outcome.INVALID_ACTION -> PhoneResponse.Response.InvalidAction
          }
        PhoneResponse.newBuilder().setResponse(code).build()
      }

    override fun setPhoneNumber(request: PhoneNumber, response: StreamObserver<PhoneResponse>) =
      answer(response) {
        val code =
          when (device.phoneCalls.setPhoneNumber(request.number)) {
            PhoneCalls.Outcome.OK -> PhoneResponse.Response.OK
            PhoneCalls.Outcome.BAD_NUMBER -> PhoneResponse.Response.BadNumber
            PhoneCalls.Outcome.INVALID_ACTION -> PhoneResponse.Response.InvalidAction
          }
        PhoneResponse.newBuilder().setResponse(code).build()
      }

    override fun getXrOptions(request: Empty, response: StreamObserver<XrOptions>) =
      answer(response) {
        val simPassthrough = runCatching {
          val reply = device.simulator().request("xr", "settleMs" to JsonPrimitive(0))
          reply["passthroughOpacity"]?.jsonPrimitive?.doubleOrNull?.toFloat()
        }
          .getOrNull()
        synchronized(xrLock) {
          if (simPassthrough != null) {
            xrPassthroughCoefficient = simPassthrough.coerceIn(0f, 1f)
          }
          XrOptions.newBuilder()
            .setEnvironment(xrEnvironment)
            .setPassthroughCoefficient(xrPassthroughCoefficient)
            .setDimmingValue(xrDimmingValue)
            .build()
        }
      }

    override fun setXrOptions(request: XrOptions, response: StreamObserver<Empty>) =
      answer(response) {
        val updated =
          synchronized(xrLock) {
            if (request.environment != XrOptions.Environment.UNRECOGNIZED) {
              xrEnvironment = request.environment
            }
            xrPassthroughCoefficient = request.passthroughCoefficient.coerceIn(0f, 1f)
            xrDimmingValue = request.dimmingValue.coerceIn(0f, 1f)
            XrOptions.newBuilder()
              .setEnvironment(xrEnvironment)
              .setPassthroughCoefficient(xrPassthroughCoefficient)
              .setDimmingValue(xrDimmingValue)
              .build()
          }
        runCatching {
          device
            .simulator()
            .request(
              "xr",
              "passthroughOpacity" to JsonPrimitive(updated.passthroughCoefficient.toDouble()),
            )
        }
        broadcastNotification(Notification.newBuilder().setXrOptions(updated).build())
        Empty.getDefaultInstance()
      }

    override fun getEnvironment(request: Empty, response: StreamObserver<Environment>) =
      answer(response) { Environment.newBuilder().putAllEnvironment(device.environment).build() }

    override fun setEnvironment(request: Environment, response: StreamObserver<Empty>) =
      answer(response) {
        device.environment.putAll(request.environmentMap)
        Empty.getDefaultInstance()
      }

    override fun getHostCameras(request: Empty, response: StreamObserver<CameraList>) =
      answer(response) {
        CameraList.newBuilder()
          .addCameras(Camera.newBuilder().setId("0").setDisplayName("Virtual Scene (Back)"))
          .addCameras(Camera.newBuilder().setId("1").setDisplayName("Virtual Scene (Front)"))
          .build()
      }

    override fun rotateVirtualSceneCamera(
      request: RotationRadian,
      response: StreamObserver<Empty>,
    ) =
      answer(response) {
        if (
          device.config.formFactor != ApkFormFactor.XR &&
            device.config.formFactor != ApkFormFactor.QUEST
        ) {
          throw UnsupportedOperationException(
            "virtual scene camera rotation is only supported on XR form factors",
          )
        }
        xrHeadRotation(request)
        Empty.getDefaultInstance()
      }

    override fun setVirtualSceneCameraVelocity(
      request: Velocity,
      response: StreamObserver<Empty>,
    ) =
      answer(response) {
        if (
          device.config.formFactor != ApkFormFactor.XR &&
            device.config.formFactor != ApkFormFactor.QUEST
        ) {
          throw UnsupportedOperationException(
            "virtual scene camera velocity is only supported on XR form factors",
          )
        }
        xrHeadVelocity(request)
        Empty.getDefaultInstance()
      }

    private fun syncXrHeadPoseLocked(sim: SimulatorLink) {
      if (xrPoseSyncedLink === sim) return
      val reply = runCatching { sim.request("xr", "settleMs" to JsonPrimitive(0)) }.getOrNull()
      val head = reply?.get("head") as? JsonObject
      xrHeadX = head?.get("x")?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
      xrHeadY = head?.get("y")?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
      xrHeadZ = head?.get("z")?.jsonPrimitive?.doubleOrNull?.toFloat() ?: DEFAULT_XR_HEAD_Z
      xrDefaultHeadZ = xrHeadZ
      xrHeadYawDeg = head?.get("yaw")?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
      xrHeadPitchDeg = head?.get("pitch")?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
      xrPoseSyncedLink = sim
    }

    private fun xrCommand(command: XrCommand) {
      if (command.action == XrCommand.Action.RECENTER) {
        val sim = device.simulator()
        val resetZ: Float
        synchronized(xrLock) {
          syncXrHeadPoseLocked(sim)
          xrLinearVelX = 0f
          xrLinearVelY = 0f
          xrLinearVelZ = 0f
          xrAngularVelX = 0f
          xrAngularVelY = 0f
          xrAngularVelZ = 0f
          xrVelocityThread?.interrupt()
          xrVelocityThread = null
          xrHeadYawDeg = 0f
          xrHeadPitchDeg = 0f
          xrHeadX = 0f
          xrHeadY = 0f
          xrHeadZ = xrDefaultHeadZ
          resetZ = xrHeadZ
        }
        val head = buildJsonObject {
          put("x", 0.0)
          put("y", 0.0)
          put("z", resetZ.toDouble())
          put("yaw", 0.0)
          put("pitch", 0.0)
        }
        sim.request("xr", "action" to JsonPrimitive("reset"), "head" to head)
      }
    }

    private fun xrHeadRotation(delta: RotationRadian) {
      val sim = device.simulator()
      val pose =
        synchronized(xrLock) {
          syncXrHeadPoseLocked(sim)
          xrHeadPitchDeg =
            (xrHeadPitchDeg + Math.toDegrees(delta.x.toDouble()).toFloat()).coerceIn(-60f, 60f)
          xrHeadYawDeg =
            (xrHeadYawDeg + Math.toDegrees(delta.y.toDouble()).toFloat()).coerceIn(-180f, 180f)
          floatArrayOf(xrHeadYawDeg, xrHeadPitchDeg, xrHeadX, xrHeadY, xrHeadZ)
        }
      sendXrHeadPose(sim, pose[0], pose[1], pose[2], pose[3], pose[4])
    }

    private fun xrHeadMovement(delta: Translation) {
      val sim = device.simulator()
      val pose =
        synchronized(xrLock) {
          syncXrHeadPoseLocked(sim)
          xrHeadX += delta.deltaX
          xrHeadY += delta.deltaY
          xrHeadZ += delta.deltaZ
          floatArrayOf(xrHeadYawDeg, xrHeadPitchDeg, xrHeadX, xrHeadY, xrHeadZ)
        }
      sendXrHeadPose(sim, pose[0], pose[1], pose[2], pose[3], pose[4])
    }

    private fun xrHeadAngularVelocity(velocity: AngularVelocity) {
      synchronized(xrLock) {
        xrAngularVelX = velocity.omegaX
        xrAngularVelY = velocity.omegaY
        xrAngularVelZ = velocity.omegaZ
        updateXrVelocityLoopLocked()
      }
    }

    private fun xrHeadVelocity(velocity: Velocity) {
      synchronized(xrLock) {
        xrLinearVelX = velocity.x
        xrLinearVelY = velocity.y
        xrLinearVelZ = velocity.z
        updateXrVelocityLoopLocked()
      }
    }

    private fun updateXrVelocityLoopLocked() {
      val active =
        xrLinearVelX != 0f ||
          xrLinearVelY != 0f ||
          xrLinearVelZ != 0f ||
          xrAngularVelX != 0f ||
          xrAngularVelY != 0f ||
          xrAngularVelZ != 0f
      if (!active) {
        xrVelocityThread?.interrupt()
        xrVelocityThread = null
        return
      }
      if (xrVelocityThread?.isAlive == true) return
      val thread =
        Thread(
            {
              var lastNanos = System.nanoTime()
              while (!closed && !device.exit.isDone && !Thread.currentThread().isInterrupted) {
                try {
                  Thread.sleep(XR_VELOCITY_TICK_MS)
                } catch (_: InterruptedException) {
                  break
                }
                val now = System.nanoTime()
                val dt = ((now - lastNanos) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.25f)
                lastNanos = now
                val sim = runCatching { device.simulator(timeoutMs = 1_000) }.getOrNull() ?: break
                val pose =
                  synchronized(xrLock) {
                    val running =
                      xrLinearVelX != 0f ||
                        xrLinearVelY != 0f ||
                        xrLinearVelZ != 0f ||
                        xrAngularVelX != 0f ||
                        xrAngularVelY != 0f ||
                        xrAngularVelZ != 0f
                    if (!running) {
                      if (xrVelocityThread === Thread.currentThread()) xrVelocityThread = null
                      return@Thread
                    }
                    syncXrHeadPoseLocked(sim)
                    xrHeadX += xrLinearVelX * dt
                    xrHeadY += xrLinearVelY * dt
                    xrHeadZ += xrLinearVelZ * dt
                    xrHeadPitchDeg =
                      (xrHeadPitchDeg + Math.toDegrees((xrAngularVelX * dt).toDouble()).toFloat())
                        .coerceIn(-60f, 60f)
                    xrHeadYawDeg =
                      (xrHeadYawDeg + Math.toDegrees((xrAngularVelY * dt).toDouble()).toFloat())
                        .coerceIn(-180f, 180f)
                    floatArrayOf(xrHeadYawDeg, xrHeadPitchDeg, xrHeadX, xrHeadY, xrHeadZ)
                  }
                runCatching { sendXrHeadPose(sim, pose[0], pose[1], pose[2], pose[3], pose[4]) }
              }
            },
            "grpc-xr-velocity",
          )
          .apply {
            isDaemon = true
            start()
          }
      xrVelocityThread = thread
    }

    private fun sendXrHeadPose(
      sim: SimulatorLink,
      yaw: Float,
      pitch: Float,
      x: Float,
      y: Float,
      z: Float,
    ) {
      val head = buildJsonObject {
        put("x", x.toDouble())
        put("y", y.toDouble())
        put("z", z.toDouble())
        put("yaw", yaw.toDouble())
        put("pitch", pitch.toDouble())
      }
      sim.request(
        "xr",
        "yaw" to JsonPrimitive(yaw.toDouble()),
        "pitch" to JsonPrimitive(pitch.toDouble()),
        "head" to head,
      )
    }

    private fun readSensor(target: SensorValue.SensorType): SensorValue {
      val sensorName = sensorNameFor(target)
      if (sensorName == null) {
        return SensorValue.newBuilder()
          .setTarget(target)
          .setStatus(SensorValue.State.UNKNOWN)
          .build()
      }
      val reply =
        device
          .simulator()
          .request("sensor", "name" to JsonPrimitive(sensorName), "settleMs" to JsonPrimitive(0))
      val values =
        (reply["values"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.doubleOrNull?.toFloat() }
          ?: emptyList()
      return SensorValue.newBuilder()
        .setTarget(target)
        .setStatus(SensorValue.State.OK)
        .setValue(ParameterValue.newBuilder().addAllData(values))
        .build()
    }

    override fun getSensor(request: SensorValue, response: StreamObserver<SensorValue>) =
      answer(response) { readSensor(request.target) }

    override fun setSensor(request: SensorValue, response: StreamObserver<Empty>) =
      answer(response) {
        val sensorName =
          sensorNameFor(request.target)
            ?: throw UnsupportedOperationException("sensor ${request.target}")
        val vals = request.value.dataList.map { JsonPrimitive(it.toDouble()) }
        val floats = request.value.dataList.toList()
        synchronized(streamStateLock) {
          device
            .simulator()
            .request("sensor", "name" to JsonPrimitive(sensorName), "values" to JsonArray(vals))
          broadcastSensor(sensorName, floats)
          broadcastPhysicalSensor(sensorName, floats)
        }
        Empty.getDefaultInstance()
      }

    override fun streamSensor(request: SensorValue, response: StreamObserver<SensorValue>) {
      val observer = response as ServerCallStreamObserver<SensorValue>
      val target = request.target
      if (sensorNameFor(target) == null) {
        observer.onNext(
          SensorValue.newBuilder().setTarget(target).setStatus(SensorValue.State.UNKNOWN).build(),
        )
        observer.onCompleted()
        return
      }
      val done = CountDownLatch(1)
      observer.setOnCancelHandler { done.countDown() }
      val set = sensorSubscribers.computeIfAbsent(target) { CopyOnWriteArraySet() }
      Thread(
          {
            try {
              synchronized(streamStateLock) {
                if (!observer.isCancelled) {
                  val initial = readSensor(target)
                  if (!observer.isCancelled) {
                    synchronized(observer) { observer.onNext(initial) }
                    set += observer
                  }
                }
              }
              while (!observer.isCancelled && !device.exit.isDone) {
                done.await(250, java.util.concurrent.TimeUnit.MILLISECONDS)
              }
              if (!observer.isCancelled) {
                synchronized(observer) { observer.onCompleted() }
              }
            } catch (_: Exception) {
              // Stream ended or simulator stopped.
            } finally {
              set.remove(observer)
            }
          },
          "grpc-sensor-${target.name}",
        )
        .apply {
          isDaemon = true
          start()
        }
    }

    private fun readPhysicalModel(target: PhysicalModelValue.PhysicalType): PhysicalModelValue {
      val values: List<Float> =
        when (target) {
          PhysicalModelValue.PhysicalType.POSTURE -> {
            val info = device.simulator().request("display", "settleMs" to JsonPrimitive(0))
            val hinge = info["hinge"] as? JsonObject
            val fold = info["fold"] as? JsonObject
            val p =
              hinge?.get("posture")?.jsonPrimitive?.contentOrNull
                ?: fold?.get("posture")?.jsonPrimitive?.contentOrNull
            val pv = p?.let { postureValueOf(it) } ?: currentPosture
            currentPosture = pv
            listOf(pv.number.toFloat())
          }
          PhysicalModelValue.PhysicalType.HINGE_ANGLE0,
          PhysicalModelValue.PhysicalType.HINGE_ANGLE1,
          PhysicalModelValue.PhysicalType.HINGE_ANGLE2 -> {
            val info = device.simulator().request("display", "settleMs" to JsonPrimitive(0))
            val hinge = info["hinge"] as? JsonObject
            val fold = info["fold"] as? JsonObject
            val angle =
              hinge?.get("angle")?.jsonPrimitive?.doubleOrNull?.toFloat()
                ?: fold?.get("hingeAngle")?.jsonPrimitive?.doubleOrNull?.toFloat()
                ?: 180f
            listOf(angle)
          }
          PhysicalModelValue.PhysicalType.ROTATION -> {
            val info = device.simulator().request("display", "settleMs" to JsonPrimitive(0))
            val rot = info["rotation"]?.jsonPrimitive?.intOrNull ?: 0
            val z = if (rot == 270) -90f else rot.toFloat()
            listOf(0f, 0f, z)
          }
          else -> {
            val sensorName = physicalSensorNameFor(target)
            if (sensorName != null) {
              val reply =
                device
                  .simulator()
                  .request(
                    "sensor",
                    "name" to JsonPrimitive(sensorName),
                    "settleMs" to JsonPrimitive(0),
                  )
              (reply["values"] as? JsonArray)?.mapNotNull {
                it.jsonPrimitive.doubleOrNull?.toFloat()
              } ?: listOf(0f)
            } else {
              physicalOverrides[target] ?: listOf(0f, 0f, 0f)
            }
          }
        }
      return PhysicalModelValue.newBuilder()
        .setTarget(target)
        .setStatus(PhysicalModelValue.State.OK)
        .setValue(ParameterValue.newBuilder().addAllData(values))
        .build()
    }

    override fun getPhysicalModel(
      request: PhysicalModelValue,
      response: StreamObserver<PhysicalModelValue>,
    ) = answer(response) { readPhysicalModel(request.target) }

    override fun setPhysicalModel(request: PhysicalModelValue, response: StreamObserver<Empty>) =
      answer(response) {
        val data = request.value.dataList
        val value = data.firstOrNull() ?: 0f
        synchronized(streamStateLock) {
          when (request.target) {
            PhysicalModelValue.PhysicalType.POSTURE -> {
              val postureVal =
                Posture.PostureValue.forNumber(Math.round(value))
                  ?: Posture.PostureValue.POSTURE_OPENED
              applyPosture(postureVal)
            }
            PhysicalModelValue.PhysicalType.HINGE_ANGLE0,
            PhysicalModelValue.PhysicalType.HINGE_ANGLE1,
            PhysicalModelValue.PhysicalType.HINGE_ANGLE2 -> {
              device
                .simulator()
                .request(
                  "fold",
                  "angle" to JsonPrimitive(value.toDouble()),
                  "durationMs" to JsonPrimitive(0),
                )
              val derived =
                when {
                  value < 30f -> Posture.PostureValue.POSTURE_CLOSED
                  value < 150f -> Posture.PostureValue.POSTURE_HALF_OPENED
                  else -> Posture.PostureValue.POSTURE_OPENED
                }
              currentPosture = derived
              broadcastNotification(
                Notification.newBuilder()
                  .setPosture(Posture.newBuilder().setValue(derived))
                  .build(),
              )
              broadcastHingeAngle(value)
              broadcastPhysicalModel(
                PhysicalModelValue.PhysicalType.POSTURE,
                listOf(derived.number.toFloat()),
              )
            }
            PhysicalModelValue.PhysicalType.HEART_RATE -> {
              device
                .simulator()
                .request(
                  "sensor",
                  "name" to JsonPrimitive("heart-rate"),
                  "values" to JsonArray(listOf(JsonPrimitive(value.toDouble()))),
                )
              runCatching {
                device.simulator().request("health", "heartRate" to JsonPrimitive(value.toDouble()))
              }
              val floats = listOf(value)
              broadcastSensor("heart-rate", floats)
              broadcastPhysicalModel(PhysicalModelValue.PhysicalType.HEART_RATE, floats)
            }
            PhysicalModelValue.PhysicalType.WRIST_TILT -> {
              if (data.isEmpty() || value != 0f) {
                val reply = device.simulator().request("tilt")
                maybeNotifyDisplayPower(reply)
              }
              broadcastPhysicalModel(PhysicalModelValue.PhysicalType.WRIST_TILT, data.toList())
            }
            // Studio's Rotate Left / Right: the device turned about z, in degrees counterclockwise,
            // which is the display's `Surface.ROTATION_*` in quarter turns.
            PhysicalModelValue.PhysicalType.ROTATION -> {
              val z = data.getOrNull(2) ?: 0f
              val quarters = Math.floorMod(Math.round(z / 90f), 4)
              device.simulator().request("rotate", "value" to JsonPrimitive(quarters * 90))
              val normalizedZ = if (quarters == 3) -90f else (quarters * 90).toFloat()
              broadcastPhysicalModel(
                PhysicalModelValue.PhysicalType.ROTATION,
                listOf(0f, 0f, normalizedZ),
              )
            }
            else -> {
              val sensorName = physicalSensorNameFor(request.target)
              if (sensorName != null) {
                device
                  .simulator()
                  .request(
                    "sensor",
                    "name" to JsonPrimitive(sensorName),
                    "values" to JsonArray(data.map { JsonPrimitive(it.toDouble()) }),
                  )
                val floats = data.toList()
                broadcastSensor(sensorName, floats)
                broadcastPhysicalModel(request.target, floats)
              } else {
                val floats = data.toList()
                physicalOverrides[request.target] = floats
                broadcastPhysicalModel(request.target, floats)
              }
            }
          }
        }
        Empty.getDefaultInstance()
      }

    override fun streamPhysicalModel(
      request: PhysicalModelValue,
      response: StreamObserver<PhysicalModelValue>,
    ) {
      val observer = response as ServerCallStreamObserver<PhysicalModelValue>
      val target = request.target
      val done = CountDownLatch(1)
      observer.setOnCancelHandler { done.countDown() }
      val set = physicalSubscribers.computeIfAbsent(target) { CopyOnWriteArraySet() }
      Thread(
          {
            try {
              synchronized(streamStateLock) {
                if (!observer.isCancelled) {
                  val initial = readPhysicalModel(target)
                  if (!observer.isCancelled) {
                    synchronized(observer) { observer.onNext(initial) }
                    set += observer
                  }
                }
              }
              while (!observer.isCancelled && !device.exit.isDone) {
                done.await(250, java.util.concurrent.TimeUnit.MILLISECONDS)
              }
              if (!observer.isCancelled) {
                synchronized(observer) { observer.onCompleted() }
              }
            } catch (_: Exception) {
              // Stream ended or simulator stopped.
            } finally {
              set.remove(observer)
            }
          },
          "grpc-physical-${target.name}",
        )
        .apply {
          isDaemon = true
          start()
        }
    }

    override fun getBrightness(
      request: BrightnessValue,
      response: StreamObserver<BrightnessValue>,
    ) =
      answer(response) {
        val value =
          if (request.target == BrightnessValue.LightType.LCD) {
            val reply =
              device
                .simulator()
                .request(
                  "settings",
                  "op" to JsonPrimitive("get"),
                  "namespace" to JsonPrimitive("system"),
                  "key" to JsonPrimitive("screen_brightness"),
                  "settleMs" to JsonPrimitive(0),
                )
            reply["value"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceIn(0, 255) ?: 128
          } else {
            secondaryBrightness[request.target] ?: 0
          }
        BrightnessValue.newBuilder().setTarget(request.target).setValue(value).build()
      }

    override fun setBrightness(request: BrightnessValue, response: StreamObserver<Empty>) =
      answer(response) {
        if (request.value > 255) {
          throw IllegalArgumentException("brightness must be 0..255, not ${request.value}")
        }
        if (request.target == BrightnessValue.LightType.LCD) {
          device
            .simulator()
            .request(
              "settings",
              "op" to JsonPrimitive("put"),
              "namespace" to JsonPrimitive("system"),
              "key" to JsonPrimitive("screen_brightness"),
              "value" to JsonPrimitive(request.value.toString()),
            )
        } else {
          secondaryBrightness[request.target] = request.value
        }
        broadcastNotification(Notification.newBuilder().setBrightness(request).build())
        Empty.getDefaultInstance()
      }

    override fun streamAudio(request: AudioFormat, response: StreamObserver<AudioPacket>) {
      val observer = response as ServerCallStreamObserver<AudioPacket>
      val dstRate =
        request.samplingRate.toInt().takeIf { it > 0 } ?: EmulatorAudio.DEFAULT_OUTPUT_RATE
      val dstChannels = if (request.channels == AudioFormat.Channels.Mono) 1 else 2
      val dstSampleFormat =
        when (request.format) {
          AudioFormat.SampleFormat.AUD_FMT_U8 -> AudioFormat.SampleFormat.AUD_FMT_U8
          else -> AudioFormat.SampleFormat.AUD_FMT_S16
        }
      val packetFormat =
        AudioFormat.newBuilder()
          .setSamplingRate(dstRate.toLong())
          .setChannels(
            if (dstChannels == 1) AudioFormat.Channels.Mono else AudioFormat.Channels.Stereo,
          )
          .setFormat(dstSampleFormat)
          .setMode(request.mode)
          .build()
      Thread(
          {
            try {
              var seq =
                runCatching {
                  device
                    .simulator(timeoutMs = 2_000)
                    .request(
                      "audio",
                      "pull" to JsonPrimitive(true),
                      "sinceSeq" to JsonPrimitive(-1L),
                      "pcm" to JsonPrimitive(false),
                      "settleMs" to JsonPrimitive(0),
                    )["seq"]
                    ?.jsonPrimitive
                    ?.longOrNull
                }
                  .getOrNull() ?: 0L
              while (!observer.isCancelled && !device.exit.isDone) {
                val reply = runCatching {
                  device
                    .simulator(timeoutMs = 2_000)
                    .request(
                      "audio",
                      "pull" to JsonPrimitive(true),
                      "sinceSeq" to JsonPrimitive(seq),
                      "pcm" to JsonPrimitive(true),
                      "settleMs" to JsonPrimitive(0),
                    )
                }
                  .getOrNull()
                if (reply == null) {
                  Thread.sleep(AUDIO_POLL_IDLE_MS)
                  continue
                }
                val nextSeq = reply["seq"]?.jsonPrimitive?.longOrNull
                if (nextSeq != null) seq = nextSeq
                val encoded = reply["pcmBase64"]?.jsonPrimitive?.contentOrNull
                if (!encoded.isNullOrEmpty()) {
                  val rawPcm16 = Base64.getDecoder().decode(encoded)
                  val srcRate =
                    reply["sampleRate"]?.jsonPrimitive?.intOrNull
                      ?: EmulatorAudio.DEFAULT_OUTPUT_RATE
                  val srcChannels = reply["channels"]?.jsonPrimitive?.intOrNull ?: 2
                  val converted =
                    EmulatorAudio.pcm16ToFormat(
                      rawPcm16,
                      srcRate,
                      srcChannels,
                      dstRate,
                      dstChannels,
                      dstSampleFormat,
                    )
                  if (converted.isNotEmpty() && !observer.isCancelled) {
                    val packet =
                      AudioPacket.newBuilder()
                        .setFormat(packetFormat)
                        .setTimestamp(System.nanoTime() / 1_000L)
                        .setAudio(ByteString.copyFrom(converted))
                        .build()
                    synchronized(observer) { observer.onNext(packet) }
                  }
                  Thread.sleep(AUDIO_POLL_ACTIVE_MS)
                } else {
                  Thread.sleep(AUDIO_POLL_IDLE_MS)
                }
              }
              if (!observer.isCancelled) observer.onCompleted()
            } catch (e: Exception) {
              if (!observer.isCancelled) {
                observer.onError(Status.INTERNAL.withDescription(e.message).asException())
              }
            }
          },
          "grpc-audio-out",
        )
        .apply {
          isDaemon = true
          start()
        }
    }

    override fun injectAudio(response: StreamObserver<Empty>): StreamObserver<AudioPacket> {
      val callContext = io.grpc.Context.current()
      val callObserver = response as? ServerCallStreamObserver<Empty>
      val cancelLatch = CountDownLatch(1)
      val cancelListener = io.grpc.Context.CancellationListener { cancelLatch.countDown() }
      callContext.addListener(cancelListener, java.util.concurrent.Executor { it.run() })
      if (callContext.isCancelled) cancelLatch.countDown()
      fun isCancelled(): Boolean = callContext.isCancelled || callObserver?.isCancelled == true

      return object : StreamObserver<AudioPacket> {
        private var injectedAny = false
        private var queuedUntilNanos = 0L

        override fun onNext(value: AudioPacket) {
          if (isCancelled() || device.exit.isDone) return
          val raw = value.audio.toByteArray()
          if (raw.isEmpty()) return
          val fmt = value.format
          val rate =
            fmt.samplingRate.toInt().takeIf { it > 0 }?.coerceIn(8_000, 192_000)
              ?: EmulatorAudio.DEFAULT_INPUT_RATE
          val channels = if (fmt.channels == AudioFormat.Channels.Stereo) 2 else 1
          val pcm16Mono = EmulatorAudio.formatToPcm16Mono(raw, channels, fmt.format)
          if (pcm16Mono.isEmpty()) return
          runCatching {
            val headroom = micRingHeadroomNanos.coerceIn(1_000_000L, MAX_MIC_DRAIN_NANOS)
            val maxChunkFrames =
              maxOf(1, minOf(rate, ((headroom / 2L) * rate.toLong() / 1_000_000_000L).toInt()))
            val maxChunkBytes = maxChunkFrames * 2
            var offset = 0
            while (offset < pcm16Mono.size && !device.exit.isDone && !isCancelled()) {
              val end = minOf(offset + maxChunkBytes, pcm16Mono.size)
              val slice =
                if (offset == 0 && end == pcm16Mono.size) pcm16Mono
                else pcm16Mono.copyOfRange(offset, end)
              offset = end
              val frames = slice.size / 2
              val durationNanos = frames.toLong() * 1_000_000_000L / rate.toLong()
              val nowBefore = System.nanoTime()
              val paceDeadline = maxOf(queuedUntilNanos, nowBefore) + durationNanos - headroom
              if (paceDeadline > nowBefore) {
                drainUntil(paceDeadline, cancelLatch, ::isCancelled)
                if (device.exit.isDone || isCancelled() || Thread.currentThread().isInterrupted) {
                  break
                }
              }
              injectedAny = true
              sendMicrophoneSamples(slice, rate)
              val nowAfter = System.nanoTime()
              queuedUntilNanos =
                (maxOf(queuedUntilNanos, nowAfter) + durationNanos).coerceAtMost(
                  nowAfter + MAX_MIC_DRAIN_NANOS,
                )
            }
          }
            .onFailure { device.log("gRPC injectAudio: ${it.message}") }
        }

        override fun onError(t: Throwable) {
          callContext.removeListener(cancelListener)
          if (injectedAny) endLiveMicrophone()
        }

        override fun onCompleted() {
          callContext.removeListener(cancelListener)
          if (injectedAny) {
            if (!isCancelled()) drainUntil(queuedUntilNanos, cancelLatch, ::isCancelled)
            endLiveMicrophone()
          }
          if (!isCancelled()) {
            response.onNext(Empty.getDefaultInstance())
            response.onCompleted()
          }
        }
      }
    }

    override fun getMicrophoneState(request: Empty, response: StreamObserver<MicrophoneState>) =
      answer(response) {
        MicrophoneState.newBuilder().setRealAudioEnabled(microphoneEnabled).build()
      }

    override fun setMicrophoneState(request: MicrophoneState, response: StreamObserver<Empty>) =
      answer(response) {
        microphoneEnabled = request.realAudioEnabled
        if (request.realAudioEnabled) {
          startHostMicrophone()
        } else {
          stopHostMicrophone(notifySimulator = true)
        }
        broadcastNotification(Notification.newBuilder().setMicrophoneState(request).build())
        Empty.getDefaultInstance()
      }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun getLogcat(request: LogMessage, response: StreamObserver<LogMessage>) =
      answer(response) {
        val since = request.start.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val reply =
          device
            .simulator()
            .request(
              "logcat",
              "op" to JsonPrimitive("dump"),
              "since" to JsonPrimitive(since),
            )
        val next = reply["next"]?.jsonPrimitive?.longOrNull ?: request.start
        val parsed = request.sort == LogMessage.LogType.Parsed
        val builder =
          LogMessage.newBuilder()
            .setStart(request.start)
            .setNext(next)
            .setSort(if (parsed) LogMessage.LogType.Parsed else LogMessage.LogType.Text)
        if (parsed) {
          val entries = reply["entries"] as? JsonArray ?: JsonArray(emptyList())
          for (item in entries) {
            val obj = item as? JsonObject ?: continue
            val levelStr = obj["level"]?.jsonPrimitive?.contentOrNull ?: "I"
            val pid = obj["pid"]?.jsonPrimitive?.intOrNull ?: 0
            builder.addEntries(
              ProtoLogcatEntry.newBuilder()
                .setTimestamp(logcatTimestampMs(obj["time"]?.jsonPrimitive?.contentOrNull))
                .setPid(pid)
                .setTid(pid)
                .setLevel(protoLogLevel(levelStr.firstOrNull() ?: 'I'))
                .setTag(obj["tag"]?.jsonPrimitive?.contentOrNull.orEmpty())
                .setMsg(obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty()),
            )
          }
        } else {
          val lines =
            (reply["lines"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
              ?: (reply["entries"] as? JsonArray)?.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val time = obj["time"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val pid = obj["pid"]?.jsonPrimitive?.intOrNull ?: 0
                val level = obj["level"]?.jsonPrimitive?.contentOrNull ?: "I"
                val tag = obj["tag"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val msg = obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                "$time $pid $level/$tag: $msg"
              }
              ?: emptyList()
          builder.setContents(if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n"))
        }
        builder.build()
      }

    override fun streamLogcat(request: LogMessage, response: StreamObserver<LogMessage>) {
      val observer = response as ServerCallStreamObserver<LogMessage>
      val parsed = request.sort == LogMessage.LogType.Parsed
      val sub = device.followLog { entry ->
        if (observer.isCancelled) return@followLog
        val msg =
          if (parsed) {
            LogMessage.newBuilder()
              .setSort(LogMessage.LogType.Parsed)
              .addEntries(
                ProtoLogcatEntry.newBuilder()
                  .setTimestamp(logcatTimestampMs(entry.time))
                  .setPid(entry.pid)
                  .setTid(entry.pid)
                  .setLevel(protoLogLevel(entry.level))
                  .setTag(entry.tag)
                  .setMsg(entry.message),
              )
              .build()
          } else {
            LogMessage.newBuilder()
              .setSort(LogMessage.LogType.Text)
              .setContents(
                "${entry.time} ${entry.pid} ${entry.level}/${entry.tag}: ${entry.message}\n",
              )
              .build()
          }
        runCatching { synchronized(observer) { observer.onNext(msg) } }
      }
      Thread(
          {
            try {
              while (!observer.isCancelled && !device.exit.isDone) Thread.sleep(250)
              if (!observer.isCancelled) observer.onCompleted()
            } finally {
              sub.close()
            }
          },
          "grpc-logcat",
        )
        .apply {
          isDaemon = true
          start()
        }
    }

    override fun streamNotification(request: Empty, response: StreamObserver<Notification>) {
      val observer = response as ServerCallStreamObserver<Notification>
      notificationSubscribers += observer
      Thread(
          {
            try {
              device.simulator()
              if (!observer.isCancelled) {
                synchronized(observer) {
                  observer.onNext(
                    Notification.newBuilder()
                      .setBooted(
                        BootCompletedNotification.newBuilder()
                          .setTime(
                            ((System.currentTimeMillis() - device.bootTimeMs) / 1000).toInt(),
                          ),
                      )
                      .build(),
                  )
                  if (
                    device.config.isFoldable ||
                      currentPosture != Posture.PostureValue.POSTURE_UNKNOWN
                  ) {
                    observer.onNext(
                      Notification.newBuilder()
                        .setPosture(Posture.newBuilder().setValue(currentPosture))
                        .build(),
                    )
                  }
                  observer.onNext(
                    Notification.newBuilder()
                      .setMicrophoneState(
                        MicrophoneState.newBuilder().setRealAudioEnabled(microphoneEnabled),
                      )
                      .build(),
                  )
                }
              }
              // Held open, as the emulator's is, until the client or the device goes.
              while (!observer.isCancelled && !device.exit.isDone) Thread.sleep(500)
              if (!observer.isCancelled) observer.onCompleted()
            } catch (_: Exception) {
              // Stream ended.
            } finally {
              notificationSubscribers.remove(observer)
            }
          },
          "grpc-notifications",
        )
        .apply {
          isDaemon = true
          start()
        }
    }

    private fun applyPosture(value: Posture.PostureValue) {
      synchronized(streamStateLock) {
        val reply =
          when (value) {
            Posture.PostureValue.POSTURE_CLOSED,
            Posture.PostureValue.POSTURE_FLIPPED,
            Posture.PostureValue.POSTURE_TENT ->
              device
                .simulator()
                .request(
                  "fold",
                  "value" to JsonPrimitive("close"),
                  "durationMs" to JsonPrimitive(0),
                )
            Posture.PostureValue.POSTURE_HALF_OPENED ->
              device
                .simulator()
                .request("fold", "value" to JsonPrimitive("half"), "durationMs" to JsonPrimitive(0))
            Posture.PostureValue.POSTURE_OPENED ->
              device
                .simulator()
                .request("fold", "value" to JsonPrimitive("open"), "durationMs" to JsonPrimitive(0))
            else -> device.simulator().request("posture", "value" to JsonPrimitive("none"))
          }
        currentPosture = value
        broadcastNotification(
          Notification.newBuilder().setPosture(Posture.newBuilder().setValue(value)).build(),
        )
        broadcastPhysicalModel(
          PhysicalModelValue.PhysicalType.POSTURE,
          listOf(value.number.toFloat()),
        )
        val angle =
          reply["angle"]?.jsonPrimitive?.doubleOrNull?.toFloat()
            ?: (reply["hinge"] as? JsonObject)?.get("angle")?.jsonPrimitive?.doubleOrNull?.toFloat()
            ?: defaultHingeAngleFor(value)
        if (angle != null) broadcastHingeAngle(angle)
      }
    }

    private fun touchpad(event: TouchpadEvent) {
      val touch = event.touchesList.firstOrNull() ?: return
      val down = touch.pressure > 0
      val action =
        when {
          down && !touchpadDown -> "down"
          down -> "move"
          touchpadDown -> "up"
          else -> return
        }
      touchpadDown = down
      device
        .simulator()
        .request(
          "touchpad",
          "action" to JsonPrimitive(action),
          "x" to JsonPrimitive(touch.x),
          "y" to JsonPrimitive(touch.y),
        )
    }

    private fun touch(event: TouchEvent) {
      if (event.touchesList.isEmpty()) return
      if (device.config.formFactor == ApkFormFactor.GLIMMER) {
        val touch = event.touchesList.first()
        synchronized(touchLock) {
          val down = touch.pressure > 0
          val wasDown = activeTouches.isNotEmpty()
          val action =
            when {
              down && !wasDown -> "down"
              down -> "move"
              wasDown -> "up"
              else -> return
            }
          if (down) {
            activeTouchDisplay = event.display
            activeTouches[touch.identifier] = touch.x to touch.y
          } else {
            activeTouches.clear()
          }
          pointer(action, touch.x, touch.y, event.display)
        }
        return
      }
      synchronized(touchLock) {
        if (activeTouches.isNotEmpty() && event.display != activeTouchDisplay) {
          sendActiveTouches("cancel", activeTouchDisplay)
          activeTouches.clear()
        }
        val activeUpdates = event.touchesList.filter { it.pressure > 0 }
        val releases = event.touchesList.filter { it.pressure <= 0 }

        var existingUpdated = false
        var existingMoved = false
        val newTouches = mutableListOf<com.android.emulator.control.Touch>()
        for (t in activeUpdates) {
          val prev = activeTouches[t.identifier]
          if (prev != null) {
            existingUpdated = true
            if (prev.first != t.x || prev.second != t.y) {
              existingMoved = true
              activeTouches[t.identifier] = t.x to t.y
            }
          } else {
            newTouches += t
          }
        }

        for (t in newTouches) {
          if (activeTouches.isEmpty()) {
            activeTouchDisplay = event.display
            activeTouches[t.identifier] = t.x to t.y
            sendActiveTouches("down", event.display)
          } else {
            activeTouches[t.identifier] = t.x to t.y
            sendActiveTouches("pointerDown", event.display, pointerIndex = activeTouches.size - 1)
          }
        }

        if (existingUpdated && ((newTouches.isEmpty() && releases.isEmpty()) || existingMoved)) {
          sendActiveTouches("move", event.display)
        }

        for (t in releases) {
          if (t.identifier !in activeTouches) continue
          activeTouches[t.identifier] = t.x to t.y
          if (activeTouches.size > 1) {
            val index = activeTouches.keys.indexOf(t.identifier)
            sendActiveTouches("pointerUp", event.display, pointerIndex = index)
            activeTouches.remove(t.identifier)
          } else {
            sendActiveTouches("up", event.display)
            activeTouches.remove(t.identifier)
          }
        }
      }
    }

    private fun sendActiveTouches(action: String, display: Int, pointerIndex: Int? = null) {
      if (activeTouches.isEmpty()) return
      val simDisplay = device.displayIds.toSimulatorId(display)
      if (activeTouches.size == 1 && pointerIndex == null) {
        val (id, coords) = activeTouches.entries.first()
        if (id == 0) {
          val reply =
            device
              .simulator()
              .request(
                "touch",
                "action" to JsonPrimitive(action),
                "x" to JsonPrimitive(coords.first),
                "y" to JsonPrimitive(coords.second),
                "display" to JsonPrimitive(simDisplay),
              )
          if (action == "down") maybeNotifyDisplayPower(reply)
          return
        }
      }
      val first = activeTouches.values.first()
      val pointers =
        JsonArray(
          activeTouches.entries.map { (id, coords) ->
            JsonObject(
              mapOf(
                "id" to JsonPrimitive(id),
                "x" to JsonPrimitive(coords.first),
                "y" to JsonPrimitive(coords.second),
              ),
            )
          },
        )
      val fields =
        mutableListOf(
          "action" to JsonPrimitive(action),
          "x" to JsonPrimitive(first.first),
          "y" to JsonPrimitive(first.second),
          "display" to JsonPrimitive(simDisplay),
          "pointers" to pointers,
        )
      if (pointerIndex != null) {
        fields += "pointerIndex" to JsonPrimitive(pointerIndex)
      }
      val reply = device.simulator().request("touch", *fields.toTypedArray())
      if (action == "down") maybeNotifyDisplayPower(reply)
    }

    private fun mouse(event: MouseEvent) {
      val down = event.buttons and 1 != 0
      val action =
        when {
          down && !mouseDown -> "down"
          down -> "move"
          mouseDown -> "up"
          else -> return // hover
        }
      mouseDown = down
      pointer(action, event.x, event.y, event.display)
    }

    private fun pen(event: PenEvent) {
      val pen = event.eventsList.firstOrNull() ?: return
      val loc = pen.location
      val down = loc.pressure > 0
      val action =
        when {
          down && !penDown -> "down"
          down -> "move"
          penDown -> "up"
          else -> return
        }
      penDown = down
      pointer(action, loc.x, loc.y, event.display)
    }

    private fun pointer(action: String, x: Int, y: Int, display: Int) {
      val simDisplay = device.displayIds.toSimulatorId(display)
      if (device.config.formFactor == ApkFormFactor.GLIMMER) {
        val (padX, padY) = scaleToTouchpad(x, y)
        device
          .simulator()
          .request(
            "touchpad",
            "action" to JsonPrimitive(action),
            "x" to JsonPrimitive(padX),
            "y" to JsonPrimitive(padY),
            "display" to JsonPrimitive(simDisplay),
          )
        return
      }
      val reply =
        device
          .simulator()
          .request(
            "touch",
            "action" to JsonPrimitive(action),
            "x" to JsonPrimitive(x),
            "y" to JsonPrimitive(y),
            "display" to JsonPrimitive(simDisplay),
          )
      if (action == "down") maybeNotifyDisplayPower(reply)
    }

    private fun scaleToTouchpad(x: Int, y: Int): Pair<Int, Int> {
      val w = maxOf(1, device.config.widthPx)
      val h = maxOf(1, device.config.heightPx)
      val padX = (x.toDouble() / w * TOUCHPAD_MAX_X).toInt().coerceIn(0, TOUCHPAD_MAX_X)
      val padY = (y.toDouble() / h * TOUCHPAD_MAX_Y).toInt().coerceIn(0, TOUCHPAD_MAX_Y)
      return padX to padY
    }

    private fun key(event: KeyboardEvent) {
      if (event.eventType == KeyboardEvent.KeyEventType.keydown) {
        if (event.key.isNotEmpty()) keyDownAtMs.putIfAbsent(event.key, clockMs())
        return // acted on at keyup
      }
      val downAt = if (event.key.isNotEmpty()) keyDownAtMs.remove(event.key) else null
      val longPress =
        event.eventType == KeyboardEvent.KeyEventType.keyup &&
          downAt != null &&
          (clockMs() - downAt) >= LONG_PRESS_MS
      if (event.text.isNotEmpty()) {
        device.simulator().request("text", "text" to JsonPrimitive(event.text))
        return
      }
      if (device.config.formFactor == ApkFormFactor.GLIMMER) {
        val gesture = GLIMMER_KEY_GESTURES[event.key]
        if (gesture != null) {
          device.simulator().request("touchpad", "gesture" to JsonPrimitive(gesture))
          return
        }
      }
      val code = KEYS[event.key] ?: event.key.takeIf { it.length == 1 }?.let { "TEXT" }
      when (code) {
        null -> device.log("gRPC key ${event.key} has no simulator key")
        "TEXT" -> device.simulator().request("text", "text" to JsonPrimitive(event.key))
        else -> {
          val reply =
            if (longPress) {
              device
                .simulator()
                .request("key", "key" to JsonPrimitive(code), "longPress" to JsonPrimitive(true))
            } else {
              device.simulator().request("key", "key" to JsonPrimitive(code))
            }
          maybeNotifyDisplayPower(reply)
        }
      }
    }

    private fun wheel(event: WheelEvent) {
      if (event.dy == 0 && event.dx == 0) return
      when (device.config.formFactor) {
        ApkFormFactor.WEAR -> {
          if (event.dy == 0) return
          device
            .simulator()
            .request(
              "rotary",
              "delta" to JsonPrimitive(if (event.dy > 0) -1 else 1),
              "count" to JsonPrimitive(maxOf(1, kotlin.math.abs(event.dy) / 120)),
            )
        }
        ApkFormFactor.GLIMMER -> {
          val delta = if (event.dy != 0) event.dy else event.dx
          val gesture = if (delta > 0) "swipe_backward" else "swipe_forward"
          device.simulator().request("touchpad", "gesture" to JsonPrimitive(gesture))
        }
        else -> {
          val (w, h, _) = display()
          device
            .simulator()
            .request(
              "scroll",
              "x" to JsonPrimitive(w / 2),
              "y" to JsonPrimitive(h / 2),
              "vscroll" to JsonPrimitive(event.dy / 120.0),
              "hscroll" to JsonPrimitive(event.dx / 120.0),
              "display" to JsonPrimitive(device.displayIds.toSimulatorId(event.display)),
            )
        }
      }
    }

    private fun androidEvent(event: AndroidEvent) {
      when (event.type) {
        EmulatorConsole.EV_SW -> {
          if (event.code == EmulatorConsole.SW_LID) {
            applyPosture(
              if (event.value != 0) Posture.PostureValue.POSTURE_CLOSED
              else Posture.PostureValue.POSTURE_OPENED,
            )
          }
        }
        EmulatorConsole.EV_KEY -> {
          if (event.value == 0) {
            EmulatorConsole.linuxKeyToAndroid(event.code)?.let { key ->
              device
                .simulator()
                .request(
                  "key",
                  "key" to JsonPrimitive(key),
                  "display" to JsonPrimitive(device.displayIds.toSimulatorId(event.display)),
                )
            }
          }
        }
      }
    }
  }

  private fun readDisplayConfigurations(): DisplayConfigurations {
    val reply = runCatching {
      device
        .simulator(timeoutMs = 2_000)
        .request("displays", "action" to JsonPrimitive("list"), "settleMs" to JsonPrimitive(0))
    }
      .getOrNull()
    val list = reply?.get("displays") as? JsonArray
    if (list != null && list.isNotEmpty()) {
      val objects = list.mapNotNull { it as? JsonObject }
      device.displayIds.reconcile(objects.mapNotNull { it["id"]?.jsonPrimitive?.intOrNull })
      val builder = DisplayConfigurations.newBuilder().setMaxDisplays(4).setUserConfigurable(3)
      for (obj in objects) {
        val simId = obj["id"]?.jsonPrimitive?.intOrNull ?: 0
        val clientId = device.displayIds.toClientId(simId)
        val w = obj["width"]?.jsonPrimitive?.intOrNull ?: device.config.widthPx
        val h = obj["height"]?.jsonPrimitive?.intOrNull ?: device.config.heightPx
        val dpi = obj["densityDpi"]?.jsonPrimitive?.intOrNull ?: device.config.densityDpi
        builder.addDisplays(
          DisplayConfiguration.newBuilder()
            .setDisplay(clientId)
            .setWidth(w)
            .setHeight(h)
            .setDpi(dpi),
        )
      }
      return builder.build()
    }
    val (width, height, dpi) = display()
    return DisplayConfigurations.newBuilder()
      .addDisplays(
        DisplayConfiguration.newBuilder()
          .setWidth(width)
          .setHeight(height)
          .setDpi(dpi)
          .setDisplay(0),
      )
      .setMaxDisplays(4)
      .setUserConfigurable(3)
      .build()
  }

  private fun readClipboardText(): String {
    val reply = device.simulator().request("clipboard", "settleMs" to JsonPrimitive(0))
    val items = reply["items"] as? JsonArray ?: return ""
    val first = items.firstOrNull() as? JsonObject ?: return ""
    return first["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
  }

  /**
   * The default display as the simulator has it now — a `--device` preset, a `wm size`, a rotation
   * — in pixels and dpi; the launch's own geometry while it is booting.
   */
  private fun display(): Triple<Int, Int, Int> {
    val config = device.config
    val now =
      runCatching {
        device.simulator(timeoutMs = 2_000).request("display", "settleMs" to JsonPrimitive(0))
      }
        .getOrNull() ?: return Triple(config.widthPx, config.heightPx, config.densityDpi)
    val width = now["width"]?.jsonPrimitive?.intOrNull ?: config.widthPx
    val height = now["height"]?.jsonPrimitive?.intOrNull ?: config.heightPx
    val dpi =
      now["density"]?.jsonPrimitive?.doubleOrNull?.let { (it * 160).toInt() } ?: config.densityDpi
    return Triple(width, height, dpi)
  }

  private class Frame(val png: ByteArray, val image: Image)

  /** One display frame in the format [request] asks for, or null when the simulator has none. */
  private fun frame(request: ImageFormat, seq: Int, skipIfEqual: ByteArray? = null): Frame? {
    val result =
      try {
        device
          .simulator(timeoutMs = 2_000)
          .request(
            "screenshot",
            "square" to JsonPrimitive(true),
            "display" to JsonPrimitive(device.displayIds.toSimulatorId(request.display)),
          )
      } catch (_: Exception) {
        return null
      }
    val encoded = (result["png"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val png = Base64.getDecoder().decode(encoded)
    if (skipIfEqual != null && png.contentEquals(skipIfEqual)) return null
    val original = ImageIO.read(ByteArrayInputStream(png)) ?: return null
    val image =
      if (request.width > 0 && request.height > 0)
        scaleToFit(original, request.width, request.height)
      else original
    val bytes =
      when (request.format) {
        ImageFormat.ImgFormat.RGB888 -> pixels(image, alpha = false)
        ImageFormat.ImgFormat.RGBA8888 -> pixels(image, alpha = true)
        else ->
          if (image === original) png
          else ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
      }
    // The display's rotation, which Studio turns its frame and its rotate actions by.
    val quarters = Math.floorMod((result["rotation"]?.jsonPrimitive?.intOrNull ?: 0) / 90, 4)
    val format =
      ImageFormat.newBuilder(request)
        .setWidth(image.width)
        .setHeight(image.height)
        .setRotation(
          Rotation.newBuilder()
            .setRotation(Rotation.SkinRotation.forNumber(quarters))
            // The proto's angle is in [-180, 180]: reverse landscape is -90.
            .setZAxis(if (quarters == 3) -90.0 else quarters * 90.0),
        )
        .setDisplayMode(currentDisplayMode)
        .clearTransport()
    if (
      request.display == 0 &&
        device.config.isFoldable &&
        currentPosture == Posture.PostureValue.POSTURE_CLOSED
    ) {
      format.setFoldedDisplay(
        FoldedDisplay.newBuilder()
          .setWidth(original.width)
          .setHeight(original.height)
          .setXOffset(0)
          .setYOffset(0),
      )
    }
    val builder =
      Image.newBuilder()
        .setSeq(seq)
        .setTimestampUs(System.nanoTime() / 1000)
        .setWidth(image.width)
        .setHeight(image.height)
    val mapped = mmap(request.transport, bytes)
    if (mapped) format.setTransport(request.transport)
    else builder.setImage(ByteString.copyFrom(bytes))
    return Frame(png, builder.setFormat(format).build())
  }

  /** Writes [bytes] into the shared-memory file a local client named, when it named a file. */
  private fun mmap(transport: ImageTransport, bytes: ByteArray): Boolean {
    if (transport.channel != ImageTransport.TransportChannel.MMAP) return false
    val file =
      runCatching { File(URI(transport.handle)) }.getOrNull()?.takeIf { it.exists() }
        ?: return false
    RandomAccessFile(file, "rw").use { raf ->
      if (raf.length() < bytes.size) return false
      raf.seek(0)
      raf.write(bytes)
    }
    return true
  }

  private fun startHostMicrophone() {
    val generation =
      synchronized(micLock) {
        if (activeHostMic != null) return
        ++hostMicGeneration
      }
    val opened =
      try {
        hostMicrophone.open(
          onSamples = { pcm ->
            synchronized(micDeliveryLock) {
              val active = synchronized(micLock) { hostMicGeneration == generation }
              if (!active) return@synchronized
              runCatching { sendMicrophoneSamples(pcm, FfmpegMicrophone.RATE) }
                .onFailure { device.log("gRPC host mic: ${it.message}") }
            }
          },
          onEnd = { why ->
            val wasCurrent =
              synchronized(micLock) {
                if (hostMicGeneration != generation) false
                else {
                  activeHostMic = null
                  hostMicGeneration++
                  true
                }
              }
            if (wasCurrent && why != null) {
              device.log("gRPC host mic stopped: $why")
              synchronized(micDeliveryLock) {
                if (synchronized(micLock) { activeHostMic == null }) endLiveMicrophone()
              }
            }
          },
        )
      } catch (e: Exception) {
        device.log("gRPC host mic unavailable: ${e.message}")
        return
      }
    val stale =
      synchronized(micLock) {
        if (hostMicGeneration == generation) {
          activeHostMic = opened
          false
        } else {
          true
        }
      }
    if (stale) runCatching { opened.close() }
  }

  private fun stopHostMicrophone(notifySimulator: Boolean) {
    val was =
      synchronized(micLock) {
        activeHostMic.also {
          activeHostMic = null
          hostMicGeneration++
        }
      }
    if (was != null) {
      runCatching { was.close() }
      if (notifySimulator) {
        synchronized(micDeliveryLock) {
          if (synchronized(micLock) { activeHostMic == null }) endLiveMicrophone()
        }
      }
    }
  }

  private fun drainUntil(
    deadlineNanos: Long,
    cancelLatch: CountDownLatch,
    isCancelled: () -> Boolean,
  ) {
    while (!device.exit.isDone && !isCancelled()) {
      val remainingNanos = deadlineNanos - System.nanoTime()
      if (remainingNanos <= 0L) return
      try {
        if (
          cancelLatch.await(
            minOf(remainingNanos, 50_000_000L),
            java.util.concurrent.TimeUnit.NANOSECONDS,
          )
        ) {
          return
        }
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return
      }
    }
  }

  private fun sendMicrophoneSamples(pcm16Mono: ByteArray, rate: Int) {
    device
      .simulator(timeoutMs = 2_000)
      .request(
        "microphone",
        "rate" to JsonPrimitive(rate),
        "samples" to
          buildJsonObject { put("base64", Base64.getEncoder().encodeToString(pcm16Mono)) },
        "settleMs" to JsonPrimitive(0),
      )
  }

  private fun endLiveMicrophone() {
    runCatching {
      device
        .simulator(timeoutMs = 2_000)
        .request("microphone", "live" to JsonPrimitive(false), "settleMs" to JsonPrimitive(0))
    }
  }

  private fun <T> answer(response: StreamObserver<T>, body: () -> T) {
    try {
      response.onNext(body())
      response.onCompleted()
    } catch (e: UnsupportedOperationException) {
      response.onError(Status.UNIMPLEMENTED.withDescription(e.message).asException())
    } catch (e: IllegalArgumentException) {
      response.onError(Status.INVALID_ARGUMENT.withDescription(e.message).asException())
    } catch (e: Exception) {
      response.onError(Status.INTERNAL.withDescription(e.message ?: e.toString()).asException())
    }
  }

  companion object {
    /** Reported as the emulator version: Studio gates features on it, and this is a recent one. */
    const val VERSION = "36.1.9.0 (build_id compose-preview-simulator)"

    private const val FRAME_INTERVAL_MS = 66L
    private const val AUDIO_POLL_ACTIVE_MS = 10L
    private const val AUDIO_POLL_IDLE_MS = 25L
    private const val MAX_MIC_DRAIN_NANOS = 10_000_000_000L
    private const val MIC_RING_HEADROOM_NANOS = 8_000_000_000L
    internal const val LONG_PRESS_MS = 500L
    internal const val TOUCHPAD_MAX_X = 1541
    internal const val TOUCHPAD_MAX_Y = 296
    private const val DEFAULT_XR_HEAD_Z = 1.5f
    private const val XR_VELOCITY_TICK_MS = 50L

    private val AUTHORIZATION: Metadata.Key<String> =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

    /** Navigation keys on AI glasses map to touchpad strokes, matching `GlassesTouchpad`. */
    internal val GLIMMER_KEY_GESTURES =
      mapOf(
        "ArrowRight" to "swipe_forward",
        "ArrowLeft" to "swipe_backward",
        "ArrowUp" to "swipe_up",
        "ArrowDown" to "swipe_down",
        "Enter" to "tap",
        " " to "tap",
      )

    /** W3C `KeyboardEvent.key` values Studio sends, as simulator key names. */
    val KEYS =
      mapOf(
        "Enter" to "ENTER",
        "Backspace" to "DEL",
        "Delete" to "FORWARD_DEL",
        "Tab" to "TAB",
        "Escape" to "ESCAPE",
        "ArrowUp" to "DPAD_UP",
        "ArrowDown" to "DPAD_DOWN",
        "ArrowLeft" to "DPAD_LEFT",
        "ArrowRight" to "DPAD_RIGHT",
        "PageUp" to "PAGE_UP",
        "PageDown" to "PAGE_DOWN",
        "Home" to "MOVE_HOME",
        "End" to "MOVE_END",
        "GoHome" to "HOME",
        "GoBack" to "BACK",
        "AppSwitch" to "APP_SWITCH",
        "Power" to "POWER",
        "AudioVolumeUp" to "VOLUME_UP",
        "AudioVolumeDown" to "VOLUME_DOWN",
        "AudioVolumeMute" to "VOLUME_MUTE",
        "ContextMenu" to "MENU",
        "Menu" to "MENU",
        "Sleep" to "SLEEP",
        "WakeUp" to "WAKEUP",
        "STEM_PRIMARY" to "STEM_PRIMARY",
        "STEM_1" to "STEM_1",
        "STEM_2" to "STEM_2",
        "StemPrimary" to "STEM_PRIMARY",
        "Stem1" to "STEM_1",
        "Stem2" to "STEM_2",
        "WearButton1" to "STEM_1",
        "WearButton2" to "STEM_2",
        "Camera" to "CAMERA",
        "Search" to "SEARCH",
        "Assist" to "ASSIST",
        "VoiceAssist" to "VOICE_ASSIST",
      )

    internal fun postureValueOf(name: String): Posture.PostureValue =
      when (name.trim().lowercase().replace('_', '-')) {
        "closed",
        "shut" -> Posture.PostureValue.POSTURE_CLOSED
        "half-opened",
        "book",
        "tabletop" -> Posture.PostureValue.POSTURE_HALF_OPENED
        "flat",
        "open",
        "opened" -> Posture.PostureValue.POSTURE_OPENED
        "flipped" -> Posture.PostureValue.POSTURE_FLIPPED
        "tent" -> Posture.PostureValue.POSTURE_TENT
        else -> Posture.PostureValue.POSTURE_UNKNOWN
      }

    internal fun sensorNameFor(type: SensorValue.SensorType): String? =
      when (type) {
        SensorValue.SensorType.ACCELERATION,
        SensorValue.SensorType.ACCELERATION_UNCALIBRATED -> "acceleration"
        SensorValue.SensorType.GYROSCOPE,
        SensorValue.SensorType.GYROSCOPE_UNCALIBRATED -> "gyroscope"
        SensorValue.SensorType.MAGNETIC_FIELD,
        SensorValue.SensorType.MAGNETIC_FIELD_UNCALIBRATED -> "magnetic-field"
        SensorValue.SensorType.ORIENTATION,
        SensorValue.SensorType.HEADING -> "orientation"
        SensorValue.SensorType.TEMPERATURE -> "temperature"
        SensorValue.SensorType.PROXIMITY -> "proximity"
        SensorValue.SensorType.LIGHT,
        SensorValue.SensorType.RGBC_LIGHT -> "light"
        SensorValue.SensorType.PRESSURE -> "pressure"
        SensorValue.SensorType.HUMIDITY -> "humidity"
        SensorValue.SensorType.HEART_RATE -> "heart-rate"
        else -> null
      }

    internal fun physicalSensorNameFor(type: PhysicalModelValue.PhysicalType): String? =
      when (type) {
        PhysicalModelValue.PhysicalType.MAGNETIC_FIELD -> "magnetic-field"
        PhysicalModelValue.PhysicalType.TEMPERATURE -> "temperature"
        PhysicalModelValue.PhysicalType.PROXIMITY -> "proximity"
        PhysicalModelValue.PhysicalType.LIGHT,
        PhysicalModelValue.PhysicalType.RGBC_LIGHT -> "light"
        PhysicalModelValue.PhysicalType.PRESSURE -> "pressure"
        PhysicalModelValue.PhysicalType.HUMIDITY -> "humidity"
        PhysicalModelValue.PhysicalType.HEART_RATE -> "heart-rate"
        else -> null
      }

    internal fun protoLogLevel(level: Char): ProtoLogcatEntry.LogLevel =
      when (level.uppercaseChar()) {
        'V' -> ProtoLogcatEntry.LogLevel.VERBOSE
        'D' -> ProtoLogcatEntry.LogLevel.DEBUG
        'I' -> ProtoLogcatEntry.LogLevel.INFO
        'W' -> ProtoLogcatEntry.LogLevel.WARN
        'E' -> ProtoLogcatEntry.LogLevel.ERR
        'F' -> ProtoLogcatEntry.LogLevel.FATAL
        'S' -> ProtoLogcatEntry.LogLevel.SILENT
        else -> ProtoLogcatEntry.LogLevel.DEFAULT
      }

    fun scaleToFit(image: BufferedImage, maxWidth: Int, maxHeight: Int): BufferedImage {
      val scale = minOf(maxWidth.toDouble() / image.width, maxHeight.toDouble() / image.height, 1.0)
      if (scale >= 1.0) return image
      val w = maxOf(1, (image.width * scale).toInt())
      val h = maxOf(1, (image.height * scale).toInt())
      val scaled = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
      val g = scaled.createGraphics()
      g.setRenderingHint(
        java.awt.RenderingHints.KEY_INTERPOLATION,
        java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR,
      )
      g.drawImage(image, 0, 0, w, h, null)
      g.dispose()
      return scaled
    }

    /** Packed RGB888 or RGBA8888, rows top to bottom. */
    fun pixels(image: BufferedImage, alpha: Boolean): ByteArray {
      val stride = if (alpha) 4 else 3
      val out = ByteArray(image.width * image.height * stride)
      var i = 0
      for (y in 0 until image.height) {
        for (x in 0 until image.width) {
          val argb = image.getRGB(x, y)
          out[i++] = (argb shr 16).toByte()
          out[i++] = (argb shr 8).toByte()
          out[i++] = argb.toByte()
          if (alpha) out[i++] = (argb ushr 24).toByte()
        }
      }
      return out
    }
  }
}

package ee.schimke.composeai.cli.simulator.device

import com.android.emulator.control.AngularVelocity
import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.Environment
import com.android.emulator.control.InputEvent
import com.android.emulator.control.MouseEvent
import com.android.emulator.control.Notification
import com.android.emulator.control.PhoneCall
import com.android.emulator.control.PhoneNumber
import com.android.emulator.control.PhoneResponse
import com.android.emulator.control.RotationRadian
import com.android.emulator.control.SnapshotDetails
import com.android.emulator.control.SnapshotFilter
import com.android.emulator.control.SnapshotId
import com.android.emulator.control.SnapshotPackage
import com.android.emulator.control.SnapshotScreenshotFile
import com.android.emulator.control.SnapshotServiceGrpc
import com.android.emulator.control.SnapshotUpdateDescription
import com.android.emulator.control.Translation
import com.android.emulator.control.Velocity
import com.android.emulator.control.XrCommand
import com.android.emulator.control.XrOptions
import com.google.protobuf.Empty
import com.google.protobuf.StringValue
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import io.grpc.CallCredentials
import io.grpc.Context
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EmulatorExtendedServicesTest {

  private fun freePort(): Int =
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

  private fun bearer(token: String): CallCredentials =
    object : CallCredentials() {
      override fun applyRequestMetadata(
        requestInfo: RequestInfo,
        appExecutor: Executor,
        applier: MetadataApplier,
      ) {
        val headers = Metadata()
        headers.put(
          Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
          "Bearer $token",
        )
        applier.apply(headers)
      }
    }

  private fun sendConsole(console: EmulatorConsole, vararg commands: String): List<String> {
    Socket(InetAddress.getLoopbackAddress(), console.port).use { sock ->
      sock.soTimeout = 5_000
      val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
      val out = sock.getOutputStream()
      // Drain greeting banner up to OK.
      while (true) {
        val line = reader.readLine() ?: break
        if (line == "OK") break
      }
      // Authenticate with the console token before running commands.
      out.write("auth ${console.authToken}\r\n".toByteArray())
      out.flush()
      while (true) {
        val line = reader.readLine() ?: break
        if (line == "OK" || line.startsWith("KO:")) break
      }
      val replies = mutableListOf<String>()
      for (cmd in commands) {
        out.write("$cmd\r\n".toByteArray())
        out.flush()
        val buf = StringBuilder()
        while (true) {
          val line = reader.readLine() ?: break
          buf.append(line).append('\n')
          if (line == "OK" || line.startsWith("KO:")) break
        }
        replies += buf.toString().trim()
      }
      return replies
    }
  }

  private fun withFakeDevice(
    formFactor: ApkFormFactor = ApkFormFactor.PHONE,
    block:
      (
        device: VirtualDevice,
        grpc: EmulatorGrpc,
        console: EmulatorConsole,
        commands: () -> List<JsonObject>,
        lastRestoredDir: AtomicReference<File?>,
      ) -> Unit,
  ) {
    val dir = Files.createTempDirectory("emu-extended-services-test").toFile()
    val logFile = File(dir, "commands.jsonl")
    val script = File(dir, "fake_sim.py")
    val tinyPngB64 = Base64.getEncoder().encodeToString(FAKE_PNG_BYTES)
    script.writeText(
      """
      import json, os, sys, time

      log_path = sys.argv[1]
      restore_dir = sys.argv[2] if len(sys.argv) > 2 else None
      base_dir = os.path.dirname(log_path)
      fail_marker = os.path.join(base_dir, "fail_restore")
      delay_marker = os.path.join(base_dir, "delay_restore")
      restored_out = os.path.join(base_dir, "restored_prefs.txt")
      state = {
          "passthroughOpacity": 0.0,
      }

      ready = {"event": "ready"}
      if restore_dir is not None:
          if os.path.exists(delay_marker):
              time.sleep(0.35)
          prefs_path = os.path.join(restore_dir, "data", "prefs.xml")
          if os.path.exists(fail_marker):
              ready["startup"] = {"restoreError": "disk full"}
          elif os.path.isfile(prefs_path):
              with open(prefs_path, "r", encoding="utf-8") as f:
                  content = f.read()
              with open(restored_out, "w", encoding="utf-8") as f:
                  f.write(content)
          else:
              ready["startup"] = {"restoreError": "missing " + prefs_path}
      elif os.path.exists(fail_marker):
          ready["startup"] = {"restoreError": "disk full"}
      print(json.dumps(ready), flush=True)
      for raw in sys.stdin:
          raw = raw.strip()
          if not raw:
              continue
          msg = json.loads(raw)
          with open(log_path, "a", encoding="utf-8") as fh:
              fh.write(json.dumps(msg) + "\n")
          cmd = msg.get("cmd")
          req_id = msg.get("id")
          result = {}
          if cmd == "display":
              result["rotation"] = 90
              result["hinge"] = {"posture": "flat", "angle": 180.0}
          elif cmd == "xr":
              if "passthroughOpacity" in msg:
                  state["passthroughOpacity"] = float(msg["passthroughOpacity"])
              result["passthroughOpacity"] = state["passthroughOpacity"]
              result["yaw"] = 12.0
              result["pitch"] = -4.0
              result["head"] = {"x": 0.0, "y": 0.0, "z": 1.5, "yaw": 0.0, "pitch": 0.0}
          elif cmd == "screenshot":
              result["png"] = "$tinyPngB64"
          elif cmd == "snapshotData":
              to_dir = msg["to"]
              os.makedirs(os.path.join(to_dir, "data"), exist_ok=True)
              with open(os.path.join(to_dir, "data", "prefs.xml"), "w", encoding="utf-8") as f:
                  f.write("<map/>")
              result["hostPath"] = to_dir
              result["files"] = 1
          reply = {"ok": True, "result": result}
          if req_id is not None:
              reply["id"] = req_id
          print(json.dumps(reply), flush=True)
      """
        .trimIndent(),
    )

    val dummyApk = File(dir, "system.apk").apply { writeBytes(ByteArray(0)) }
    val consolePort = freePort()
    val config =
      VirtualDevice.Config(
        consolePort = consolePort,
        avdName = "Test_Device",
        sdk = 35,
        formFactor = formFactor,
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
        dir = dir,
        systemApk = dummyApk,
      )
    val lastRestored = AtomicReference<File?>()
    val device =
      VirtualDevice(
        config = config,
        simulatorCommand = { listOf("python3", "-u", script.absolutePath, logFile.absolutePath) },
        onLine = {},
        log = {},
        withRestoreDir = { cmd, restoreDir ->
          lastRestored.set(restoreDir)
          cmd + restoreDir.absolutePath
        },
      )
    val token = "test-token"
    val grpc = EmulatorGrpc(device, freePort(), token)
    val console = EmulatorConsole(device, dir.absolutePath, { null })
    try {
      device.start()
      device.simulator(10_000)
      grpc.start()
      console.start()
      val readCommands = {
        if (!logFile.exists()) emptyList()
        else
          logFile
            .readLines()
            .filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it).jsonObject }
      }
      block(device, grpc, console, readCommands, lastRestored)
    } finally {
      console.close()
      grpc.close()
      device.stop()
      dir.deleteRecursively()
    }
  }

  @Test
  fun `telephony calls work across gRPC and emulator console and broadcast PHONE_STATE`() =
    withFakeDevice { device, grpc, console, commands, _ ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      try {
        val stub =
          EmulatorControllerGrpc.newBlockingStub(channel).withCallCredentials(bearer("test-token"))

        // setPhoneNumber validation and update.
        assertEquals(
          PhoneResponse.Response.BadNumber,
          stub.setPhoneNumber(PhoneNumber.newBuilder().setNumber("abc").build()).response,
        )
        assertEquals(
          PhoneResponse.Response.OK,
          stub.setPhoneNumber(PhoneNumber.newBuilder().setNumber("+1-555-0199").build()).response,
        )
        assertEquals("+1-555-0199", device.phoneCalls.phoneNumber)

        // Init call via gRPC -> RINGING broadcast, visible via console `gsm list`.
        assertEquals(
          PhoneResponse.Response.OK,
          stub
            .sendPhone(
              PhoneCall.newBuilder()
                .setOperation(PhoneCall.Operation.InitCall)
                .setNumber("555-0100")
                .build(),
            )
            .response,
        )
        assertEquals(
          "inbound from 555-0100 : incoming\nOK",
          sendConsole(console, "gsm list").single(),
        )

        // Accept via gRPC -> OFFHOOK, hold via console -> held, resume & disconnect via gRPC ->
        // IDLE.
        assertEquals(
          PhoneResponse.Response.OK,
          stub
            .sendPhone(
              PhoneCall.newBuilder()
                .setOperation(PhoneCall.Operation.AcceptCall)
                .setNumber("555-0100")
                .build(),
            )
            .response,
        )
        assertEquals("OK", sendConsole(console, "gsm hold 555-0100").single())
        assertEquals(
          "inbound from 555-0100 : held\nOK",
          sendConsole(console, "gsm list").single(),
        )
        assertEquals(
          PhoneResponse.Response.OK,
          stub
            .sendPhone(
              PhoneCall.newBuilder()
                .setOperation(PhoneCall.Operation.TakeCallOffHold)
                .setNumber("555-0100")
                .build(),
            )
            .response,
        )
        assertEquals(
          PhoneResponse.Response.OK,
          stub
            .sendPhone(
              PhoneCall.newBuilder()
                .setOperation(PhoneCall.Operation.DisconnectCall)
                .setNumber("555-0100")
                .build(),
            )
            .response,
        )
        assertEquals("OK", sendConsole(console, "gsm list").single())

        // Disconnecting an unknown call returns InvalidAction.
        assertEquals(
          PhoneResponse.Response.InvalidAction,
          stub
            .sendPhone(
              PhoneCall.newBuilder()
                .setOperation(PhoneCall.Operation.DisconnectCall)
                .setNumber("555-0100")
                .build(),
            )
            .response,
        )

        val telephonyCmds =
          commands().filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "telephony" }
        assertEquals(
          1,
          telephonyCmds.count { it["phoneNumber"]?.jsonPrimitive?.contentOrNull == "+1-555-0199" },
          telephonyCmds.toString(),
        )
        val states = telephonyCmds.mapNotNull { it["callState"]?.jsonPrimitive?.contentOrNull }
        assertEquals(listOf("RINGING", "OFFHOOK", "OFFHOOK", "OFFHOOK", "IDLE"), states)

        // Holding an active call while a second call is incoming must keep RINGING precedence.
        assertEquals(
          PhoneResponse.Response.OK,
          stub
            .sendPhone(
              PhoneCall.newBuilder()
                .setOperation(PhoneCall.Operation.InitCall)
                .setNumber("555-0150")
                .build(),
            )
            .response,
        )
        assertEquals(
          PhoneResponse.Response.OK,
          stub
            .sendPhone(
              PhoneCall.newBuilder()
                .setOperation(PhoneCall.Operation.AcceptCall)
                .setNumber("555-0150")
                .build(),
            )
            .response,
        )
        assertEquals(
          PhoneResponse.Response.OK,
          stub
            .sendPhone(
              PhoneCall.newBuilder()
                .setOperation(PhoneCall.Operation.InitCall)
                .setNumber("555-0200")
                .build(),
            )
            .response,
        )
        assertEquals("OK", sendConsole(console, "gsm hold 555-0150").single())
        val afterHold =
          commands().last {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "telephony" && it["callState"] != null
          }
        assertEquals("RINGING", afterHold["callState"]?.jsonPrimitive?.contentOrNull)
        assertEquals("555-0200", afterHold["incomingNumber"]?.jsonPrimitive?.contentOrNull)
        assertEquals("OK", sendConsole(console, "gsm cancel 555-0150").single())

        // Rebooting the simulator replays both the configured phone number and any tracked call
        // state into the replacement runtime so TelephonyManager stays in sync with PhoneCalls.
        device.reboot()
        val deadline = System.currentTimeMillis() + 3_000
        while (
          System.currentTimeMillis() < deadline &&
            commands().none {
              it["cmd"]?.jsonPrimitive?.contentOrNull == "telephony" &&
                it["phoneNumber"]?.jsonPrimitive?.contentOrNull == "+1-555-0199" &&
                it["callState"]?.jsonPrimitive?.contentOrNull == "RINGING" &&
                it["incomingNumber"]?.jsonPrimitive?.contentOrNull == "555-0200"
            }
        ) {
          Thread.sleep(25)
        }
        assertTrue(
          commands().any {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "telephony" &&
              it["phoneNumber"]?.jsonPrimitive?.contentOrNull == "+1-555-0199" &&
              it["callState"]?.jsonPrimitive?.contentOrNull == "RINGING" &&
              it["incomingNumber"]?.jsonPrimitive?.contentOrNull == "555-0200"
          },
          commands().filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "telephony" }.toString(),
        )
        assertEquals(
          "inbound from 555-0200 : incoming\nOK",
          sendConsole(console, "gsm list").single(),
        )

        // Virtual scene camera rotation/velocity are XR-only and report UNIMPLEMENTED on PHONE.
        val rotErr =
          assertFailsWith<StatusRuntimeException> {
            stub.rotateVirtualSceneCamera(RotationRadian.newBuilder().setY(0.1f).build())
          }
        assertEquals(io.grpc.Status.Code.UNIMPLEMENTED, rotErr.status.code)
        val velErr =
          assertFailsWith<StatusRuntimeException> {
            stub.setVirtualSceneCameraVelocity(Velocity.newBuilder().setZ(0.5f).build())
          }
        assertEquals(io.grpc.Status.Code.UNIMPLEMENTED, velErr.status.code)
      } finally {
        channel.shutdownNow()
      }
    }

  @Test
  fun `XR options, XR input events, environment, and virtual scene camera RPCs work`() =
    withFakeDevice(formFactor = ApkFormFactor.XR) { _, grpc, _, commands, _ ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      val ctx = Context.current().withCancellation()
      try {
        val stub =
          EmulatorControllerGrpc.newBlockingStub(channel).withCallCredentials(bearer("test-token"))
        val asyncStub =
          EmulatorControllerGrpc.newStub(channel).withCallCredentials(bearer("test-token"))

        val xrNotified = CountDownLatch(1)
        val booted = CountDownLatch(1)
        val lastXrNotif = AtomicReference<XrOptions>()
        ctx.run {
          asyncStub.streamNotification(
            Empty.getDefaultInstance(),
            object : StreamObserver<Notification> {
              override fun onNext(value: Notification) {
                if (value.hasBooted()) booted.countDown()
                if (value.hasXrOptions()) {
                  lastXrNotif.set(value.xrOptions)
                  xrNotified.countDown()
                }
              }

              override fun onError(t: Throwable) = Unit

              override fun onCompleted() = Unit
            },
          )
        }
        assertTrue(booted.await(5, TimeUnit.SECONDS))

        // setXrOptions + getXrOptions + Notification.xrOptions.
        stub.setXrOptions(
          XrOptions.newBuilder()
            .setEnvironment(XrOptions.Environment.LIVING_ROOM_NIGHT)
            .setPassthroughCoefficient(0.75f)
            .setDimmingValue(0.25f)
            .build(),
        )
        assertTrue(xrNotified.await(5, TimeUnit.SECONDS))
        assertEquals(XrOptions.Environment.LIVING_ROOM_NIGHT, lastXrNotif.get().environment)
        assertEquals(0.75f, lastXrNotif.get().passthroughCoefficient)
        val readBack = stub.getXrOptions(Empty.getDefaultInstance())
        assertEquals(XrOptions.Environment.LIVING_ROOM_NIGHT, readBack.environment)
        assertEquals(0.75f, readBack.passthroughCoefficient)
        assertEquals(0.25f, readBack.dimmingValue)

        // Stream XR input events: hand click, head rotation, head movement, angular velocity,
        // velocity, recenter.
        val done = CountDownLatch(1)
        val input =
          asyncStub.streamInputEvent(
            object : StreamObserver<Empty> {
              override fun onNext(value: Empty) = Unit

              override fun onError(t: Throwable) = done.countDown()

              override fun onCompleted() = done.countDown()
            },
          )
        input.onNext(
          InputEvent.newBuilder()
            .setXrHandEvent(MouseEvent.newBuilder().setX(300).setY(400).setButtons(1))
            .build(),
        )
        input.onNext(
          InputEvent.newBuilder()
            .setXrHandEvent(MouseEvent.newBuilder().setX(300).setY(400).setButtons(0))
            .build(),
        )
        input.onNext(
          InputEvent.newBuilder()
            .setXrHeadMovementEvent(
              Translation.newBuilder().setDeltaX(0.2f).setDeltaY(0.1f).setDeltaZ(-0.5f).build(),
            )
            .build(),
        )
        input.onNext(
          InputEvent.newBuilder()
            .setXrHeadRotationEvent(
              RotationRadian.newBuilder().setX(0.1f).setY(0.5f).build(),
            )
            .build(),
        )
        input.onNext(
          InputEvent.newBuilder()
            .setXrHeadAngularVelocityEvent(
              AngularVelocity.newBuilder().setOmegaX(0.5f).setOmegaY(1.0f).build(),
            )
            .build(),
        )
        input.onNext(
          InputEvent.newBuilder()
            .setXrHeadVelocityEvent(Velocity.newBuilder().setX(1.0f).setZ(-1.0f).build())
            .build(),
        )
        input.onNext(
          InputEvent.newBuilder()
            .setXrCommand(XrCommand.newBuilder().setAction(XrCommand.Action.RECENTER))
            .build(),
        )
        input.onCompleted()
        assertTrue(done.await(5, TimeUnit.SECONDS))

        // Environment and virtual scene cameras.
        stub.setEnvironment(
          Environment.newBuilder()
            .putEnvironment("FOO", "bar")
            .putEnvironment("MODE", "xr")
            .build(),
        )
        val env = stub.getEnvironment(Empty.getDefaultInstance())
        assertEquals("bar", env.environmentMap["FOO"])
        assertEquals("xr", env.environmentMap["MODE"])

        val cameras = stub.getHostCameras(Empty.getDefaultInstance())
        assertEquals(2, cameras.camerasCount)
        assertEquals("0", cameras.getCameras(0).id)

        stub.rotateVirtualSceneCamera(RotationRadian.newBuilder().setX(0.05f).setY(0.1f).build())
        val beforeVelCount =
          commands().count { it["cmd"]?.jsonPrimitive?.contentOrNull == "xr" && it["head"] != null }
        stub.setVirtualSceneCameraVelocity(Velocity.newBuilder().setZ(1.0f).build())
        // The loop ticks every 50 ms, each a round trip to the device: wait for the ticks rather
        // than a fixed time, which a loaded CI runner can spend on fewer than two.
        val velocityDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < velocityDeadline) {
          val ticks =
            commands()
              .filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "xr" && it["head"] != null }
              .drop(beforeVelCount)
          val z = ticks.lastOrNull()?.get("head")?.jsonObject?.get("z")?.jsonPrimitive?.doubleOrNull
          if (ticks.size >= 2 && z != null && z > 1.55) break
          Thread.sleep(20)
        }
        stub.setVirtualSceneCameraVelocity(Velocity.getDefaultInstance())

        val xrCommands = commands().filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "xr" }
        assertTrue(
          xrCommands.any { it["passthroughOpacity"]?.jsonPrimitive?.doubleOrNull == 0.75 },
          xrCommands.toString(),
        )
        // First translation after runtime sync must start from z=1.5 (1.5 - 0.5 = 1.0) and keep
        // head yaw/pitch at 0.0 (not the top-level orbit-camera yaw=12 / pitch=-4).
        val headUpdates = xrCommands.filter { it["head"] != null && it["action"] == null }
        val firstHead = headUpdates.first()["head"]!!.jsonObject
        assertEquals(1.0, firstHead["z"]?.jsonPrimitive?.doubleOrNull)
        assertEquals(0.0, firstHead["yaw"]?.jsonPrimitive?.doubleOrNull)
        assertEquals(0.0, firstHead["pitch"]?.jsonPrimitive?.doubleOrNull)
        // Continuous velocity integration produced multiple advancing Z updates.
        val velUpdates = xrCommands.filter { it["head"] != null }.drop(beforeVelCount)
        assertTrue(velUpdates.size >= 2, "expected >=2 velocity ticks, got ${velUpdates.size}")
        val lastZ = velUpdates.last()["head"]?.jsonObject?.get("z")?.jsonPrimitive?.doubleOrNull!!
        assertTrue(lastZ > 1.55, "expected Z to advance past 1.55m, was $lastZ")

        val resetCmd = xrCommands.firstOrNull {
          it["action"]?.jsonPrimitive?.contentOrNull == "reset"
        }
        assertNotNull(resetCmd, xrCommands.toString())
        val resetHead = resetCmd["head"]?.jsonObject
        assertNotNull(resetHead, resetCmd.toString())
        assertEquals(0.0, resetHead["x"]?.jsonPrimitive?.doubleOrNull)
        assertEquals(1.5, resetHead["z"]?.jsonPrimitive?.doubleOrNull)
        assertEquals(0.0, resetHead["yaw"]?.jsonPrimitive?.doubleOrNull)
        assertEquals(0.0, resetHead["pitch"]?.jsonPrimitive?.doubleOrNull)
        val touches = commands().filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "touch" }
        assertEquals(
          listOf("down", "up"),
          touches.map { it["action"]?.jsonPrimitive?.contentOrNull },
        )
      } finally {
        ctx.cancel(null)
        channel.shutdownNow()
      }
    }

  @Test
  fun `SnapshotService saves, lists, screenshots, updates, loads, and deletes snapshots`() =
    withFakeDevice { device, grpc, _, _, lastRestoredDir ->
      val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      try {
        val snapshots =
          SnapshotServiceGrpc.newBlockingStub(channel).withCallCredentials(bearer("test-token"))

        // Initially empty.
        assertEquals(0, snapshots.listSnapshots(SnapshotFilter.getDefaultInstance()).snapshotsCount)

        // Reject invalid path traversal ID.
        val bad =
          snapshots.saveSnapshot(SnapshotPackage.newBuilder().setSnapshotId("../escape").build())
        assertFalse(bad.success)

        // Save snapshot.
        val saved =
          snapshots.saveSnapshot(SnapshotPackage.newBuilder().setSnapshotId("snap1").build())
        assertTrue(saved.success, saved.err.toStringUtf8())

        // List snapshots reports Loaded status and metadata.
        val list1 = snapshots.listSnapshots(SnapshotFilter.getDefaultInstance())
        assertEquals(1, list1.snapshotsCount)
        assertEquals("snap1", list1.getSnapshots(0).snapshotId)
        assertEquals(SnapshotDetails.LoadStatus.Loaded, list1.getSnapshots(0).status)
        assertTrue(list1.getSnapshots(0).size > 0L)
        assertEquals(1, list1.getSnapshots(0).details.rotation)

        // Screenshot returns saved PNG.
        val shot = snapshots.getScreenshot(SnapshotId.newBuilder().setSnapshotId("snap1").build())
        assertEquals(SnapshotScreenshotFile.Format.FORMAT_PNG, shot.format)
        assertTrue(FAKE_PNG_BYTES.contentEquals(shot.data.toByteArray()))

        // Update logical name and description.
        val updated =
          snapshots.updateSnapshot(
            SnapshotUpdateDescription.newBuilder()
              .setSnapshotId("snap1")
              .setLogicalName(StringValue.of("Logged In"))
              .setDescription(StringValue.of("After onboarding"))
              .build(),
          )
        assertEquals("Logged In", updated.details.logicalName)
        assertEquals("After onboarding", updated.details.description)

        // Load snapshot reboots from a private staging copy and cleans it up afterward.
        val restoredPrefs = File(device.config.dir, "restored_prefs.txt")
        val loaded =
          snapshots.loadSnapshot(SnapshotPackage.newBuilder().setSnapshotId("snap1").build())
        assertTrue(loaded.success, loaded.err.toStringUtf8())
        val restored = lastRestoredDir.get()
        assertNotNull(restored)
        assertTrue(
          restored.canonicalFile != File(device.config.dir, "snapshots/snap1/data").canonicalFile,
        )
        assertFalse(restored.exists(), "staging dir should be deleted after loadSnapshot")
        assertEquals("<map/>", restoredPrefs.readText())

        // A restoreError in the simulator's ready event fails loadSnapshot.
        val failMarker = File(device.config.dir, "fail_restore")
        failMarker.writeText("1")
        try {
          val failedRestore =
            snapshots.loadSnapshot(SnapshotPackage.newBuilder().setSnapshotId("snap1").build())
          assertFalse(failedRestore.success)
          assertTrue(
            "disk full" in failedRestore.err.toStringUtf8(),
            failedRestore.err.toStringUtf8(),
          )
        } finally {
          failMarker.delete()
        }

        // A snapshot saved for a different package is marked Incompatible and refused on load.
        val foreignDir = File(device.config.dir, "snapshots/foreign").apply { mkdirs() }
        File(foreignDir, "snapshot.json")
          .writeText(
            """{"id":"foreign","packageName":"com.other.app","logicalName":"Other","description":"","creationTimeSec":1,"rotation":0,"folded":false}""",
          )
        val allList =
          snapshots.listSnapshots(
            SnapshotFilter.newBuilder().setStatusFilter(SnapshotFilter.LoadStatus.All).build(),
          )
        assertEquals(
          SnapshotDetails.LoadStatus.Incompatible,
          allList.snapshotsList.first { it.snapshotId == "foreign" }.status,
        )
        val compatList =
          snapshots.listSnapshots(
            SnapshotFilter.newBuilder()
              .setStatusFilter(SnapshotFilter.LoadStatus.CompatibleOnly)
              .build(),
          )
        assertTrue(compatList.snapshotsList.none { it.snapshotId == "foreign" })
        val foreignLoad =
          snapshots.loadSnapshot(SnapshotPackage.newBuilder().setSnapshotId("foreign").build())
        assertFalse(foreignLoad.success)
        assertTrue(
          "com.other.app" in foreignLoad.err.toStringUtf8(),
          foreignLoad.err.toStringUtf8(),
        )

        // Concurrent deleteSnapshot while loadSnapshot is rebooting must not break restoration.
        val delayMarker = File(device.config.dir, "delay_restore")
        restoredPrefs.delete()
        lastRestoredDir.set(null)
        delayMarker.writeText("1")
        try {
          val loadResult = AtomicReference<SnapshotPackage?>()
          val loader = Thread {
            loadResult.set(
              snapshots.loadSnapshot(
                SnapshotPackage.newBuilder().setSnapshotId("snap1").build(),
              ),
            )
          }
            .apply { start() }
          // Wait until loadSnapshot has staged its copy and started the delayed reboot.
          val waitDeadline = System.currentTimeMillis() + 5_000
          while (lastRestoredDir.get() == null && System.currentTimeMillis() < waitDeadline) {
            Thread.sleep(10)
          }
          assertNotNull(lastRestoredDir.get())
          // Delete snap1 while the replacement simulator is still restoring.
          val deleted =
            snapshots.deleteSnapshot(SnapshotPackage.newBuilder().setSnapshotId("snap1").build())
          assertTrue(deleted.success)
          loader.join(10_000)
          val concurrentLoaded = loadResult.get()
          assertNotNull(concurrentLoaded)
          assertTrue(concurrentLoaded.success, concurrentLoaded.err.toStringUtf8())
          assertEquals("<map/>", restoredPrefs.readText())
          assertFalse(lastRestoredDir.get()!!.exists())
        } finally {
          delayMarker.delete()
        }

        // Delete remaining foreign snapshot cleanly.
        assertTrue(
          snapshots
            .deleteSnapshot(SnapshotPackage.newBuilder().setSnapshotId("foreign").build())
            .success,
        )
        assertEquals(0, snapshots.listSnapshots(SnapshotFilter.getDefaultInstance()).snapshotsCount)
        assertFailsWith<StatusRuntimeException> {
          snapshots.getScreenshot(SnapshotId.newBuilder().setSnapshotId("snap1").build())
        }
      } finally {
        channel.shutdownNow()
      }
    }

  @Test
  fun `injectRestoreDataProperty inserts and replaces restoreData JVM system property`() {
    val snapDir = File("/tmp/snapshots/snap1/data")
    val injected =
      VirtualDevice.injectRestoreDataProperty(
        listOf("/usr/bin/java", "-Xmx2g", "-Dcomposeai.simulator.restoreData=/old", "-cp", "a.jar"),
        snapDir,
      )
    assertEquals(
      listOf(
        "/usr/bin/java",
        "-Dcomposeai.simulator.restoreData=${snapDir.absolutePath}",
        "-Xmx2g",
        "-cp",
        "a.jar",
      ),
      injected,
    )
  }

  companion object {
    private val FAKE_PNG_BYTES =
      byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
  }
}

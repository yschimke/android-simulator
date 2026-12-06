package ee.schimke.composeai.cli.simulator.device

import com.android.emulator.control.AudioFormat
import com.android.emulator.control.AudioPacket
import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.MicrophoneState
import com.google.protobuf.ByteString
import com.google.protobuf.Empty
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.desktop.HostMicrophone
import io.grpc.CallCredentials
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.stub.ClientCallStreamObserver
import io.grpc.stub.ClientResponseObserver
import io.grpc.stub.StreamObserver
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EmulatorAudioTest {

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

  private fun pcm16(vararg samples: Short): ByteArray {
    val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    for (s in samples) buf.putShort(s)
    return buf.array()
  }

  @Test
  fun `EmulatorAudio converts channels, sample formats, and sample rates`() {
    // Stereo S16 -> Mono S16 downmix: (1000 + 3000)/2 = 2000, (-2000 + 2000)/2 = 0.
    val stereo = pcm16(1000, 3000, -2000, 2000)
    val downmixed =
      EmulatorAudio.pcm16ToFormat(
        stereo,
        srcRate = 48_000,
        srcChannels = 2,
        dstRate = 48_000,
        dstChannels = 1,
        dstFormat = AudioFormat.SampleFormat.AUD_FMT_S16,
      )
    val downShorts = ByteBuffer.wrap(downmixed).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    assertEquals(2, downShorts.remaining())
    assertEquals(2000.toShort(), downShorts.get(0))
    assertEquals(0.toShort(), downShorts.get(1))

    // Mono S16 -> Stereo U8 (0 -> 128, +16384 -> 192).
    val mono = pcm16(0, 16_384)
    val u8Stereo =
      EmulatorAudio.pcm16ToFormat(
        mono,
        srcRate = 44_100,
        srcChannels = 1,
        dstRate = 44_100,
        dstChannels = 2,
        dstFormat = AudioFormat.SampleFormat.AUD_FMT_U8,
      )
    assertEquals(4, u8Stereo.size)
    assertEquals(128, u8Stereo[0].toInt() and 0xFF)
    assertEquals(128, u8Stereo[1].toInt() and 0xFF)
    assertEquals(192, u8Stereo[2].toInt() and 0xFF)
    assertEquals(192, u8Stereo[3].toInt() and 0xFF)

    // Resample 48 kHz -> 24 kHz halves frame count.
    val fourFrames = pcm16(0, 1000, 2000, 3000)
    val halved =
      EmulatorAudio.pcm16ToFormat(
        fourFrames,
        srcRate = 48_000,
        srcChannels = 1,
        dstRate = 24_000,
        dstChannels = 1,
        dstFormat = AudioFormat.SampleFormat.AUD_FMT_S16,
      )
    assertEquals(4, halved.size)

    // U8 Stereo -> S16 Mono: (128, 128) -> 0; (192, 192) -> +16384.
    val decoded =
      EmulatorAudio.formatToPcm16Mono(
        byteArrayOf(128.toByte(), 128.toByte(), 192.toByte(), 192.toByte()),
        srcChannels = 2,
        srcFormat = AudioFormat.SampleFormat.AUD_FMT_U8,
      )
    val decShorts = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    assertEquals(2, decShorts.remaining())
    assertEquals(0.toShort(), decShorts.get(0))
    assertEquals(16_384.toShort(), decShorts.get(1))
  }

  @Test
  fun `gRPC streamAudio, injectAudio, and setMicrophoneState bridge simulator audio and mic`() {
    val dir = Files.createTempDirectory("emu-audio-test").toFile()
    val logFile = File(dir, "commands.jsonl")
    val script = File(dir, "fake_audio_sim.py")
    val samplePcmB64 = Base64.getEncoder().encodeToString(pcm16(1000, 3000, 5000, 7000))
    script.writeText(
      """
      import json, sys

      log_path = sys.argv[1]
      pcm_b64 = "$samplePcmB64"
      seq = 0
      sys.stdout.write(json.dumps({"event": "ready", "info": {"sdk": 35}}) + "\n")
      sys.stdout.flush()

      for raw in sys.stdin:
          raw = raw.strip()
          if not raw:
              continue
          msg = json.loads(raw)
          with open(log_path, "a") as f:
              f.write(json.dumps(msg) + "\n")
          req_id = msg.get("id")
          cmd = msg.get("cmd")
          res = {}
          if cmd == "audio" and msg.get("pull"):
              since = int(msg.get("sinceSeq", -1))
              if since < 0:
                  res = {"playing": True, "level": 0.5, "seq": 0, "sampleRate": 48000, "channels": 2}
              elif since == 0 and msg.get("pcm"):
                  seq = 1
                  res = {
                      "playing": True,
                      "level": 0.5,
                      "seq": seq,
                      "sampleRate": 48000,
                      "channels": 2,
                      "pcmBase64": pcm_b64,
                  }
              else:
                  res = {"playing": False, "level": 0.0, "seq": seq, "sampleRate": 48000, "channels": 2}
          elif cmd == "microphone":
              res = {"source": "live" if "samples" in msg else "silence"}
          sys.stdout.write(json.dumps({"id": req_id, "ok": True, "result": res}) + "\n")
          sys.stdout.flush()
      """
        .trimIndent(),
    )
    val micOpens = AtomicInteger(0)
    val micClosed = AtomicBoolean(false)
    var capturedOnSamples: ((ByteArray) -> Unit)? = null
    val fakeMic = HostMicrophone { onSamples, _ ->
      micOpens.incrementAndGet()
      capturedOnSamples = onSamples
      onSamples(pcm16(1234, 5678))
      AutoCloseable { micClosed.set(true) }
    }
    val config =
      VirtualDevice.Config(
        formFactor = ApkFormFactor.PHONE,
        sdk = 35,
        consolePort = freePort(),
        avdName = "Audio_Test_Device",
        dir = dir,
        systemApk = File(dir, "system.apk"),
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
      )
    val device =
      VirtualDevice(
        config = config,
        simulatorCommand = { listOf("python3", "-u", script.absolutePath, logFile.absolutePath) },
        onLine = {},
        log = {},
      )
    val grpc = EmulatorGrpc(device, freePort(), "audio-token", hostMicrophone = fakeMic).start()
    val channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
    try {
      device.start()
      device.simulator()
      val stub =
        EmulatorControllerGrpc.newBlockingStub(channel).withCallCredentials(bearer("audio-token"))
      val asyncStub =
        EmulatorControllerGrpc.newStub(channel).withCallCredentials(bearer("audio-token"))

      // 1. streamAudio pulls PCM from simulator and converts to requested Mono S16 @ 24 kHz.
      val receivedPackets = CopyOnWriteArrayList<AudioPacket>()
      val gotAudio = CountDownLatch(1)
      var audioCall: ClientCallStreamObserver<AudioFormat>? = null
      asyncStub.streamAudio(
        AudioFormat.newBuilder()
          .setSamplingRate(24_000)
          .setChannels(AudioFormat.Channels.Mono)
          .setFormat(AudioFormat.SampleFormat.AUD_FMT_S16)
          .build(),
        object : ClientResponseObserver<AudioFormat, AudioPacket> {
          override fun beforeStart(requestStream: ClientCallStreamObserver<AudioFormat>) {
            audioCall = requestStream
          }

          override fun onNext(value: AudioPacket) {
            receivedPackets += value
            gotAudio.countDown()
          }

          override fun onError(t: Throwable) = Unit

          override fun onCompleted() = Unit
        },
      )
      assertTrue(gotAudio.await(5, TimeUnit.SECONDS), "expected an AudioPacket from streamAudio")
      audioCall?.cancel("done", null)
      val first = receivedPackets.first()
      assertEquals(24_000L, first.format.samplingRate)
      assertEquals(AudioFormat.Channels.Mono, first.format.channels)
      assertEquals(AudioFormat.SampleFormat.AUD_FMT_S16, first.format.format)
      // 2 stereo frames @ 48 kHz -> 1 mono frame @ 24 kHz = 2 bytes.
      assertEquals(2, first.audio.size())

      // 2. injectAudio converts stereo S16 packets to mono PCM16, drains duration, then ends live.
      val injectStartMs = System.currentTimeMillis()
      val injectDone = CountDownLatch(1)
      val injectStream =
        asyncStub.injectAudio(
          object : StreamObserver<Empty> {
            override fun onNext(value: Empty) = Unit

            override fun onError(t: Throwable) = injectDone.countDown()

            override fun onCompleted() = injectDone.countDown()
          },
        )
      // 1600 stereo frames @ 16 kHz = 100 ms of audio.
      val hundredMsStereo = ShortArray(1600 * 2) { 1000 }
      injectStream.onNext(
        AudioPacket.newBuilder()
          .setFormat(
            AudioFormat.newBuilder()
              .setSamplingRate(16_000)
              .setChannels(AudioFormat.Channels.Stereo)
              .setFormat(AudioFormat.SampleFormat.AUD_FMT_S16),
          )
          .setAudio(ByteString.copyFrom(pcm16(*hundredMsStereo)))
          .build(),
      )
      injectStream.onCompleted()
      assertTrue(injectDone.await(5, TimeUnit.SECONDS))
      assertTrue(
        System.currentTimeMillis() - injectStartMs >= 80L,
        "expected injectAudio to wait for queued samples to drain before ending live feed",
      )

      // 3. setMicrophoneState(true) opens HostMicrophone and streams samples; false closes it and
      // drops any stale buffered callback chunks arriving after stop.
      stub.setMicrophoneState(MicrophoneState.newBuilder().setRealAudioEnabled(true).build())
      assertEquals(1, micOpens.get())
      stub.setMicrophoneState(MicrophoneState.newBuilder().setRealAudioEnabled(false).build())
      assertTrue(micClosed.get())
      capturedOnSamples?.invoke(pcm16(9999, 8888))

      val logged =
        logFile
          .readLines()
          .filter { it.isNotBlank() }
          .map { Json.parseToJsonElement(it) as JsonObject }
      assertTrue(
        logged.any {
          it["cmd"]?.jsonPrimitive?.contentOrNull == "microphone" &&
            it["rate"]?.jsonPrimitive?.intOrNull == 16_000 &&
            it["samples"]?.jsonObject?.get("base64")?.jsonPrimitive?.contentOrNull?.isNotEmpty() ==
              true
        },
        "expected injectAudio microphone sample command",
      )
      assertEquals(
        1,
        logged.count {
          it["cmd"]?.jsonPrimitive?.contentOrNull == "microphone" &&
            it["rate"]?.jsonPrimitive?.intOrNull == 48_000 &&
            it["samples"]?.jsonObject?.get("base64")?.jsonPrimitive?.contentOrNull?.isNotEmpty() ==
              true
        },
        "expected exactly one HostMicrophone sample command (stale post-stop chunk dropped)",
      )
      val micEvents = logged.filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "microphone" }
      assertEquals(false, micEvents.last()["live"]?.jsonPrimitive?.booleanOrNull)
      assertTrue(
        micEvents.count { it["live"]?.jsonPrimitive?.booleanOrNull == false } >= 2,
        "expected live=false after injectAudio and setMicrophoneState(false)",
      )
    } finally {
      channel.shutdownNow()
      grpc.close()
      device.stop()
      dir.deleteRecursively()
    }
  }

  @Test
  fun `injectAudio paces faster-than-real-time bursts to avoid overflowing the live ring`() {
    val dir = Files.createTempDirectory("emu-audio-pace-test").toFile()
    val logFile = File(dir, "commands.jsonl")
    val script = File(dir, "fake_sim.py")
    script.writeText(
      """
      import json, sys, time

      log_path = sys.argv[1]
      print(json.dumps({"event": "ready"}), flush=True)
      for raw in sys.stdin:
          raw = raw.strip()
          if not raw:
              continue
          msg = json.loads(raw)
          msg["_ts_ms"] = int(time.monotonic() * 1000)
          with open(log_path, "a", encoding="utf-8") as fh:
              fh.write(json.dumps(msg) + "\n")
          reply = {"ok": True, "result": {}}
          if msg.get("id") is not None:
              reply["id"] = msg["id"]
          print(json.dumps(reply), flush=True)
      """
        .trimIndent(),
    )
    val dummyApk = File(dir, "system.apk").apply { writeBytes(ByteArray(0)) }
    val config =
      VirtualDevice.Config(
        consolePort = 5556,
        avdName = "Audio_Pace_Phone",
        sdk = 35,
        formFactor = ApkFormFactor.PHONE,
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
        dir = dir,
        systemApk = dummyApk,
      )
    val device =
      VirtualDevice(
        config = config,
        simulatorCommand = { listOf("python3", "-u", script.absolutePath, logFile.absolutePath) },
        onLine = {},
        log = {},
      )
    // 100 ms ring headroom -> a 300 ms burst must be sliced (50 ms chunks) and paced >= 150 ms.
    val grpc =
      EmulatorGrpc(
        device,
        port = 0,
        token = "pace-token",
        micRingHeadroomNanos = 100_000_000L,
      )
    var activeChannel: io.grpc.ManagedChannel? = null
    try {
      device.start()
      device.simulator(10_000)
      grpc.start()
      activeChannel =
        ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      val asyncStub =
        EmulatorControllerGrpc.newStub(activeChannel).withCallCredentials(bearer("pace-token"))
      val done = CountDownLatch(1)
      val stream =
        asyncStub.injectAudio(
          object : StreamObserver<Empty> {
            override fun onNext(value: Empty) = Unit

            override fun onError(t: Throwable) = done.countDown()

            override fun onCompleted() = done.countDown()
          },
        )
      // 4800 mono frames @ 16 kHz = 300 ms in one burst.
      val burst = ShortArray(4800) { 500 }
      stream.onNext(
        AudioPacket.newBuilder()
          .setFormat(
            AudioFormat.newBuilder()
              .setSamplingRate(16_000)
              .setChannels(AudioFormat.Channels.Mono)
              .setFormat(AudioFormat.SampleFormat.AUD_FMT_S16),
          )
          .setAudio(ByteString.copyFrom(pcm16(*burst)))
          .build(),
      )
      stream.onCompleted()
      assertTrue(done.await(5, TimeUnit.SECONDS))

      val sampleCmds =
        logFile
          .readLines()
          .filter { it.isNotBlank() }
          .map { Json.parseToJsonElement(it) as JsonObject }
          .filter {
            it["cmd"]?.jsonPrimitive?.contentOrNull == "microphone" && it["samples"] != null
          }
      assertTrue(sampleCmds.size >= 6, "expected >=6 paced slices, got ${sampleCmds.size}")
      val firstTs = sampleCmds.first()["_ts_ms"]!!.jsonPrimitive.content.toLong()
      val lastTs = sampleCmds.last()["_ts_ms"]!!.jsonPrimitive.content.toLong()
      assertTrue(
        lastTs - firstTs >= 150L,
        "expected burst delivery to be paced across >=150ms (was ${lastTs - firstTs}ms)",
      )
    } finally {
      activeChannel?.shutdownNow()
      grpc.close()
      device.stop()
      dir.deleteRecursively()
    }
  }

  @Test
  fun `injectAudio stops paced delivery promptly when the client cancels the RPC`() {
    val dir = Files.createTempDirectory("emu-audio-cancel-test").toFile()
    val logFile = File(dir, "commands.jsonl")
    val script = File(dir, "fake_sim.py")
    script.writeText(
      """
      import json, sys, time

      log_path = sys.argv[1]
      print(json.dumps({"event": "ready"}), flush=True)
      for raw in sys.stdin:
          raw = raw.strip()
          if not raw:
              continue
          msg = json.loads(raw)
          msg["_ts_ms"] = int(time.monotonic() * 1000)
          with open(log_path, "a", encoding="utf-8") as fh:
              fh.write(json.dumps(msg) + "\n")
          reply = {"ok": True, "result": {}}
          if msg.get("id") is not None:
              reply["id"] = msg["id"]
          print(json.dumps(reply), flush=True)
      """
        .trimIndent(),
    )
    val dummyApk = File(dir, "system.apk").apply { writeBytes(ByteArray(0)) }
    val config =
      VirtualDevice.Config(
        consolePort = 5558,
        avdName = "Audio_Cancel_Phone",
        sdk = 35,
        formFactor = ApkFormFactor.PHONE,
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
        dir = dir,
        systemApk = dummyApk,
      )
    val device =
      VirtualDevice(
        config = config,
        simulatorCommand = { listOf("python3", "-u", script.absolutePath, logFile.absolutePath) },
        onLine = {},
        log = {},
      )
    val grpc =
      EmulatorGrpc(
        device,
        port = 0,
        token = "cancel-token",
        micRingHeadroomNanos = 100_000_000L,
      )
    var activeChannel: io.grpc.ManagedChannel? = null
    try {
      device.start()
      device.simulator(10_000)
      grpc.start()
      activeChannel =
        ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port).usePlaintext().build()
      val asyncStub =
        EmulatorControllerGrpc.newStub(activeChannel).withCallCredentials(bearer("cancel-token"))
      var requestStream: ClientCallStreamObserver<AudioPacket>? = null
      val done = CountDownLatch(1)
      val stream =
        asyncStub.injectAudio(
          object : ClientResponseObserver<AudioPacket, Empty> {
            override fun beforeStart(stream: ClientCallStreamObserver<AudioPacket>) {
              requestStream = stream
            }

            override fun onNext(value: Empty) = Unit

            override fun onError(t: Throwable) = done.countDown()

            override fun onCompleted() = done.countDown()
          },
        )
      // 80,000 mono frames @ 16 kHz = 5 seconds of audio (100 paced 50 ms slices).
      val fiveSecondBurst = ShortArray(80_000) { 400 }
      stream.onNext(
        AudioPacket.newBuilder()
          .setFormat(
            AudioFormat.newBuilder()
              .setSamplingRate(16_000)
              .setChannels(AudioFormat.Channels.Mono)
              .setFormat(AudioFormat.SampleFormat.AUD_FMT_S16),
          )
          .setAudio(ByteString.copyFrom(pcm16(*fiveSecondBurst)))
          .build(),
      )
      // Wait until at least one microphone slice reaches the simulator, then cancel the RPC.
      fun readMicEvents(): List<JsonObject> =
        if (!logFile.exists()) emptyList()
        else
          logFile
            .readLines()
            .filter { it.isNotBlank() }
            .mapNotNull { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            .filter { it["cmd"]?.jsonPrimitive?.contentOrNull == "microphone" }

      val firstSliceDeadline = System.currentTimeMillis() + 5_000
      while (System.currentTimeMillis() < firstSliceDeadline) {
        if (readMicEvents().any { it["samples"] != null }) break
        Thread.sleep(15)
      }
      val cancelMs = System.currentTimeMillis()
      requestStream!!.cancel("client cancelled", null)
      assertTrue(done.await(5, TimeUnit.SECONDS))

      // Wait until onError finishes endLiveMicrophone() (`live=false`).
      val endDeadline = System.currentTimeMillis() + 3_000
      while (System.currentTimeMillis() < endDeadline) {
        if (readMicEvents().any { it["live"]?.jsonPrimitive?.booleanOrNull == false }) break
        Thread.sleep(20)
      }
      val cancelElapsedMs = System.currentTimeMillis() - cancelMs
      assertTrue(
        cancelElapsedMs < 1_500L,
        "expected cancelled injectAudio to stop promptly after cancel (took ${cancelElapsedMs}ms)",
      )
      val events = readMicEvents()
      val sampleCount = events.count { it["samples"] != null }
      assertTrue(
        sampleCount in 1..25,
        "expected partial delivery stopped promptly on cancel, got $sampleCount slices",
      )
      assertEquals(false, events.last()["live"]?.jsonPrimitive?.booleanOrNull)
    } finally {
      activeChannel?.shutdownNow()
      grpc.close()
      device.stop()
      dir.deleteRecursively()
    }
  }
}

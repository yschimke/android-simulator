package ee.schimke.composeai.cli.simulator.device

import com.android.emulator.control.AudioFormat
import kotlin.math.roundToInt

/**
 * PCM format conversion between the simulator's internal 16-bit little-endian PCM
 * (`HostAudio.pullStream` / `VirtualMicrophone`) and the Android Emulator gRPC `AudioFormat`
 * (`AUD_FMT_S16` / `AUD_FMT_U8`, `Mono` / `Stereo`, arbitrary sample rate).
 */
internal object EmulatorAudio {

  const val DEFAULT_OUTPUT_RATE = 44_100
  const val DEFAULT_INPUT_RATE = 48_000

  /**
   * Converts 16-bit little-endian PCM at [srcRate] / [srcChannels] to the requested gRPC [dstRate]
   * / [dstChannels] / [dstFormat].
   */
  fun pcm16ToFormat(
    src: ByteArray,
    srcRate: Int,
    srcChannels: Int,
    dstRate: Int,
    dstChannels: Int,
    dstFormat: AudioFormat.SampleFormat,
  ): ByteArray {
    val inCh = if (srcChannels <= 1) 1 else 2
    val outCh = if (dstChannels <= 1) 1 else 2
    val inRate = if (srcRate > 0) srcRate else DEFAULT_OUTPUT_RATE
    val outRate = if (dstRate > 0) dstRate else inRate
    val bytesPerInFrame = inCh * 2
    val inFrames = src.size / bytesPerInFrame
    if (inFrames == 0) return ByteArray(0)

    // Fast path: identical format.
    if (inRate == outRate && inCh == outCh && dstFormat == AudioFormat.SampleFormat.AUD_FMT_S16) {
      val exactBytes = inFrames * bytesPerInFrame
      return if (exactBytes == src.size) src else src.copyOf(exactBytes)
    }

    // 1. Decode interleaved 16-bit LE samples and convert channel layout.
    val chSamples = ShortArray(inFrames * outCh)
    for (f in 0 until inFrames) {
      val base = f * bytesPerInFrame
      if (inCh == 1 && outCh == 1) {
        chSamples[f] = readS16Le(src, base)
      } else if (inCh == 1 && outCh == 2) {
        val m = readS16Le(src, base)
        chSamples[f * 2] = m
        chSamples[f * 2 + 1] = m
      } else if (inCh == 2 && outCh == 1) {
        val l = readS16Le(src, base).toInt()
        val r = readS16Le(src, base + 2).toInt()
        chSamples[f] = ((l + r) / 2).toShort()
      } else {
        chSamples[f * 2] = readS16Le(src, base)
        chSamples[f * 2 + 1] = readS16Le(src, base + 2)
      }
    }

    // 2. Resample linearly if sample rate differs.
    val resampled =
      if (inRate == outRate) {
        chSamples
      } else {
        val outFrames = maxOf(1, ((inFrames.toLong() * outRate) / inRate).toInt())
        val out = ShortArray(outFrames * outCh)
        val ratio = inRate.toDouble() / outRate.toDouble()
        for (f in 0 until outFrames) {
          val pos = f * ratio
          val i0 = pos.toInt().coerceIn(0, inFrames - 1)
          val i1 = (i0 + 1).coerceAtMost(inFrames - 1)
          val frac = pos - i0
          for (c in 0 until outCh) {
            val s0 = chSamples[i0 * outCh + c].toInt()
            val s1 = chSamples[i1 * outCh + c].toInt()
            val sample = (s0 + (s1 - s0) * frac).roundToInt().coerceIn(-32768, 32767)
            out[f * outCh + c] = sample.toShort()
          }
        }
        out
      }

    // 3. Encode to target sample format.
    return when (dstFormat) {
      AudioFormat.SampleFormat.AUD_FMT_U8 -> {
        val out = ByteArray(resampled.size)
        for (i in resampled.indices) {
          out[i] = (((resampled[i].toInt() shr 8) + 128) and 0xFF).toByte()
        }
        out
      }
      else -> {
        val out = ByteArray(resampled.size * 2)
        for (i in resampled.indices) {
          val v = resampled[i].toInt()
          out[i * 2] = (v and 0xFF).toByte()
          out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        out
      }
    }
  }

  /**
   * Converts incoming gRPC `AudioPacket` bytes ([srcFormat], [srcChannels]) to 16-bit little-endian
   * mono PCM suitable for `VirtualMicrophone`.
   */
  fun formatToPcm16Mono(
    src: ByteArray,
    srcChannels: Int,
    srcFormat: AudioFormat.SampleFormat,
  ): ByteArray {
    val ch = if (srcChannels <= 1) 1 else 2
    val bytesPerSample = if (srcFormat == AudioFormat.SampleFormat.AUD_FMT_U8) 1 else 2
    val bytesPerFrame = ch * bytesPerSample
    val frames = src.size / bytesPerFrame
    if (frames == 0) return ByteArray(0)

    if (ch == 1 && srcFormat != AudioFormat.SampleFormat.AUD_FMT_U8) {
      val exactBytes = frames * 2
      return if (exactBytes == src.size) src else src.copyOf(exactBytes)
    }

    val out = ByteArray(frames * 2)
    for (f in 0 until frames) {
      val base = f * bytesPerFrame
      val sample: Int =
        if (srcFormat == AudioFormat.SampleFormat.AUD_FMT_U8) {
          if (ch == 1) {
            ((src[base].toInt() and 0xFF) - 128) shl 8
          } else {
            val l = ((src[base].toInt() and 0xFF) - 128) shl 8
            val r = ((src[base + 1].toInt() and 0xFF) - 128) shl 8
            (l + r) / 2
          }
        } else {
          val l = readS16Le(src, base).toInt()
          val r = readS16Le(src, base + 2).toInt()
          (l + r) / 2
        }
      val clamped = sample.coerceIn(-32768, 32767)
      out[f * 2] = (clamped and 0xFF).toByte()
      out[f * 2 + 1] = ((clamped ushr 8) and 0xFF).toByte()
    }
    return out
  }

  private fun readS16Le(bytes: ByteArray, offset: Int): Short =
    ((bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)).toShort()
}

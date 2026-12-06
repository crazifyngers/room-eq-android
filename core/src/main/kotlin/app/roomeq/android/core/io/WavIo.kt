package app.roomeq.android.core.io

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

enum class WavFormat { PCM16, PCM24, FLOAT32 }

/** Decoded WAV: [channels] arrays of samples in -1..1 (float WAV values pass through unchanged). */
class WavData(val sampleRate: Int, val channels: List<DoubleArray>) {
    val frames: Int get() = channels.firstOrNull()?.size ?: 0
}

/** Minimal RIFF/WAVE reader and writer (mono or multichannel; PCM 16/24/32 and float32 on read). */
object WavIo {
    /** Encode mono (or interleave-free single channel) [samples]. Values are clipped to [-1, 1] for PCM formats. */
    fun encode(samples: DoubleArray, sampleRate: Int, format: WavFormat = WavFormat.PCM24): ByteArray {
        val bytesPer = when (format) { WavFormat.PCM16 -> 2; WavFormat.PCM24 -> 3; WavFormat.FLOAT32 -> 4 }
        val dataLen = samples.size * bytesPer
        val float = format == WavFormat.FLOAT32
        val fmtExtra = if (float) 12 else 0 // fact chunk for non-PCM
        val total = 4 + 8 + 16 + (if (float) 12 else 0) + 8 + dataLen + (dataLen and 1)
        val bb = ByteBuffer.allocate(8 + total).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()); bb.putInt(total); bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray()); bb.putInt(16)
        bb.putShort(if (float) 3 else 1); bb.putShort(1); bb.putInt(sampleRate)
        bb.putInt(sampleRate * bytesPer); bb.putShort(bytesPer.toShort()); bb.putShort((bytesPer * 8).toShort())
        if (float) { bb.put("fact".toByteArray()); bb.putInt(4); bb.putInt(samples.size) }
        bb.put("data".toByteArray()); bb.putInt(dataLen)
        for (s in samples) {
            when (format) {
                WavFormat.PCM16 -> bb.putShort((s.coerceIn(-1.0, 1.0) * 32767.0).roundToLong().toShort())
                WavFormat.PCM24 -> {
                    val v = (s.coerceIn(-1.0, 1.0) * 8388607.0).roundToLong().toInt()
                    bb.put(v.toByte()); bb.put((v shr 8).toByte()); bb.put((v shr 16).toByte())
                }
                WavFormat.FLOAT32 -> bb.putFloat(s.toFloat())
            }
        }
        if (dataLen and 1 == 1) bb.put(0)
        check(fmtExtra >= 0)
        return bb.array()
    }

    fun write(file: File, samples: DoubleArray, sampleRate: Int, format: WavFormat = WavFormat.PCM24) =
        file.writeBytes(encode(samples, sampleRate, format))

    fun decode(bytes: ByteArray): WavData {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 12 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a RIFF/WAVE file" }
        var pos = 12
        var tag = 1; var ch = 1; var rate = 0; var bits = 16
        var dataStart = -1; var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4); val len = bb.getInt(pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    tag = bb.getShort(body).toInt() and 0xffff; ch = bb.getShort(body + 2).toInt()
                    rate = bb.getInt(body + 4); bits = bb.getShort(body + 14).toInt()
                    if (tag == 0xFFFE && len >= 26) tag = bb.getShort(body + 24).toInt() and 0xffff
                }
                "data" -> { dataStart = body; dataLen = minOf(len.toLong() and 0xffffffffL, (bytes.size - body).toLong()).toInt() }
            }
            if (dataStart >= 0) break
            pos = body + len + (len and 1)
        }
        require(dataStart >= 0) { "no data chunk" }
        val bps = bits / 8
        val frames = dataLen / (bps * ch)
        val out = List(ch) { DoubleArray(frames) }
        var p = dataStart
        for (i in 0 until frames) for (c in 0 until ch) {
            out[c][i] = when {
                tag == 3 && bits == 32 -> bb.getFloat(p).toDouble()
                tag == 3 && bits == 64 -> bb.getDouble(p)
                bits == 16 -> bb.getShort(p) / 32768.0
                bits == 24 -> (((bytes[p].toInt() and 0xff) or ((bytes[p + 1].toInt() and 0xff) shl 8) or (bytes[p + 2].toInt() shl 16))) / 8388608.0
                bits == 32 -> bb.getInt(p) / 2147483648.0
                else -> throw IllegalArgumentException("unsupported WAV format tag=$tag bits=$bits")
            }
            p += bps
        }
        require(rate > 0) { "WAV has no fmt chunk" }
        return WavData(rate, out)
    }
}

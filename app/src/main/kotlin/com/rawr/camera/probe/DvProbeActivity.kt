package com.rawr.camera.probe

import android.app.Activity
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import kotlin.math.pow

/**
 * Rawr 17U fork, TEST BUILD ONLY: Dolby Vision encoder probe (started with adb, never shown to users).
 * Feeds 3 s of a synthetic 10-bit HDR test card (P010, BT.2020) to the hardware Dolby Vision encoder
 * (video/dolby-vision, c2.qti.dv.encoder) as HLG and as PQ, logs what the encoder accepts and returns (its vendor
 * parameters, output format, NAL types: 62 = Dolby Vision RPU), and writes each result as .mp4 (MediaMuxer) and raw
 * .hevc to the app's files (Android/data/<package>/files/dvprobe). Tag RawrDvProbe.
 */
class DvProbeActivity : Activity() {
    private val dir by lazy {
        File(getExternalFilesDir(null), "dvprobe").apply { mkdirs() }
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        runCatching { File(dir, "probe.txt").appendText(line + "\n") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            runCatching { File(dir, "probe.txt").delete() }
            log("DVPROBE start")
            for (info in MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos) {
                if (!info.isEncoder) continue
                for (type in info.supportedTypes) if (type.contains("dolby", true) || info.name.contains("dv", true))
                    log("DVPROBE codec ${info.name} type=$type profiles=" +
                        info.getCapabilitiesForType(type).profileLevels.joinToString { "${it.profile}/${it.level}" })
            }
            for (variant in listOf(Variant.Hlg, Variant.Pq)) {
                for (config in 0..1) runCatching { encode(variant, config) }
                    .onFailure { log("DVPROBE ${variant.name} config=$config error=${it.javaClass.simpleName}: ${it.message}") }
            }
            log("DVPROBE done")
            runOnUiThread { finish() }
        }.start()
    }

    private enum class Variant(val transfer: Int) { Hlg(MediaFormat.COLOR_TRANSFER_HLG), Pq(MediaFormat.COLOR_TRANSFER_ST2084) }

    /**
     * config 0: profile DvheSt with the colour keys only; 1: the same plus a level (UHD 30).
     */
    private fun encode(variant: Variant, config: Int) {
        val width = 1920
        val height = 1080
        val fps = 30
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION)
        log("DVPROBE ${variant.name} config=$config encoder=${codec.name} vendorParams=" +
            runCatching { codec.supportedVendorParameters.joinToString(",") }.getOrDefault("?"))
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010)
            setInteger(MediaFormat.KEY_BIT_RATE, 40_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt)
            if (config >= 1) setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelUhd30)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, variant.transfer)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        log("DVPROBE ${variant.name} config=$config configured input=${codec.inputFormat}")
        codec.start()
        val base = "dv_${variant.name.lowercase()}_c$config"
        val raw = FileOutputStream(File(dir, "$base.hevc"))
        var muxer: MediaMuxer? = null
        var track = -1
        val nalCounts = sortedMapOf<Int, Int>()
        val frames = fps * 3
        var sent = 0
        var done = false
        val info = MediaCodec.BufferInfo()
        val t0 = System.nanoTime()
        while (!done && System.nanoTime() - t0 < 90_000_000_000L) {
            if (sent <= frames) {
                val index = codec.dequeueInputBuffer(5_000)
                if (index >= 0) {
                    if (sent == frames) {
                        codec.queueInputBuffer(index, 0, 0, sent * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        val image = codec.getInputImage(index)
                        var size = width * height * 3
                        if (image != null) {
                            fill(image, variant, sent)
                            size = image.planes[0].rowStride * height + image.planes[1].rowStride * height / 2
                        }
                        codec.queueInputBuffer(index, 0, size, sent * 1_000_000L / fps, 0)
                    }
                    sent++
                }
            }
            val out = codec.dequeueOutputBuffer(info, 5_000)
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val of = codec.outputFormat
                log("DVPROBE ${variant.name} config=$config outputFormat=$of")
                muxer = runCatching {
                    MediaMuxer(File(dir, "$base.mp4").path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also {
                        track = it.addTrack(of)
                        it.start()
                    }
                }.onFailure { log("DVPROBE ${variant.name} config=$config muxer=${it.javaClass.simpleName}: ${it.message}") }
                    .getOrNull()
            } else if (out >= 0) {
                val buffer = codec.getOutputBuffer(out)!!
                val bytes = ByteArray(info.size)
                buffer.position(info.offset)
                buffer.get(bytes)
                raw.write(bytes)
                countNals(bytes, nalCounts)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && muxer != null && info.size > 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    runCatching { muxer?.writeSampleData(track, buffer, info) }
                }
                codec.releaseOutputBuffer(out, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
            }
        }
        raw.close()
        runCatching { muxer?.stop(); muxer?.release() }
        codec.stop()
        codec.release()
        log("DVPROBE ${variant.name} config=$config frames=$sent done=$done nalTypes=$nalCounts (62 = Dolby Vision RPU)")
    }

    private fun countNals(bytes: ByteArray, counts: MutableMap<Int, Int>) {
        var i = 0
        while (i + 3 < bytes.size) {
            if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 &&
                (bytes[i + 2].toInt() == 1 || (bytes[i + 2].toInt() == 0 && bytes[i + 3].toInt() == 1))) {
                val start = if (bytes[i + 2].toInt() == 1) i + 3 else i + 4
                if (start < bytes.size) {
                    val type = (bytes[start].toInt() shr 1) and 63
                    counts[type] = (counts[type] ?: 0) + 1
                }
                i = start
            } else i++
        }
    }

    /**
     * A moving HDR test card in 10-bit BT.2020 limited range: a grey ramp from black to the brightest code across the
     * top half, colour bars below, a bright square crossing the frame. Codes come straight from the [variant]'s curve.
     */
    private fun fill(image: android.media.Image, variant: Variant, frame: Int) {
        val w = image.width
        val h = image.height
        val y = image.planes[0]
        val uv = image.planes[1]
        val yRow = y.rowStride
        val yPix = y.pixelStride
        val yBuf = y.buffer
        val square = (frame * 20) % w
        for (row in 0 until h) {
            for (col in 0 until w) {
                val signal: Double = when {
                    col in square until square + 120 && row in h / 2 - 60 until h / 2 + 60 -> 1.0
                    row < h / 2 -> col.toDouble() / (w - 1)
                    else -> 0.5
                }
                val code = (64 + 876 * signal.coerceIn(0.0, 1.0)).toInt().coerceIn(0, 1023) shl 6
                val at = row * yRow + col * yPix
                yBuf.put(at, (code and 0xFF).toByte())
                yBuf.put(at + 1, (code shr 8).toByte())
            }
        }
        // Chroma: neutral on top, a few colour bars below (P010: interleaved Cb Cr, 16-bit each).
        val uvBuf = uv.buffer
        val uvRow = uv.rowStride
        val uvPix = uv.pixelStride
        for (row in 0 until h / 2) for (col in 0 until w / 2) {
            val bar = (col * 6) / (w / 2)
            val (cb, cr) = if (row < h / 4) 512 to 512 else when (bar) {
                0 -> 400 to 800; 1 -> 800 to 400; 2 -> 300 to 300; 3 -> 700 to 700; 4 -> 512 to 900; else -> 900 to 512
            }
            val at = row * uvRow + col * uvPix
            if (at + 3 < uvBuf.capacity()) {
                uvBuf.put(at, ((cb shl 6) and 0xFF).toByte()); uvBuf.put(at + 1, ((cb shl 6) shr 8).toByte())
                uvBuf.put(at + 2, ((cr shl 6) and 0xFF).toByte()); uvBuf.put(at + 3, ((cr shl 6) shr 8).toByte())
            }
        }
        if (variant == Variant.Pq && frame == 0) log("DVPROBE pq code for 1000 nits=" + pq(1000.0) + " 203 nits=" + pq(203.0))
    }

    private fun pq(nits: Double): Double {
        val m1 = 2610.0 / 16384; val m2 = 2523.0 / 4096 * 128; val c1 = 3424.0 / 4096
        val c2 = 2413.0 / 4096 * 32; val c3 = 2392.0 / 4096 * 32
        val y = (nits / 10000).pow(m1)
        return ((c1 + c2 * y) / (1 + c3 * y)).pow(m2)
    }

    companion object { private const val TAG = "RawrDvProbe" }
}

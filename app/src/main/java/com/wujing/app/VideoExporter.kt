package com.wujing.app

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer

/**
 * 把合成后的帧序列编码为 H.264 MP4，并尽量保留原视频对应区间的音轨。
 *
 * 视频轨由 MediaCodec 编码；音轨由 MediaExtractor 直接复制采样，不重新编码，
 * 因此原声不会丢失。音轨缺失或读取失败时只导出画面。
 */
class VideoExporter(private val context: Context) {

    private class AudioSource(val extractor: MediaExtractor, val format: MediaFormat)

    fun export(
        count: Int,
        fps: Float,
        out: File,
        srcUri: Uri?,
        startUs: Long,
        endUs: Long,
        includeAudio: Boolean = true,
        bitrate: Int = 6_000_000,
        provider: (Int) -> Bitmap,
        checkActive: () -> Unit = {},
        onProgress: (Float) -> Unit
    ) {
        require(count > 0) { "没有可导出的帧" }
        out.parentFile?.mkdirs()

        // 以第一帧实际尺寸为准，避免合成阶段已限幅却被编码器重新放大。
        var first: Bitmap? = null
        var firstConsumed = false
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var audio: AudioSource? = null
        var started = false
        var completed = false

        try {
            first = provider(0)
            val w = first.width and 1.inv()
            val h = first.height and 1.inv()
            require(w > 0 && h > 0) { "导出尺寸无效" }

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.toInt().coerceAtLeast(1))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = enc
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()

            val mx = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx
            audio = if (includeAudio) srcUri?.let { prepareAudio(it, startUs, endUs) } else null
            var audioTrack = -1
            var videoTrack = -1
            if (audio != null) {
                audioTrack = try { mx.addTrack(audio.format) } catch (_: Exception) { -1 }
            }

            val info = MediaCodec.BufferInfo()
            val frameSize = w * h * 3 / 2
            val yuv = ByteArray(frameSize)

            fun drain(): Boolean {
                while (true) {
                    val idx = enc.dequeueOutputBuffer(info, 10_000)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) return false
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!started) {
                            videoTrack = mx.addTrack(enc.outputFormat)
                            mx.start()
                            started = true
                        }
                        continue
                    }
                    if (idx >= 0) {
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val buf = enc.getOutputBuffer(idx)
                        if (!isConfig && buf != null && info.size > 0 && started && videoTrack >= 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            mx.writeSampleData(videoTrack, buf, info)
                        }
                        enc.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                    }
                }
            }

            for (i in 0 until count) {
                checkActive()
                val src = if (i == 0) {
                    firstConsumed = true
                    first
                } else {
                    provider(i)
                }
                var bmp: Bitmap = src
                val queueSize: Int
                val inIdx: Int
                try {
                    bmp = if (src.width == w && src.height == h) src
                    else Bitmap.createScaledBitmap(src, w, h, true)
                    var idx = -1
                    val inputDeadline = System.nanoTime() + 15_000_000_000L
                    while (idx < 0) {
                        checkActive()
                        if (System.nanoTime() > inputDeadline) throw IllegalStateException("编码器超时")
                        idx = enc.dequeueInputBuffer(10_000)
                        if (idx < 0) {
                            drain()
                            Thread.sleep(5)
                        }
                    }
                    inIdx = idx
                    // 优先走 Image 接口：它按编码器实际平面布局（平面或半平面）写入。
                    // 直接手写 I420 字节会被部分硬件编码器当作 NV12 解读，导致色度错位。
                    val image = enc.getInputImage(inIdx)
                    if (image != null) {
                        try {
                            fillImage(image, bmp, w, h)
                            var cap = frameSize
                            for (p in image.planes) {
                                cap = maxOf(cap, p.buffer.capacity())
                            }
                            queueSize = cap
                        } finally {
                            image.close()
                        }
                    } else {
                        val buf = enc.getInputBuffer(inIdx)
                            ?: throw IllegalStateException("编码器未提供输入缓冲")
                        buf.clear()
                        argbToI420(bmp, w, h, yuv)
                        require(buf.remaining() >= frameSize) { "编码器输入缓冲不足" }
                        buf.put(yuv, 0, frameSize)
                        queueSize = frameSize
                    }
                } finally {
                    // 必须写完像素后再回收，否则会读到已回收的位图。
                    if (bmp !== src && !bmp.isRecycled) bmp.recycle()
                    if (!src.isRecycled) src.recycle()
                }
                val ptsUs = (i * 1_000_000L / fps.coerceAtLeast(1f)).toLong()
                enc.queueInputBuffer(inIdx, 0, queueSize, ptsUs, 0)
                drain()
                onProgress((i + 1).toFloat() / count)
            }

            var eosQueued = false
            var eos = false
            val eosDeadline = System.nanoTime() + 15_000_000_000L
            while (!eos) {
                checkActive()
                if (System.nanoTime() > eosDeadline) throw IllegalStateException("编码器超时")
                if (!eosQueued) {
                    val inIdx = enc.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        enc.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    }
                }
                eos = drain()
                if (!eos) Thread.sleep(5)
            }

            if (audio != null && audioTrack >= 0 && started) {
                copyAudio(audio.extractor, audio.format, audioTrack, mx, startUs, endUs, checkActive)
            }
            if (started) {
                // 正常路径上必须暴露 stop() 异常，防止把写入失败/无 moov 的损坏 MP4 报成成功。
                mx.stop()
                completed = true
            }
        } finally {
            if (!firstConsumed && first != null && !first.isRecycled) first.recycle()
            encoder?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            audio?.extractor?.let { runCatching { it.release() } }
            muxer?.let {
                if (started && !completed) {
                    runCatching { it.stop() }
                }
                runCatching { it.release() }
            }
        }

        if (!out.exists() || out.length() == 0L) {
            throw IllegalStateException("导出文件写入失败")
        }
    }

    private fun prepareAudio(uri: Uri, startUs: Long, endUs: Long): AudioSource? {
        var ex: MediaExtractor? = null
        return try {
            ex = MediaExtractor()
            ex.setDataSource(context, uri, null)
            var found: MediaFormat? = null
            var index = -1
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    index = i
                    found = f
                    break
                }
            }
            if (index < 0 || found == null) {
                ex.release()
                return null
            }
            ex.selectTrack(index)
            // 先确认裁剪区间内确实存在至少一个音频采样，防止加入空音轨导致 muxer.stop() 崩溃。
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var hasSample = false
            while (true) {
                val t = ex.sampleTime
                if (t < 0 || t > endUs) break
                if (t >= startUs) {
                    hasSample = true
                    break
                }
                if (!ex.advance()) break
            }
            if (!hasSample) {
                ex.release()
                null
            } else {
                AudioSource(ex, found)
            }
        } catch (_: Exception) {
            try { ex?.release() } catch (_: Exception) {}
            null
        }
    }

    private fun copyAudio(
        extractor: MediaExtractor, format: MediaFormat, track: Int, muxer: MediaMuxer,
        startUs: Long, endUs: Long, checkActive: () -> Unit
    ) {
        try {
            val info = MediaCodec.BufferInfo()
            val maxSize = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                maxOf(1 shl 20, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            } else {
                1 shl 20
            }
            val buf = ByteBuffer.allocate(maxSize)
            var lastPts = -1L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            while (true) {
                checkActive()
                val t = extractor.sampleTime
                if (t < 0 || t > endUs) break
                info.offset = 0
                info.size = extractor.readSampleData(buf, 0)
                if (info.size < 0) break
                if (t >= startUs) {
                    val pts = t - startUs
                    if (pts > lastPts) {
                        lastPts = pts
                        info.presentationTimeUs = pts
                        info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        muxer.writeSampleData(track, buf, info)
                    }
                }
                if (!extractor.advance()) break
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Wujing", "音轨复制跳过：${e.message}")
        }
    }

    /**
     * 按 Image 描述的实际平面布局写入 YUV420。
     *
     * 平面式（I420）时 U/V 各自独立、pixelStride=1；半平面式（NV12）时
     * U/V 共用同一缓冲、pixelStride=2。用绝对下标写入可同时兼容两种布局。
     */
    private fun fillImage(image: Image, bmp: Bitmap, w: Int, h: Int) {
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        val uRow = uPlane.rowStride
        val uPix = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPix = vPlane.pixelStride

        for (j in 0 until h) {
            val rowBase = j * w
            for (i in 0 until w) {
                val c = px[rowBase + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yBuf.put(j * yRow + i * yPix, y.coerceIn(0, 255).toByte())
                if (j % 2 == 0 && i % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val cy = j / 2
                    val cx = i / 2
                    uBuf.put(cy * uRow + cx * uPix, u.coerceIn(0, 255).toByte())
                    vBuf.put(cy * vRow + cx * vPix, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }

    /** ARGB 转 I420（YUV420 平面：先 Y，再 U，再 V）。仅在拿不到 Image 时使用。 */
    private fun argbToI420(bmp: Bitmap, w: Int, h: Int, out: ByteArray) {
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val frameSize = w * h
        val uvSize = frameSize / 4
        var uIdx = frameSize
        var vIdx = frameSize + uvSize
        for (j in 0 until h) {
            for (i in 0 until w) {
                val c = px[j * w + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[j * w + i] = y.coerceIn(0, 255).toByte()
                if (j % 2 == 0 && i % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    out[uIdx++] = u.coerceIn(0, 255).toByte()
                    out[vIdx++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
    }
}

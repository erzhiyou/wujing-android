package com.wujing.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri

data class VideoInfo(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
    val sourceFps: Float = FrameSampling.FALLBACK_FPS
)

/** 送入模型的画面与原始画面的对应关系。 */
data class FeedMeta(
    val nw: Int,
    val nh: Int,
    val padL: Int,
    val padT: Int,
    val rotated: Boolean,
    val feedW: Int,
    val feedH: Int
)

object VideoFrames {

    fun probe(context: Context, uri: Uri): VideoInfo {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val audio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            require(w > 0 && h > 0 && dur > 0) { "无法读取该视频的尺寸或时长" }
            return VideoInfo(dur, w, h, audio, sourceFps(r))
        } finally {
            r.release()
        }
    }

    fun sourceFps(r: MediaMetadataRetriever): Float = FrameSampling.sourceFps(
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: 0,
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
    )

    fun frameAt(r: MediaMetadataRetriever, timeUs: Long): Bitmap? =
        r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)

    /**
     * 按画幅比例分配推理尺寸，保持总像素约等于 budget。
     *
     * 模型是全卷积的，可接受任意尺寸；若强行塞进固定 10:3 画布，
     * 竖屏素材旋转后是 4:3，内容只占中间一小条，放大倍数会大到发糊。
     *
     * 宽高必须能被 32 整除：编码器有 5 次下采样，否则 ORT 会直接报错。
     */
    fun fitFeed(aw: Int, ah: Int, budget: Int): Pair<Int, Int> {
        if (aw <= 0 || ah <= 0) return 640 to 192
        val aspect = aw.toFloat() / ah
        val h = snap32(Math.sqrt(budget.toDouble() / aspect).toInt())
        val w = snap32((budget / h.toFloat()).toInt())
        return w to h
    }

    private fun snap32(v: Int): Int {
        val n = ((v + 16) / 32) * 32
        return n.coerceIn(64, 1024)
    }

    /**
     * 把任意画幅的帧送进 feedW x feedH：
     * 1. 竖屏先顺时针旋转 90 度（模型在横屏数据上训练，旋转后有效像素更多）；
     * 2. 等比缩放后居中，四周用拉伸铺底近似反射填充，避免画面被拉伸变形。
     */
    fun makeFeed(src: Bitmap, feedW: Int, feedH: Int): Pair<IntArray, FeedMeta> {
        val rotated = src.height > src.width * 1.05f
        val work = if (rotated) {
            val m = Matrix().apply { postRotate(90f) }
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        } else {
            src
        }
        try {
            val w = work.width
            val h = work.height
            val scale = minOf(feedW.toFloat() / w, feedH.toFloat() / h)
            val nw = maxOf(1, Math.round(w * scale))
            val nh = maxOf(1, Math.round(h * scale))
            val padL = (feedW - nw) / 2
            val padT = (feedH - nh) / 2

            val feed = Bitmap.createBitmap(feedW, feedH, Bitmap.Config.ARGB_8888)
            val px = try {
                val canvas = Canvas(feed)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(work, null, android.graphics.Rect(0, 0, feedW, feedH), paint)
                canvas.drawBitmap(work, null, android.graphics.Rect(padL, padT, padL + nw, padT + nh), paint)

                val arr = IntArray(feedW * feedH)
                feed.getPixels(arr, 0, feedW, 0, 0, feedW, feedH)
                arr
            } finally {
                feed.recycle()
            }
            return px to FeedMeta(nw, nh, padL, padT, rotated, feedW, feedH)
        } finally {
            if (work !== src) work.recycle()
        }
    }

    /** 灰度缩略图，用于切镜检测。 */
    fun thumbGray(argb: IntArray, w: Int, h: Int, tw: Int = 64, th: Int = 32): IntArray {
        val out = IntArray(tw * th)
        for (y in 0 until th) {
            val sy = (y * h / th).coerceIn(0, h - 1)
            for (x in 0 until tw) {
                val sx = (x * w / tw).coerceIn(0, w - 1)
                val c = argb[sy * w + sx]
                out[y * tw + x] = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
            }
        }
        return out
    }

    /** 读取 JPEG EXIF 方向信息并旋转/翻转位图，避免竖拍照片侧躺显示、送入模型或导出。 */
    fun applyExifOrientation(context: Context, uri: Uri, src: Bitmap): Bitmap {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                m.setRotate(180f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.setRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.setRotate(-90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
            else -> return src
        }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (rotated !== src) src.recycle()
        return rotated
    }
}

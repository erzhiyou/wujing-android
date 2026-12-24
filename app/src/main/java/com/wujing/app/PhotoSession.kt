package com.wujing.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint

/**
 * 单张照片的处理会话。
 *
 * 模型本身是逐帧推理的，视频与照片走的是同一条链路；
 * 区别只在于照片不需要跨帧平滑，而且可以一次给足分辨率。
 *
 * 推理只做一次，之后拖动滑杆只是重新合成，不重跑模型。
 */
class PhotoSession(
    val full: Bitmap,
    private val fullPx: IntArray,
    private val dehazeFullArgb: IntArray,
    private val disp8: IntArray,
    private val meta: FeedMeta,
    private val pureMctFullArgb: IntArray = dehazeFullArgb,
    val fusionStats: Dcp.FusionStats? = null,
    val mctMs: Long = 0L,
    val arpMs: Long = 0L,
    val depthMs: Long = 0L
) {
    val totalMs: Long get() = mctMs + arpMs + depthMs
    val width: Int get() = full.width
    val height: Int get() = full.height

    @Volatile
    private var microDetailCache: FloatArray? = null

    private fun ensureMicroDetail(): FloatArray {
        microDetailCache?.let { return it }
        return synchronized(this) {
            microDetailCache ?: run {
                val n = width * height
                val lum = FloatArray(n)
                for (i in 0 until n) {
                    val c = fullPx[i]
                    lum[i] = 0.299f * ((c shr 16) and 0xFF) +
                        0.587f * ((c shr 8) and 0xFF) +
                        0.114f * (c and 0xFF)
                }
                val blur = ImageOps.boxBlur(lum, width, height, 2)
                val hi = FloatArray(n) { idx -> lum[idx] - blur[idx] }
                microDetailCache = hi
                hi
            }
        }
    }

    private fun weights(p: BlendParams): FloatArray =
        Blender.weights(disp8, p, meta.feedW, meta.feedH)

    fun processed(p: BlendParams, pureNeural: Boolean = false): Bitmap {
        val wFeed = weights(p)
        val srcDehaze = if (pureNeural) pureMctFullArgb else dehazeFullArgb
        // 把低分辨率深度权重图双线性上采样到原图尺寸，直接与全分辨率去雾结果融合（无放大发糊）
        val wFull = upscaleWeights(wFeed)
        val blended = Blender.blendFeed(fullPx, srcDehaze, wFull)
        if (p.detail > 0.01f) {
            applyMicroDetail(blended, ensureMicroDetail(), wFull, p.detail)
        }
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        out.setPixels(blended, 0, width, 0, 0, width, height)
        return out
    }

    private fun upscaleWeights(wFeed: FloatArray): FloatArray {
        val fw = meta.feedW
        val fh = meta.feedH
        // 裁掉填充边并必要时转回原方向，与原图一一对应
        var cw = meta.nw
        var ch = meta.nh
        var cropped = FloatArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(wFeed, (meta.padT + y) * fw + meta.padL, cropped, y * cw, cw)
        }
        if (meta.rotated) {
            val rot = FloatArray(cropped.size)
            for (y in 0 until ch) {
                for (x in 0 until cw) {
                    val nx = y
                    val ny = cw - 1 - x
                    rot[ny * ch + nx] = cropped[y * cw + x]
                }
            }
            cropped = rot
            val tmp = cw
            cw = ch
            ch = tmp
        }
        if (cw == width && ch == height) return cropped
        val out = FloatArray(width * height)
        val sx = cw.toFloat() / width
        val sy = ch.toFloat() / height
        for (y in 0 until height) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (ch - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = kotlin.math.min(ch - 1, y0 + 1)
            val dy = fy - y0
            for (x in 0 until width) {
                val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (cw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = kotlin.math.min(cw - 1, x0 + 1)
                val dx = fx - x0
                val v00 = cropped[y0 * cw + x0]
                val v01 = cropped[y0 * cw + x1]
                val v10 = cropped[y1 * cw + x0]
                val v11 = cropped[y1 * cw + x1]
                val top = v00 + (v01 - v00) * dx
                val bot = v10 + (v11 - v10) * dx
                out[y * width + x] = top + (bot - top) * dy
            }
        }
        return out
    }

    /** 分区强度热力图，叠在原片上。 */
    fun weightsOverlay(p: BlendParams): Bitmap {
        val heat = Blender.weightHeat(weights(p), meta.feedW, meta.feedH)
        val up = upscale(heat)
        return try {
            ImageOps.overlay(full, up, 0.5f)
        } finally {
            up.recycle()
        }
    }

    /** 左右分屏：左原片、右处理结果。 */
    fun split(p: BlendParams, ratio: Float, pureNeural: Boolean = false): Bitmap {
        val proc = processed(p, pureNeural)
        return try {
            Blender.splitCompose(full, proc, ratio)
        } finally {
            proc.recycle()
        }
    }

    /** 把模型网格上的数组放大回原始尺寸（先裁掉填充边、必要时转回方向）。 */
    private fun upscale(argb: IntArray): Bitmap {
        var arr = Blender.crop(argb, meta.feedW, meta.feedH, meta.padL, meta.padT, meta.nw, meta.nh)
        var aw = meta.nw
        var ah = meta.nh
        if (meta.rotated) {
            val r = Blender.rotateCcw(arr, aw, ah)
            arr = r.first
            val nw = ah
            val nh = aw
            aw = nw
            ah = nh
        }
        val small = Bitmap.createBitmap(aw, ah, Bitmap.Config.ARGB_8888)
        var out: Bitmap? = null
        return try {
            small.setPixels(arr, 0, aw, 0, 0, aw, ah)
            out = Bitmap.createScaledBitmap(small, full.width, full.height, true)
            out
        } finally {
            if (out !== small && !small.isRecycled) small.recycle()
        }
    }

    /** 带「原片 / 雾镜」角标的并排图，便于导出对比图。 */
    fun sideBySide(p: BlendParams, pureNeural: Boolean = false): Bitmap {
        val proc = processed(p, pureNeural)
        val w = proc.width
        val h = proc.height
        var left: Bitmap? = null
        return try {
            val canvas = Bitmap.createBitmap(w * 2, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(canvas)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            left = if (full.width == w && full.height == h) full
            else Bitmap.createScaledBitmap(full, w, h, true)
            c.drawBitmap(left, 0f, 0f, paint)
            c.drawBitmap(proc, w.toFloat(), 0f, paint)
            c.drawRect(w - 2f, 0f, w + 2f, h.toFloat(), Paint().apply { color = 0xFFFFFFFF.toInt() })
            val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF202830.toInt()
                textSize = h * 0.05f
                typeface = android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL
                )
            }
            val box = Paint().apply { color = 0xCCFFFFFF.toInt() }
            fun label(text: String, x: Float) {
                val tw = tag.measureText(text)
                val th = h * 0.05f
                c.drawRect(x, 0f, x + tw + th * 0.8f, th * 1.5f, box)
                c.drawText(text, x + th * 0.4f, th * 1.1f, tag)
            }
            label("原片", h * 0.02f)
            label("雾镜", w + h * 0.02f)
            canvas
        } finally {
            if (left != null && left !== full && !left.isRecycled) left.recycle()
            if (!proc.isRecycled) proc.recycle()
        }
    }

    fun recycle() {
        microDetailCache = null
        if (!full.isRecycled) full.recycle()
    }

    companion object {
        /** 长边上限，避免超大照片占满内存。 */
        const val MAX_LONG_SIDE = 2048

        /**
         * 零均值亮度高频细节回填：按深度权重在前景去雾区增强微纹理锐度，
         * 远景留雾区自动减弱，且在 detail=0 或 strength=0（weights=0）时零改动透传。
         */
        internal fun applyMicroDetail(
            blended: IntArray, hiFreqLum: FloatArray, weights: FloatArray, detail: Float
        ) {
            val d = detail.coerceIn(0f, 1f)
            if (d <= 0.01f) return
            val gain = 0.55f * d
            for (i in blended.indices) {
                val w = weights[i].coerceIn(0f, 1f)
                if (w <= 0f) continue
                val delta = (gain * w * hiFreqLum[i]).toInt()
                if (delta == 0) continue
                val c = blended[i]
                val r = (((c shr 16) and 0xFF) + delta).coerceIn(0, 255)
                val g = (((c shr 8) and 0xFF) + delta).coerceIn(0, 255)
                val b = ((c and 0xFF) + delta).coerceIn(0, 255)
                blended[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}

package com.wujing.app

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

data class BlendParams(
    val strength: Float = 0.7f,   // 0..1 整体去雾权重
    val farKeep: Float = 0.35f,   // 0..1 远景保留原片（雾感）的程度
    val detail: Float = 0.7f,     // 0..1 原片高频细节回填强度
    val smoothLevel: Int = 2      // 0..3 镜头内参数平滑档位
)

/**
 * 团队自研的合成逻辑：深度引导的去雾强度控制 + 镜头内平滑 + 细节回填。
 *
 * 这里只做“原片与去雾结果的加权融合”，不改动 DehazeFormer-MCT 与 ARP-DCP 推理结果本身。
 * 相对视差只用于判断远近分区，不代表真实距离。
 *
 * 推理分辨率可变，因此尺寸都由调用方传入，不再写死。
 */
object Blender {

    private val SMOOTH_ALPHA = floatArrayOf(1.0f, 0.6f, 0.35f, 0.2f)

    /**
     * 视差越小越远。返回 0（近）到 1（远）的平滑权重图。
     *
     * 输入的 [disp8] 是落盘后的 ARGB 灰度图。它已经在写盘时按整段统一的 [FrameStore.dispLo] /
     * [FrameStore.dispHi] 归一化过，这里只做反相（视差大 = 近），不再二次归一化——
     * 再压一遍会把远景区间整体推向中间，雾感保留就会落到不该保留的地方。
     *
     * 平滑半径取短边的 1/16，小于 2 时按 2 处理：模型输出是低分辨率的，半径太小时
     * 关键帧插值留下的块状边界会直接进权重图。
     */
    fun farMask(disp8: IntArray, w: Int, h: Int): FloatArray {
        val raw = FloatArray(disp8.size)
        // 缓存里存的是 ARGB 像素（灰度写入 R/G/B），必须先取出单通道。
        for (i in disp8.indices) raw[i] = 1f - (disp8[i] and 0xFF) / 255f
        val r = max(2, min(w, h) / 16)
        return ImageOps.boxBlur(ImageOps.boxBlur(raw, w, h, r), w, h, r)
    }

    fun weights(disp8: IntArray, p: BlendParams, w: Int, h: Int): FloatArray {
        val far = farMask(disp8, w, h)
        val out = FloatArray(far.size)
        for (i in far.indices) out[i] = p.strength * (1f - p.farKeep * far[i])
        return out
    }

    /** 镜头内平滑：与上一帧权重做指数滑动平均；切镜时调用方传入 prev = null。 */
    fun smooth(w: FloatArray, prev: FloatArray?, level: Int): FloatArray {
        val alpha = SMOOTH_ALPHA[level.coerceIn(0, 3)]
        if (prev == null || alpha >= 1f) return w
        val out = FloatArray(w.size)
        for (i in w.indices) out[i] = alpha * w[i] + (1f - alpha) * prev[i]
        return out
    }

    /** 在模型分辨率上按权重融合原片与去雾结果。 */
    fun blendFeed(orig: IntArray, dehaze: IntArray, w: FloatArray): IntArray {
        val out = IntArray(orig.size)
        for (i in orig.indices) {
            val k = w[i].coerceIn(0f, 1f)
            val a = orig[i]
            val b = dehaze[i]
            val r = ((a shr 16 and 0xFF) * (1f - k) + (b shr 16 and 0xFF) * k).toInt()
            val g = ((a shr 8 and 0xFF) * (1f - k) + (b shr 8 and 0xFF) * k).toInt()
            val bl = ((a and 0xFF) * (1f - k) + (b and 0xFF) * k).toInt()
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
        return out
    }

    /**
     * 裁掉填充边、必要时转回原方向，放大到原始尺寸，并把原片高频细节加回，
     * 避免低分辨率模型结果放大后发糊。
     */
    fun compose(blendedFeed: IntArray, meta: FeedMeta, full: Bitmap, detail: Float): Bitmap {
        var arr = crop(blendedFeed, meta.feedW, meta.feedH, meta.padL, meta.padT, meta.nw, meta.nh)
        var aw = meta.nw
        var ah = meta.nh
        if (meta.rotated) {
            val rotated = rotateCcw(arr, aw, ah)
            arr = rotated.first
            val newW = ah
            val newH = aw
            aw = newW
            ah = newH
        }
        val small = Bitmap.createBitmap(aw, ah, Bitmap.Config.ARGB_8888)
        var upBmp: Bitmap? = null
        val up = try {
            small.setPixels(arr, 0, aw, 0, 0, aw, ah)
            upBmp = Bitmap.createScaledBitmap(small, full.width, full.height, true)
            upBmp
        } finally {
            if (upBmp !== small && !small.isRecycled) small.recycle()
        }
        if (detail <= 0f) return up

        val fw = full.width
        val fh = full.height
        // 低通尺度对齐到模型网格：残差 = 原片 − 模型分辨率下的原片，
        // 正好是模型无法表达的那部分细节，加回去才不会发糊。
        val down = Bitmap.createScaledBitmap(full, max(1, aw), max(1, ah), true)
        val blur = try {
            Bitmap.createScaledBitmap(down, fw, fh, true)
        } catch (t: Throwable) {
            up.recycle()
            throw t
        } finally {
            if (down !== full) down.recycle()
        }
        val a: IntArray
        val b: IntArray
        val c: IntArray
        try {
            a = IntArray(fw * fh)
            b = IntArray(fw * fh)
            c = IntArray(fw * fh)
            up.getPixels(a, 0, fw, 0, 0, fw, fh)
            full.getPixels(b, 0, fw, 0, 0, fw, fh)
            blur.getPixels(c, 0, fw, 0, 0, fw, fh)
        } finally {
            up.recycle()
            if (blur !== full && blur !== down) blur.recycle()
        }
        for (i in a.indices) {
            val u = a[i]
            val o = b[i]
            val bl = c[i]
            val r = ((u shr 16 and 0xFF) + ((o shr 16 and 0xFF) - (bl shr 16 and 0xFF)) * detail).toInt()
            val g = ((u shr 8 and 0xFF) + ((o shr 8 and 0xFF) - (bl shr 8 and 0xFF)) * detail).toInt()
            val bb = ((u and 0xFF) + ((o and 0xFF) - (bl and 0xFF)) * detail).toInt()
            a[i] = (0xFF shl 24) or
                (r.coerceIn(0, 255) shl 16) or
                (g.coerceIn(0, 255) shl 8) or
                bb.coerceIn(0, 255)
        }
        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        out.setPixels(a, 0, fw, 0, 0, fw, fh)

        // 放大倍数越大越糊，用轻度反锐化掩模找回观感锐度（只在高倍放大时启用，避免出现白边）。
        val upscale = fw.toFloat() / max(1, aw)
        if (upscale >= 4f) {
            return unsharp(out, 0.25f)
        }
        return out
    }

    /** 反锐化掩模：out + amount * (out - 低通(out))。 */
    private fun unsharp(src: Bitmap, amount: Float): Bitmap {
        val w = src.width
        val h = src.height
        val down = Bitmap.createScaledBitmap(src, max(1, w / 6), max(1, h / 6), true)
        val low = try {
            Bitmap.createScaledBitmap(down, w, h, true)
        } catch (t: Throwable) {
            src.recycle()
            throw t
        } finally {
            if (down !== src) down.recycle()
        }
        val a: IntArray
        val b: IntArray
        try {
            a = IntArray(w * h)
            b = IntArray(w * h)
            src.getPixels(a, 0, w, 0, 0, w, h)
            low.getPixels(b, 0, w, 0, 0, w, h)
        } finally {
            if (low !== src && low !== down) low.recycle()
            src.recycle()
        }
        for (i in a.indices) {
            val u = a[i]
            val l = b[i]
            val r = ((u shr 16 and 0xFF) + ((u shr 16 and 0xFF) - (l shr 16 and 0xFF)) * amount).toInt()
            val g = ((u shr 8 and 0xFF) + ((u shr 8 and 0xFF) - (l shr 8 and 0xFF)) * amount).toInt()
            val bb = ((u and 0xFF) + ((u and 0xFF) - (l and 0xFF)) * amount).toInt()
            a[i] = (0xFF shl 24) or
                (r.coerceIn(0, 255) shl 16) or
                (g.coerceIn(0, 255) shl 8) or
                bb.coerceIn(0, 255)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(a, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * 把去雾权重画成热力图：偏蓝表示这一块基本保留原片（雾感保留），
     * 偏橙表示这一块去雾力度大。用来直观验证“按远近分区”是否真的生效。
     */
    fun weightHeat(w: FloatArray, width: Int, height: Int, scale: Int = 1): IntArray {
        val out = IntArray(width * height)
        for (i in w.indices) {
            val k = w[i].coerceIn(0f, 1f)
            val r = (40 + 215 * k).toInt()
            val g = (90 + 60 * k - 40 * k * k).toInt().coerceIn(0, 255)
            val b = (220 - 180 * k).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    /**
     * 左右分屏对比：分割线左侧用原片，右侧用处理结果，方便在同一画面里看差别。
     * @param ratio 分割线位置，0..1
     */
    fun splitCompose(original: Bitmap, processed: Bitmap, ratio: Float): Bitmap {
        val w = processed.width
        val h = processed.height
        val cut = (w * ratio.coerceIn(0.02f, 0.98f)).toInt()
        val a = IntArray(w * h)
        val b = IntArray(w * h)
        processed.getPixels(a, 0, w, 0, 0, w, h)
        original.getPixels(b, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until cut) a[row + x] = b[row + x]
            // 分割线：两像素宽的白线加一圈深色描边，任何底色上都看得清
            if (cut - 1 >= 0) a[row + cut - 1] = 0xFF202830.toInt()
            if (cut < w) a[row + cut] = 0xFFFFFFFF.toInt()
            if (cut + 1 < w) a[row + cut + 1] = 0xFF202830.toInt()
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(a, 0, w, 0, 0, w, h)
        return out
    }

    fun crop(src: IntArray, w: Int, h: Int, x0: Int, y0: Int, cw: Int, ch: Int): IntArray {
        val out = IntArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(src, (y0 + y) * w + x0, out, y * cw, cw)
        }
        return out
    }

    /**
     * 逆时针旋转 90 度。
     *
     * 返回 (新像素数组, 新宽度)。新宽度等于原高度，调用方需要自己把宽高对调，
     * 这里不返回 Pair<Int, Int> 是因为旋转后的高度必然等于原宽度，多返回一个值反而容易写反。
     */
    fun rotateCcw(src: IntArray, w: Int, h: Int): Pair<IntArray, Int> {
        val out = IntArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val nx = y
                val ny = w - 1 - x
                out[ny * h + nx] = src[y * w + x]
            }
        }
        return out to h
    }
}

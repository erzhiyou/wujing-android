package com.wujing.app

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

/**
 * 位图与浮点平面上的通用像素操作。
 *
 * 这些实现原先分散在 Processor、PhotoSession、Blender、Dcp 里，各有一份几乎相同的代码。
 * 问题不在于重复本身，而在于它们会分叉：只要其中一份改了边界处理，另一份不会跟着变，
 * 于是同一个参数在不同入口跑出不同结果，排查时很难相信"看到的图"。
 *
 * 统一到这里之后，调用方只负责流程，像素细节只有一处定义。
 *
 * 注意：本对象不持有任何状态，所有函数都可以在任意线程调用。
 */
object ImageOps {

    /**
     * 把 [top] 按 [alpha] 叠到 [base] 上，返回一张新位图。
     *
     * 只混合 RGB 三通道，不读取 alpha 通道。调用方的输入都是不透明的 JPEG / PNG 解码结果，
     * 混合后统一写回 0xFF 的 alpha，避免半透明边缘在后续缩放里变成黑边。
     *
     * [base] 与 [top] 的尺寸必须一致，不一致属于调用方错误，直接拒绝而不是静默裁剪——
     * 静默裁剪出来的图看着"也有内容"，但比例已经错了，很难被发现。
     */
    fun overlay(base: Bitmap, top: Bitmap, alpha: Float): Bitmap {
        require(base.width == top.width && base.height == top.height) {
            "叠加图层尺寸不一致：${base.width}x${base.height} vs ${top.width}x${top.height}"
        }
        val w = base.width
        val h = base.height
        val a = IntArray(w * h)
        val b = IntArray(w * h)
        base.getPixels(a, 0, w, 0, 0, w, h)
        top.getPixels(b, 0, w, 0, 0, w, h)
        val k = alpha.coerceIn(0f, 1f)
        for (i in a.indices) {
            val p = a[i]
            val q = b[i]
            val r = ((p shr 16 and 0xFF) * (1 - k) + (q shr 16 and 0xFF) * k).toInt()
            val g = ((p shr 8 and 0xFF) * (1 - k) + (q shr 8 and 0xFF) * k).toInt()
            val bl = ((p and 0xFF) * (1 - k) + (q and 0xFF) * k).toInt()
            a[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(a, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * 可分离的盒式模糊：先横向再纵向，复杂度 O(w·h)，与半径无关。
     *
     * 边缘按"夹取到边界内"处理，等价于复制边缘像素，因此画面四周不会因为窗口缺失而变暗。
     * 半径 0 时原样返回一份拷贝，方便调用方统一走这条路径而不必特判。
     *
     * 输入数组必须是 [w] × [h] 的紧凑排列，长度不符说明调用方算错了平面尺寸，
     * 这里直接抛出，避免越界访问变成一段静默的错误像素。
     */
    fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        require(w > 0 && h > 0) { "模糊尺寸必须为正：${w}x${h}" }
        require(src.size == w * h) { "模糊输入尺寸不符：${src.size} != ${w}x${h}" }
        require(r >= 0) { "模糊半径不能为负：$r" }
        if (r == 0) return src.copyOf()
        val safeR = min(r, max(w, h))

        val tmp = FloatArray(src.size)
        val rowPre = DoubleArray(w + 1)
        for (y in 0 until h) {
            val row = y * w
            rowPre[0] = 0.0
            for (x in 0 until w) rowPre[x + 1] = rowPre[x] + src[row + x]
            for (x in 0 until w) {
                val lo = max(0, x - safeR)
                val hi = min(w - 1, x + safeR)
                tmp[row + x] = ((rowPre[hi + 1] - rowPre[lo]) / (hi - lo + 1)).toFloat()
            }
        }

        val out = FloatArray(src.size)
        val colPre = DoubleArray(h + 1)
        for (x in 0 until w) {
            colPre[0] = 0.0
            for (y in 0 until h) colPre[y + 1] = colPre[y] + tmp[y * w + x]
            for (y in 0 until h) {
                val lo = max(0, y - safeR)
                val hi = min(h - 1, y + safeR)
                out[y * w + x] = ((colPre[hi + 1] - colPre[lo]) / (hi - lo + 1)).toFloat()
            }
        }
        return out
    }
}

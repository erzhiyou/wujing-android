package com.wujing.app

import android.graphics.Bitmap
import kotlin.math.max

/**
 * 场景识别：判断画面属于「白天雾」还是「夜景」，用于端侧门控说明与纯物理暗通道参数路由。
 *
 * 为什么要它：
 * - 在物理-神经融合链路中，夜景（暗部占比高）下 ARP-DCP 物理提亮易放大暗区噪点，因此由暗部占比门控自动退回纯神经 MCT；
 * - 在「纯物理 ARP-DCP」模式下，夜景自动开启局部高光保护与暗部自适应提亮。
 *
 * 判据（灰度 < 40 的暗部占比 + 平均亮度）：
 * - 暗部占比（灰度 < 40）：白天雾典型 0~6%，夜景 40~55%，两组区分度高；
 * - 平均亮度辅助判别整体偏暗夜景。
 */
object SceneDetect {

    /** 场景类型。 */
    enum class Kind(val label: String) {
        DAY("白天雾"),
        NIGHT("夜景"),
        UNKNOWN("未判定")
    }

    data class Result(
        val kind: Kind,
        /** 暗部像素占比 0..1 */
        val darkRatio: Float,
        /** 平均亮度 0..255 */
        val mean: Float,
        /** 给用户看的原因说明 */
        val reason: String
    )

    /** 灰度低于该值算暗部。 */
    private const val DARK_LEVEL = 40
    /** 暗部占比超过该值判为夜景，与 Dcp.fusePhysicsNeuralDetailed 暗部退让阈值对齐。 */
    private const val DARK_THRESHOLD = 0.22f
    /** 平均亮度低于该值判为夜景，与 Dcp 暗光保护区间对齐。 */
    private const val MEAN_THRESHOLD = 62f

    /** 分析位图的亮度分布。位图会被缩小后再统计，速度很快。 */
    fun analyze(src: Bitmap): Result {
        // 缩小到长边 320 再统计，足够判断且几乎不耗时
        val longSide = max(src.width, src.height)
        val k = if (longSide > 320) 320f / longSide else 1f
        val w = max(1, (src.width * k).toInt())
        val h = max(1, (src.height * k).toInt())
        val small = if (k < 1f) Bitmap.createScaledBitmap(src, w, h, true) else src
        val px = try {
            IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }
        } finally {
            if (small !== src) small.recycle()
        }

        var sum = 0L
        var dark = 0
        for (c in px) {
            // 用整数近似亮度，避免逐像素浮点
            val lum = (c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 150 + (c and 0xFF) * 29 shr 8
            sum += lum
            if (lum < DARK_LEVEL) dark++
        }
        val mean = sum.toFloat() / px.size
        val darkRatio = dark.toFloat() / px.size

        val isNight = darkRatio > DARK_THRESHOLD || mean < MEAN_THRESHOLD
        val kind = if (isNight) Kind.NIGHT else Kind.DAY
        val reason = if (isNight) {
            "暗部 ${(darkRatio * 100).toInt()}%、亮度 ${mean.toInt()}。" +
                "已自动限制高光强度，采用深度模型柔和去雾。"
        } else {
            "暗部 ${(darkRatio * 100).toInt()}%、亮度 ${mean.toInt()}。按远近分区去雾。"
        }
        return Result(kind, darkRatio, mean, reason)
    }
}

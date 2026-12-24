package com.wujing.app

/** 统一 UI 估算与实际处理的采样预算；超出预算时覆盖整段，不截掉尾部。 */
object FrameSampling {
    const val MAX_FRAMES = 96
    const val FALLBACK_FPS = 30f

    fun sourceFps(durationMs: Long, frameCount: Int, captureFps: Float?): Float {
        if (durationMs > 0 && frameCount > 1) {
            val fps = frameCount * 1000f / durationMs
            if (fps.isFinite() && fps in 1f..120f) return fps
        }
        if (captureFps != null && captureFps.isFinite() && captureFps in 1f..120f) return captureFps
        return FALLBACK_FPS
    }

    fun idealCount(spanMs: Long, sourceFps: Float): Int {
        require(spanMs > 0) { "片段时长无效" }
        val fps = if (sourceFps.isFinite() && sourceFps in 1f..120f) sourceFps else FALLBACK_FPS
        return Math.round(spanMs / 1000.0 * fps).coerceIn(2L, Int.MAX_VALUE.toLong()).toInt()
    }

    fun count(spanMs: Long, sourceFps: Float, maxFrames: Int = MAX_FRAMES): Int =
        idealCount(spanMs, sourceFps).coerceAtMost(maxFrames.coerceIn(2, MAX_FRAMES))
}

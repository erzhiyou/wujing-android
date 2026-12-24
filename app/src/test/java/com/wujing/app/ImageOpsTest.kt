package com.wujing.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * ImageOps 的纯 JVM 测试。
 *
 * 这两个函数被视频合成、暗通道、照片对比三处共用，一旦边界处理写错，
 * 表现是"某个入口出来的图边缘发暗"，很难靠肉眼定位。这里只锁住三条不变量：
 * 尺寸一致、常量场不变、半径 0 等价于拷贝。
 */
class ImageOpsTest {

    @Test fun boxBlurKeepsConstantField() {
        val w = 9
        val h = 7
        val src = FloatArray(w * h) { 0.42f }
        val out = ImageOps.boxBlur(src, w, h, 3)
        for (v in out) assertEquals(0.42f, v, 1e-6f)
    }

    @Test fun boxBlurWithZeroRadiusCopiesInput() {
        val src = floatArrayOf(0f, 1f, 2f, 3f, 4f, 5f)
        val out = ImageOps.boxBlur(src, 3, 2, 0)
        assertArrayEquals(src, out, 0f)
    }

    @Test fun boxBlurRejectsMismatchedSize() {
        // 传错平面尺寸是最容易犯的错，必须在入口拒绝，而不是让它越界读出一片噪声。
        assertThrows(IllegalArgumentException::class.java) {
            ImageOps.boxBlur(FloatArray(5), 3, 2, 1)
        }
    }
}

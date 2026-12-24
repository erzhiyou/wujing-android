package com.wujing.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BlenderTest {
    @Test
    fun rotateCcwSwapsDimensionsAndPreservesPixels() {
        // 3x2 image:
        // [1, 2, 3]
        // [4, 5, 6]
        val src = intArrayOf(1, 2, 3, 4, 5, 6)
        val (rot, newW) = Blender.rotateCcw(src, 3, 2)
        assertEquals(2, newW)
        // Rotated CCW 90 deg (2x3):
        // [3, 6]
        // [2, 5]
        // [1, 4]
        assertArrayEquals(intArrayOf(3, 6, 2, 5, 1, 4), rot)
    }

    @Test
    fun cropExtractsSubRectangle() {
        val src = intArrayOf(
            0, 1, 2, 3,
            4, 5, 6, 7,
            8, 9, 10, 11
        )
        val out = Blender.crop(src, 4, 3, 1, 1, 2, 2)
        assertArrayEquals(intArrayOf(5, 6, 9, 10), out)
    }

    @Test
    fun weightsFollowFarKeepAndStrength() {
        val disp = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        val p = BlendParams(strength = 0.8f, farKeep = 0.5f)
        val w = Blender.weights(disp, p, 2, 1)
        // farMask blurs 2x1 with r=2 so both become ~0.5
        assertEquals(2, w.size)
        for (v in w) assertEquals(0.8f * (1f - 0.5f * 0.5f), v, 1e-4f)
    }

    @Test
    fun photoMicroDetailReinforcesForegroundAndZeroStrengthPassthrough() {
        val base = intArrayOf(
            0xFF646464.toInt(), // 100
            0xFFFAF8F6.toInt(), // bright edge near 255 to verify clamp
            0xFF040404.toInt(), // dark edge near 0 to verify clamp
            0xFF808080.toInt()  // 128
        )
        val hiFreq = floatArrayOf(30f, 50f, -50f, -20f)
        val zeroWeights = floatArrayOf(0f, 0f, 0f, 0f)
        val fullWeights = floatArrayOf(1f, 1f, 1f, 1f)

        // detail = 0 -> passthrough
        val p0 = base.copyOf()
        PhotoSession.applyMicroDetail(p0, hiFreq, fullWeights, detail = 0f)
        assertArrayEquals(base, p0)

        // strength = 0 (weights = 0) -> passthrough
        val pZeroW = base.copyOf()
        PhotoSession.applyMicroDetail(pZeroW, hiFreq, zeroWeights, detail = 0.85f)
        assertArrayEquals(base, pZeroW)

        // detail = 0.85, weight = 1 -> boosts positive high-freq contrast and clamps cleanly
        val pActive = base.copyOf()
        PhotoSession.applyMicroDetail(pActive, hiFreq, fullWeights, detail = 0.85f)
        assertTrue(((pActive[0] shr 16) and 0xFF) > 100)
        assertEquals(255, (pActive[1] shr 16) and 0xFF)
        assertEquals(0, (pActive[2] shr 16) and 0xFF)
        assertTrue(((pActive[3] shr 16) and 0xFF) < 128)
        for (px in pActive) assertEquals(0xFF, (px ushr 24) and 0xFF)
    }
}

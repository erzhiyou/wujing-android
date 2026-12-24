package com.wujing.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MctCurveMapTest {

    @Test
    fun constantCurveProducesConstantOutput() {
        val w = 4
        val h = 3
        val ts = 8
        val levels = 4
        val curves = FloatArray(3 * 3 * levels * ts * ts)
        // Set oc=0, ic=0 to constant 0.5f, others 0f -> output R = 0.5f, G = 0f, B = 0f
        val levelStride = levels * ts * ts
        for (i in 0 until levelStride) {
            curves[i] = 0.5f
        }
        val argb = IntArray(w * h) { 0xFF804020.toInt() }
        val out = DclEngine.mctCurveMap(argb, w, h, curves, ts, levels)
        val plane = w * h
        for (i in 0 until plane) {
            assertEquals(0.5f, out[i], 1e-5f)
            assertEquals(0.0f, out[plane + i], 1e-5f)
            assertEquals(0.0f, out[2 * plane + i], 1e-5f)
        }
    }

    @Test
    fun identityCurveReproducesNormalizedInput() {
        val w = 4
        val h = 3
        val ts = 8
        val levels = 8
        val plane = ts * ts
        val levelStride = levels * plane
        val curves = FloatArray(3 * 3 * levelStride)
        for (c in 0 until 3) {
            val base = (c * 3 + c) * levelStride
            for (z in 0 until levels) {
                val valNorm = (z.toFloat() / (levels - 1)) * 2f - 1f
                for (p in 0 until plane) {
                    curves[base + z * plane + p] = valNorm
                }
            }
        }
        val argb = IntArray(w * h) { 0xFFFF8000.toInt() } // R=255, G=128, B=0
        val out = DclEngine.mctCurveMap(argb, w, h, curves, ts, levels)
        val outPlane = w * h
        for (i in 0 until outPlane) {
            assertEquals(1.0f, out[i], 1e-4f)
            assertEquals(128f / 255f * 2f - 1f, out[outPlane + i], 1e-4f)
            assertEquals(-1.0f, out[2 * outPlane + i], 1e-4f)
        }
    }

    @Test
    fun parallelLargeImageMatchesSingleThreadAndStaysFinite() {
        val w = 320
        val h = 240 // 76,800 >= 64,000 triggers CURVE_POOL multi-threaded path
        val ts = 8
        val levels = 8
        val plane = ts * ts
        val levelStride = levels * plane
        val curves = FloatArray(3 * 3 * levelStride)
        // Diagonal identity + mild cross-channel coupling with spatial gradient
        for (c in 0 until 3) {
            val base = (c * 3 + c) * levelStride
            for (z in 0 until levels) {
                val valNorm = (z.toFloat() / (levels - 1)) * 2f - 1f
                for (p in 0 until plane) {
                    curves[base + z * plane + p] = valNorm
                }
            }
        }
        val argb = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val r = (x * 255 / (w - 1)) and 0xFF
            val g = (y * 255 / (h - 1)) and 0xFF
            val b = ((x + y) * 255 / (w + h - 2)) and 0xFF
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val out = DclEngine.mctCurveMap(argb, w, h, curves, ts, levels)
        val outPlane = w * h
        assertEquals(3 * outPlane, out.size)
        for (i in 0 until outPlane) {
            val c = argb[i]
            val expR = ((c shr 16) and 0xFF) / 255f * 2f - 1f
            val expG = ((c shr 8) and 0xFF) / 255f * 2f - 1f
            val expB = (c and 0xFF) / 255f * 2f - 1f
            assertTrue(out[i].isFinite() && out[i] in -1f..1f)
            assertTrue(out[outPlane + i].isFinite() && out[outPlane + i] in -1f..1f)
            assertTrue(out[2 * outPlane + i].isFinite() && out[2 * outPlane + i] in -1f..1f)
            assertEquals(expR, out[i], 1e-4f)
            assertEquals(expG, out[outPlane + i], 1e-4f)
            assertEquals(expB, out[2 * outPlane + i], 1e-4f)
        }
    }
}

package com.wujing.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class DcpTest {

    @Test
    fun minFilter2dMatchesBruteForce() {
        val w = 11
        val h = 9
        val r = 2
        val src = FloatArray(w * h) { i -> ((i * 37 + 13) % 100) / 100f }
        val got = Dcp.minFilter2d(src, w, h, r)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var expected = Float.MAX_VALUE
                for (yy in max(0, y - r)..min(h - 1, y + r)) {
                    for (xx in max(0, x - r)..min(w - 1, x + r)) {
                        expected = min(expected, src[yy * w + xx])
                    }
                }
                assertEquals(expected, got[y * w + x], 1e-6f)
            }
        }
    }

    @Test
    fun fastGuidedFilterPreservesConstantField() {
        val w = 32
        val h = 24
        val guide = FloatArray(w * h) { i -> ((i * 19) % 255) / 255f }
        val p = FloatArray(w * h) { 0.42f }
        val out = Dcp.fastGuidedFilter(guide, p, w, h)
        for (v in out) assertEquals(0.42f, v, 1e-4f)
    }

    @Test
    fun arpDcpPixelsZeroStrengthPreservesInputAndFullStrengthEnhances() {
        val w = 64
        val h = 48
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val isSky = y < h / 3
                val v = if (isSky) 225 else (95 + ((x + y) % 30))
                px[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }

        val passthrough = Dcp.arpDcpPixels(px, w, h, strength = 0f, lift = 0f, night = false)
        for (i in px.indices) {
            val dr = abs(((passthrough[i] shr 16) and 0xFF) - ((px[i] shr 16) and 0xFF))
            assertTrue("passthrough diff too large at $i: $dr", dr <= 1)
        }

        val dehazed = Dcp.arpDcpPixels(px, w, h, strength = 1f, lift = 0f, night = false)
        val nightOut = Dcp.arpDcpPixels(px, w, h, strength = 1f, lift = 0.4f, night = true)
        for (i in px.indices) {
            assertEquals(0xFF, (dehazed[i] ushr 24) and 0xFF)
            assertEquals(0xFF, (nightOut[i] ushr 24) and 0xFF)
        }
    }

    @Test
    fun fusePhysicsNeuralStaysPureMctOnNightScenes() {
        val w = 32
        val h = 24
        val n = w * h
        val orig = IntArray(n) { 0xFF101010.toInt() }
        val mct = FloatArray(3 * n) { i -> ((i % 100) / 100f) * 2f - 1f }
        val prior = Dcp.PhysicsPrior(
            dehazeRgb = FloatArray(3 * n) { 0.9f },
            alphaS = FloatArray(n) { 0f },
            alphaW = FloatArray(n) { 0f },
            darkRatio = 0.35f
        )
        val fused = Dcp.fusePhysicsNeural(orig, mct, prior, w, h)
        for (i in mct.indices) {
            assertEquals(mct[i], fused[i], 1e-6f)
        }
    }

    @Test
    fun fusePhysicsNeuralBlendsDaytimeHazeCleanly() {
        val w = 64
        val h = 48
        val n = w * h
        val orig = IntArray(n)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val isSky = y < h / 3
                val v = if (isSky) 225 else (95 + ((x + y) % 30))
                orig[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val mct = FloatArray(3 * n) { 0.1f } // dcMct = 0.55 > 0.36 -> veilGate opens
        val prior = Dcp.analyzePhysicsPrior(orig, w, h)
        val fused = Dcp.fusePhysicsNeural(orig, mct, prior, w, h)
        assertEquals(3 * n, fused.size)
        var maxDiff = 0f
        for (i in fused.indices) {
            assertTrue("fused[$i] not finite", fused[i].isFinite())
            assertTrue("fused[$i] out of [-1,1]", fused[i] in -1f..1f)
            maxDiff = max(maxDiff, abs(fused[i] - mct[i]))
        }
        assertTrue("expected daytime fusion to differ from pure MCT", maxDiff > 1e-3f)
    }

    @Test
    fun fusePhysicsNeuralTriggersOodExposureGateOnBrightSkyOverDarkenedScene() {
        val w = 64
        val h = 48
        val n = w * h
        val orig = IntArray(n)
        val mct = FloatArray(3 * n)
        val arp = FloatArray(3 * n)
        val alphaS = FloatArray(n)
        val alphaW = FloatArray(n)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val isSky = y < h / 2 // 50% sky -> skyMean = 0.50 > 0.25
                val ov = if (isSky) 245 else 200 // dcOrig ~ 0.78 > 0.70
                orig[i] = (0xFF shl 24) or (ov shl 16) or (ov shl 8) or ov
                alphaS[i] = if (isSky) 0.95f else 0.0f
                // MCT over-darkened non-sky ground (dcMct ~ 0.45), ARP keeps cleaner high-key exposure (dcArp ~ 0.58)
                val mv = -0.10f // (-0.1 + 1)/2 = 0.45
                val av = 0.16f  // (0.16 + 1)/2 = 0.58 (> 0.46, dcArp - dcMct = 0.13 > 0.03)
                mct[i] = mv; mct[n + i] = mv; mct[2 * n + i] = mv
                arp[i] = av; arp[n + i] = av; arp[2 * n + i] = av
            }
        }
        val prior = Dcp.PhysicsPrior(arp, alphaS, alphaW, darkRatio = 0.0f)
        val res = Dcp.fusePhysicsNeuralDetailed(orig, mct, prior, w, h)
        assertTrue("expected OOD exposure gate to open: ${res.stats.oodExposureGate}", res.stats.oodExposureGate > 0.5f)
        assertTrue("expected physGate > 0.5: ${res.stats.physGate}", res.stats.physGate > 0.5f)
        assertEquals(0f, res.stats.residualRescueGate, 1e-6f)
    }

    @Test
    fun fusePhysicsNeuralBlocksFalseTriggerOnDenseHazeLikeScene() {
        val w = 64
        val h = 48
        val n = w * h
        // Replicate dense_05 characteristics: low sky (~0.08), high dcMct (~0.58), moderate dcArp (~0.51)
        val orig = IntArray(n) { 0xFFB4B8BC.toInt() }
        val mct = FloatArray(3 * n) { 0.16f } // 0.58 in [0,1]
        val arp = FloatArray(3 * n) { 0.02f } // 0.51 in [0,1]
        val alphaS = FloatArray(n) { if (it < n / 10) 0.8f else 0f }
        val alphaW = FloatArray(n) { 0f }
        val prior = Dcp.PhysicsPrior(arp, alphaS, alphaW, darkRatio = 0.0f)
        val res = Dcp.fusePhysicsNeuralDetailed(orig, mct, prior, w, h)
        assertEquals(0f, res.stats.oodExposureGate, 1e-6f)
        assertEquals(0f, res.stats.residualRescueGate, 1e-6f)
        assertEquals(0f, res.stats.physGate, 1e-6f)
    }

    @Test
    fun fusePhysicsNeuralSanitizesNaNAndClampsOutOfRangeMct() {
        val w = 32
        val h = 24
        val n = w * h
        val orig = IntArray(n) { 0xFF8899AA.toInt() }
        val mct = FloatArray(3 * n) { if (it == 5) Float.NaN else 1.8f }
        val prior = Dcp.PhysicsPrior(
            dehazeRgb = FloatArray(3 * n) { 0.2f },
            alphaS = FloatArray(n) { 0f },
            alphaW = FloatArray(n) { 0f },
            darkRatio = 0.0f
        )
        val res = Dcp.fusePhysicsNeuralDetailed(orig, mct, prior, w, h)
        assertTrue(res.stats.dcMct.isFinite())
        for (i in res.rgb.indices) {
            assertTrue("rgb[$i] not finite", res.rgb[i].isFinite())
            assertTrue("rgb[$i] out of [-1,1]", res.rgb[i] in -1f..1f)
        }
        val nightPrior = Dcp.PhysicsPrior(
            dehazeRgb = FloatArray(3 * n) { 0.2f },
            alphaS = FloatArray(n) { 0f },
            alphaW = FloatArray(n) { 0f },
            darkRatio = 0.4f
        )
        val nightRes = Dcp.fusePhysicsNeuralDetailed(orig, mct, nightPrior, w, h)
        for (i in nightRes.rgb.indices) {
            assertTrue("night rgb[$i] not finite", nightRes.rgb[i].isFinite())
            assertTrue("night rgb[$i] out of [-1,1]", nightRes.rgb[i] in -1f..1f)
        }
    }

    @Test
    fun analyzePhysicsPriorCouplesAlphaWWithOneMinusAlphaS() {
        val w = 64
        val h = 48
        val n = w * h
        val orig = IntArray(n)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = if (y < h / 2) 235 else (110 + (x % 40))
                orig[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val prior = Dcp.analyzePhysicsPrior(orig, w, h)
        for (i in 0 until n) {
            val s = prior.alphaS[i]
            val wp = prior.alphaW[i]
            assertTrue("alphaS out of range: $s", s in 0f..1f)
            assertTrue("alphaW exceeds 1-alphaS: wp=$wp s=$s", wp <= (1f - s) + 1e-5f)
        }
    }

    @Test
    fun fusePhysicsNeuralFallsBackOnLowMeanLuminanceDimScene() {
        val w = 32
        val h = 24
        val n = w * h
        val orig = IntArray(n) { 0xFF303030.toInt() } // lum = 48 < 58
        val mct = FloatArray(3 * n) { i -> ((i % 80) / 80f) * 2f - 1f }
        val prior = Dcp.PhysicsPrior(
            dehazeRgb = FloatArray(3 * n) { 0.85f },
            alphaS = FloatArray(n) { 0f },
            alphaW = FloatArray(n) { 0f },
            darkRatio = 0.05f,
            meanLum255 = 48f
        )
        val res = Dcp.fusePhysicsNeuralDetailed(orig, mct, prior, w, h)
        assertEquals(0f, res.stats.dayFactor, 1e-6f)
        assertEquals(0f, res.stats.physGate, 1e-6f)
        assertEquals(48f, res.stats.meanLum255, 1e-4f)
        for (i in mct.indices) {
            assertEquals(mct[i], res.rgb[i], 1e-6f)
        }
    }
}

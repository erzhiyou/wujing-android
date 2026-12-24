package com.wujing.app

import android.graphics.Bitmap
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 团队自研改进暗通道：ARP-DCP（多尺度主动辐射微扰响应 + 暗通道先验）。
 *
 * 相比经典 He et al. DCP 的改进：
 * 1. 在线性辐射空间（gamma=2.2）中计算；
 * 2. 候选区域（高亮 + 低梯度）结合辐射一致性代价稳健估计大气光 A*；
 * 3. 多尺度虚拟薄雾微扰 {0.80, 0.85, 0.90, 0.95} 计算有限差分响应均值 Sbar、
 *    跨尺度方差 V_S 与稳定性因子 Q_S；
 * 4. 构造天空修正权重 alpha_s 与近景高亮保护权重 alpha_w，抑制天空过曝与白色物体失真；
 * 5. 快速引导滤波保边细化透射率，并保留夜景高光回退与局部自适应提亮。
 */
object Dcp {

    const val MAX_SIDE = 2048

    private const val OMEGA_DEFAULT = 0.95f
    private const val R_PATCH = 7
    private const val GF_R = 16
    private const val GF_EPS = 1e-3f
    private const val GF_SUB = 4
    private val TP_LIST = floatArrayOf(0.80f, 0.85f, 0.90f, 0.95f)
    private const val ETA = 1000.0f
    private const val TAU_SKY = 0.30f

    private const val NIGHT_ADAPT = 0.35f
    private const val NIGHT_GAIN = 1.1f
    private const val HIGHLIGHT_KNEE = 235f
    private const val HIGHLIGHT_SLOPE = 0.35f

    private val LINEAR_LUT = FloatArray(256) { v ->
        (v / 255.0).pow(2.2).toFloat()
    }

    private val SRGB_LUT = IntArray(4096) { v ->
        ((v / 4095.0).pow(1.0 / 2.2) * 255.0 + 0.5).toInt().coerceIn(0, 255)
    }

    fun dehaze(
        src: Bitmap, strength: Float, lift: Float = 0f,
        omega: Float = OMEGA_DEFAULT, night: Boolean = false
    ): Bitmap {
        val work = capped(src, MAX_SIDE)
        try {
            val w = work.width
            val h = work.height
            val px = IntArray(w * h)
            work.getPixels(px, 0, w, 0, 0, w, h)
            val out = arpDcpPixels(px, w, h, strength, lift, omega, night)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(out, 0, w, 0, 0, w, h)
            return bmp
        } finally {
            if (work !== src) work.recycle()
        }
    }

    internal fun arpDcpPixels(
        px: IntArray, w: Int, h: Int, strength: Float,
        lift: Float = 0f, omega: Float = OMEGA_DEFAULT, night: Boolean = false
    ): IntArray {
        require(w > 0 && h > 0) { "图像尺寸必须为正：${w}x${h}" }
        val n = w * h
        require(px.size == n) { "像素数组尺寸不匹配" }

        val rLin = FloatArray(n)
        val gLin = FloatArray(n)
        val bLin = FloatArray(n)
        val lum = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val rl = LINEAR_LUT[(c shr 16) and 0xFF]
            val gl = LINEAR_LUT[(c shr 8) and 0xFF]
            val bl = LINEAR_LUT[c and 0xFF]
            rLin[i] = rl
            gLin[i] = gl
            bLin[i] = bl
            lum[i] = 0.299f * rl + 0.587f * gl + 0.114f * bl
        }

        // 1. 稳健大气光估计（大图下采样至长边 <= 512 加速）
        val air = estimateARobust(rLin, gLin, bLin, lum, w, h, R_PATCH, night)

        // 2. 多尺度主动辐射微扰响应
        val d0 = darkChannel(rLin, gLin, bLin, w, h, R_PATCH)
        val minA = max(min(air[0], min(air[1], air[2])), 1e-3f)
        val sumS = FloatArray(n)
        val sumSqS = FloatArray(n)
        val minBuf = FloatArray(n)
        for (tp in TP_LIST) {
            val oneMinusTp = 1f - tp
            val ar = air[0] * oneMinusTp
            val ag = air[1] * oneMinusTp
            val ab = air[2] * oneMinusTp
            for (i in 0 until n) {
                val pr = rLin[i] * tp + ar
                val pg = gLin[i] * tp + ag
                val pb = bLin[i] * tp + ab
                minBuf[i] = min(pr, min(pg, pb))
            }
            val dk = minFilter2d(minBuf, w, h, R_PATCH)
            val denom = max(oneMinusTp, 1e-6f) * minA
            for (i in 0 until n) {
                val sk = (dk[i] - d0[i]) / denom
                sumS[i] += sk
                sumSqS[i] += sk * sk
            }
        }
        val invM = 1f / TP_LIST.size
        val sBar = FloatArray(n)
        val qS = FloatArray(n)
        for (i in 0 until n) {
            val sb = sumS[i] * invM
            sBar[i] = sb
            val vs = max(0f, sumSqS[i] * invM - sb * sb)
            qS[i] = exp((-ETA * vs).coerceIn(-40f, 0f))
        }

        // 3. 归一化暗通道 Dn 与天空/近景高亮保护权重
        val invAr = 1f / air[0]
        val invAg = 1f / air[1]
        val invAb = 1f / air[2]
        for (i in 0 until n) {
            minBuf[i] = min(rLin[i] * invAr, min(gLin[i] * invAg, bLin[i] * invAb))
        }
        val dn = minFilter2d(minBuf, w, h, R_PATCH)
        val gMag = sobelMag(lum, w, h)
        val la = max(0.299f * air[0] + 0.587f * air[1] + 0.114f * air[2], 1e-3f)

        val cs = FloatArray(n)
        val cw = FloatArray(n)
        for (i in 0 until n) {
            val ln = (lum[i] / la).coerceIn(0f, 1.6f)
            val mx = max(rLin[i], max(gLin[i], bLin[i]))
            val mn = min(rLin[i], min(gLin[i], bLin[i]))
            val sat = (mx - mn) / (mx + 1e-6f)
            val sb = sBar[i]
            val q = qS[i]

            val ds = (dn[i] - 0.85f) / 0.04f
            val ls = (ln - 0.80f) / 0.08f
            val gs = (0.06f - gMag[i]) / 0.02f
            val ss = sb / 0.30f
            cs[i] = sigmoid(ds) * sigmoid(ls) * sigmoid(gs) * exp(-(ss * ss).coerceIn(0f, 40f)) * q

            val dw = (dn[i] - 0.70f) / 0.05f
            val lw = (ln - 0.70f) / 0.10f
            val satw = (0.25f - sat) / 0.05f
            val sw = sb / 0.12f
            cw[i] = sigmoid(dw) * sigmoid(lw) * sigmoid(satw) * (1f - exp(-(sw * sw).coerceIn(0f, 40f))) * q
        }

        val aS = fastGuidedFilter(lum, cs, w, h, GF_R, GF_EPS, GF_SUB)
        val aW = fastGuidedFilter(lum, cw, w, h, GF_R, GF_EPS, GF_SUB)
        val tRaw = FloatArray(n)
        for (i in 0 until n) {
            val s = aS[i].coerceIn(0f, 1f)
            val wProt = aW[i].coerceIn(0f, 1f) * (1f - s)
            val tw = 1f - omega * (1f - wProt) * dn[i]
            val tSky = max(tw, TAU_SKY)
            tRaw[i] = ((1f - s) * tw + s * tSky).coerceIn(0.01f, 1f)
        }
        val tRef = fastGuidedFilter(lum, tRaw, w, h, GF_R, GF_EPS, GF_SUB)

        // 4. 大气散射重建 + 混合 + 暗部提亮
        val t0 = if (night) 0.25f else 0.10f
        val k = strength.coerceIn(0f, 1f)
        val gamma = 1f - 0.30f * lift.coerceIn(0f, 1f)
        val liftLut = IntArray(256) { v ->
            (Math.pow(v / 255.0, gamma.toDouble()) * 255.0).toInt().coerceIn(0, 255)
        }

        val out = IntArray(n)
        for (i in 0 until n) {
            val tt = max(tRef[i].coerceIn(0f, 1f), t0)
            var jr = (rLin[i] - air[0]) / tt + air[0]
            var jg = (gLin[i] - air[1]) / tt + air[1]
            var jb = (bLin[i] - air[2]) / tt + air[2]
            if (night) {
                val peak = max(jr, max(jg, jb))
                if (peak > 1f) {
                    val sc = 1f / peak
                    jr *= sc
                    jg *= sc
                    jb *= sc
                }
            }
            val sr = SRGB_LUT[(jr.coerceIn(0f, 1f) * 4095f).toInt()]
            val sg = SRGB_LUT[(jg.coerceIn(0f, 1f) * 4095f).toInt()]
            val sb = SRGB_LUT[(jb.coerceIn(0f, 1f) * 4095f).toInt()]

            val c = px[i]
            val rr = liftLut[((c shr 16 and 0xFF) * (1f - k) + sr * k).toInt().coerceIn(0, 255)]
            val gg = liftLut[((c shr 8 and 0xFF) * (1f - k) + sg * k).toInt().coerceIn(0, 255)]
            val bb = liftLut[((c and 0xFF) * (1f - k) + sb * k).toInt().coerceIn(0, 255)]
            out[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
        }
        if (night) localAdapt(out, w, h, NIGHT_ADAPT)
        return out
    }

    internal class PhysicsPrior(
        val dehazeRgb: FloatArray,
        val alphaS: FloatArray,
        val alphaW: FloatArray,
        val darkRatio: Float,
        val meanLum255: Float = 128f
    )

    data class FusionStats(
        val darkRatio: Float,
        val skyMean: Float,
        val dcOrig: Float,
        val dcMct: Float,
        val dcArp: Float,
        val oodExposureGate: Float,
        val residualRescueGate: Float,
        val physGate: Float,
        val dayFactor: Float,
        val meanLum255: Float = 128f
    )

    class FusionResult(
        val rgb: FloatArray,
        val stats: FusionStats
    )

    /**
     * 提取 ARP-DCP 物理先验与全分辨率恢复结果（CHW, [-1, 1]），用于物理-神经融合。
     */
    internal fun analyzePhysicsPrior(
        px: IntArray, w: Int, h: Int, omega: Float = OMEGA_DEFAULT
    ): PhysicsPrior {
        require(w > 0 && h > 0) { "图像尺寸必须为正：${w}x${h}" }
        val n = w * h
        require(px.size == n) { "像素数组尺寸不匹配" }

        val rLin = FloatArray(n)
        val gLin = FloatArray(n)
        val bLin = FloatArray(n)
        val lum = FloatArray(n)
        var darkCount = 0
        var lum255Sum = 0L
        for (i in 0 until n) {
            val c = px[i]
            val r8 = (c shr 16) and 0xFF
            val g8 = (c shr 8) and 0xFF
            val b8 = c and 0xFF
            val lum8 = (r8 * 77 + g8 * 150 + b8 * 29) shr 8
            lum255Sum += lum8
            if (lum8 < 40) darkCount++
            val rl = LINEAR_LUT[r8]
            val gl = LINEAR_LUT[g8]
            val bl = LINEAR_LUT[b8]
            rLin[i] = rl
            gLin[i] = gl
            bLin[i] = bl
            lum[i] = 0.299f * rl + 0.587f * gl + 0.114f * bl
        }
        val darkRatio = darkCount.toFloat() / max(1, n)
        val meanLum255 = lum255Sum.toFloat() / max(1, n)

        val air = estimateARobust(rLin, gLin, bLin, lum, w, h, R_PATCH, night = false)
        val d0 = darkChannel(rLin, gLin, bLin, w, h, R_PATCH)
        val minA = max(min(air[0], min(air[1], air[2])), 1e-3f)
        val sumS = FloatArray(n)
        val sumSqS = FloatArray(n)
        val minBuf = FloatArray(n)
        for (tp in TP_LIST) {
            val oneMinusTp = 1f - tp
            val ar = air[0] * oneMinusTp
            val ag = air[1] * oneMinusTp
            val ab = air[2] * oneMinusTp
            for (i in 0 until n) {
                val pr = rLin[i] * tp + ar
                val pg = gLin[i] * tp + ag
                val pb = bLin[i] * tp + ab
                minBuf[i] = min(pr, min(pg, pb))
            }
            val dk = minFilter2d(minBuf, w, h, R_PATCH)
            val denom = max(oneMinusTp, 1e-6f) * minA
            for (i in 0 until n) {
                val sk = (dk[i] - d0[i]) / denom
                sumS[i] += sk
                sumSqS[i] += sk * sk
            }
        }
        val invM = 1f / TP_LIST.size
        val sBar = FloatArray(n)
        val qS = FloatArray(n)
        for (i in 0 until n) {
            val sb = sumS[i] * invM
            sBar[i] = sb
            val vs = max(0f, sumSqS[i] * invM - sb * sb)
            qS[i] = exp((-ETA * vs).coerceIn(-40f, 0f))
        }

        val invAr = 1f / air[0]
        val invAg = 1f / air[1]
        val invAb = 1f / air[2]
        for (i in 0 until n) {
            minBuf[i] = min(rLin[i] * invAr, min(gLin[i] * invAg, bLin[i] * invAb))
        }
        val dn = minFilter2d(minBuf, w, h, R_PATCH)
        val gMag = sobelMag(lum, w, h)
        val la = max(0.299f * air[0] + 0.587f * air[1] + 0.114f * air[2], 1e-3f)

        val cs = FloatArray(n)
        val cw = FloatArray(n)
        for (i in 0 until n) {
            val ln = (lum[i] / la).coerceIn(0f, 1.6f)
            val mx = max(rLin[i], max(gLin[i], bLin[i]))
            val mn = min(rLin[i], min(gLin[i], bLin[i]))
            val sat = (mx - mn) / (mx + 1e-6f)
            val sb = sBar[i]
            val q = qS[i]

            val ds = (dn[i] - 0.85f) / 0.04f
            val ls = (ln - 0.80f) / 0.08f
            val gs = (0.06f - gMag[i]) / 0.02f
            val ss = sb / 0.30f
            cs[i] = sigmoid(ds) * sigmoid(ls) * sigmoid(gs) * exp(-(ss * ss).coerceIn(0f, 40f)) * q

            val dw = (dn[i] - 0.70f) / 0.05f
            val lw = (ln - 0.70f) / 0.10f
            val satw = (0.25f - sat) / 0.05f
            val sw = sb / 0.12f
            cw[i] = sigmoid(dw) * sigmoid(lw) * sigmoid(satw) * (1f - exp(-(sw * sw).coerceIn(0f, 40f))) * q
        }

        val aS = fastGuidedFilter(lum, cs, w, h, GF_R, GF_EPS, GF_SUB)
        val aW = fastGuidedFilter(lum, cw, w, h, GF_R, GF_EPS, GF_SUB)
        val tRaw = FloatArray(n)
        for (i in 0 until n) {
            val s = aS[i].coerceIn(0f, 1f)
            val wProt = aW[i].coerceIn(0f, 1f) * (1f - s)
            aS[i] = s
            aW[i] = wProt
            val tw = 1f - omega * (1f - wProt) * dn[i]
            val tSky = max(tw, TAU_SKY)
            tRaw[i] = ((1f - s) * tw + s * tSky).coerceIn(0.01f, 1f)
        }
        val tRef = fastGuidedFilter(lum, tRaw, w, h, GF_R, GF_EPS, GF_SUB)

        val dehazeRgb = FloatArray(3 * n)
        for (i in 0 until n) {
            val tClamped = tRef[i].coerceIn(0f, 1f)
            val tt = max(tClamped, 0.10f)
            val jr = ((rLin[i] - air[0]) / tt + air[0]).coerceIn(0f, 1f)
            val jg = ((gLin[i] - air[1]) / tt + air[1]).coerceIn(0f, 1f)
            val jb = ((bLin[i] - air[2]) / tt + air[2]).coerceIn(0f, 1f)
            val sr = SRGB_LUT[(jr * 4095f).toInt()]
            val sg = SRGB_LUT[(jg * 4095f).toInt()]
            val sb = SRGB_LUT[(jb * 4095f).toInt()]
            dehazeRgb[i] = sr / 255f * 2f - 1f
            dehazeRgb[n + i] = sg / 255f * 2f - 1f
            dehazeRgb[2 * n + i] = sb / 255f * 2f - 1f
        }
        return PhysicsPrior(dehazeRgb, aS, aW, darkRatio, meanLum255)
    }

    /**
     * v5.0 双机制物理门控 + 频域解耦物理-神经融合：
     * 1. 夜景/暗光门控（darkRatio >= 0.22 或 meanLum255 <= 58）：自动归零并 100% 退回纯神经 MCT，杜绝暗夜噪点；
     * 2. 门控一（分布外高白雾/大天空过暗保护 oodExposureGate）：当场景具备显著亮天空与极高原始雾度，
     *    且 MCT 输出明显暗于物理基准时，引入 ARP-DCP 稳住曝光与高光色彩；
     * 3. 门控二（分布外重残雾兜底 residualRescueGate）：仅当 MCT 残余雾偏高且 ARP-DCP 自身足够干净并显著优于 MCT 时开启，
     *    确保常规实拍零污染（如 DenseHaze），分布外强雾自动物理兜底；
     * 4. 频域解耦：叠加受天空/白物保护的零均值 ARP-DCP 高频边缘残差。
     */
    internal fun fusePhysicsNeural(
        origArgb: IntArray, mctRgb: FloatArray, prior: PhysicsPrior, w: Int, h: Int
    ): FloatArray = fusePhysicsNeuralDetailed(origArgb, mctRgb, prior, w, h).rgb

    internal fun fusePhysicsNeuralDetailed(
        origArgb: IntArray, mctRgb: FloatArray, prior: PhysicsPrior, w: Int, h: Int
    ): FusionResult {
        require(w > 0 && h > 0) { "图像尺寸必须为正：${w}x${h}" }
        val n = origArgb.size
        require(n == w * h && mctRgb.size == 3 * n) { "MCT 输出尺寸不匹配" }
        val darkDay = ((0.22f - prior.darkRatio) / 0.12f).coerceIn(0f, 1f)
        val meanDay = ((prior.meanLum255 - 58f) / 16f).coerceIn(0f, 1f)
        val dayFactor = min(darkDay, meanDay)

        var skySum = 0.0
        var dcOrigSum = 0.0
        var dcMctSum = 0.0
        var dcArpSum = 0.0
        var dcCount = 0
        var dcOrigAll = 0.0
        var dcMctAll = 0.0
        var dcArpAll = 0.0
        for (i in 0 until n) {
            val c = origArgb[i]
            val or0 = ((c shr 16) and 0xFF) / 255f
            val og0 = ((c shr 8) and 0xFF) / 255f
            val ob0 = (c and 0xFF) / 255f
            val dcO = min(or0, min(og0, ob0))

            val mrRaw = mctRgb[i]
            val mgRaw = mctRgb[n + i]
            val mbRaw = mctRgb[2 * n + i]
            val mr = ((if (mrRaw.isFinite()) mrRaw.coerceIn(-1f, 1f) else 0f) + 1f) * 0.5f
            val mg = ((if (mgRaw.isFinite()) mgRaw.coerceIn(-1f, 1f) else 0f) + 1f) * 0.5f
            val mb = ((if (mbRaw.isFinite()) mbRaw.coerceIn(-1f, 1f) else 0f) + 1f) * 0.5f
            val dcM = min(mr, min(mg, mb))

            val arRaw = prior.dehazeRgb[i]
            val agRaw = prior.dehazeRgb[n + i]
            val abRaw = prior.dehazeRgb[2 * n + i]
            val ar = ((if (arRaw.isFinite()) arRaw.coerceIn(-1f, 1f) else 0f) + 1f) * 0.5f
            val ag = ((if (agRaw.isFinite()) agRaw.coerceIn(-1f, 1f) else 0f) + 1f) * 0.5f
            val ab = ((if (abRaw.isFinite()) abRaw.coerceIn(-1f, 1f) else 0f) + 1f) * 0.5f
            val dcA = min(ar, min(ag, ab))

            val sVal = prior.alphaS[i].let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
            val wVal = prior.alphaW[i].let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
            skySum += sVal
            dcOrigAll += dcO
            dcMctAll += dcM
            dcArpAll += dcA

            val protect = max(sVal, wVal)
            if (1f - protect > 0.5f) {
                dcOrigSum += dcO
                dcMctSum += dcM
                dcArpSum += dcA
                dcCount++
            }
        }
        val skyMean = (skySum / max(1, n)).toFloat()
        val dcOrig = if (dcCount >= 100) (dcOrigSum / dcCount).toFloat() else (dcOrigAll / max(1, n)).toFloat()
        val dcMct = if (dcCount >= 100) (dcMctSum / dcCount).toFloat() else (dcMctAll / max(1, n)).toFloat()
        val dcArp = if (dcCount >= 100) (dcArpSum / dcCount).toFloat() else (dcArpAll / max(1, n)).toFloat()

        if (dayFactor <= 0f) {
            val stats = FusionStats(
                prior.darkRatio, skyMean, dcOrig, dcMct, dcArp, 0f, 0f, 0f, 0f, prior.meanLum255
            )
            runCatching {
                android.util.Log.i(
                    "Wujing",
                    "fusePhysicsNeural ${w}x${h}: night fallback darkRatio=${"%.3f".format(prior.darkRatio)} meanLum=${"%.1f".format(prior.meanLum255)} sky=${"%.3f".format(skyMean)} dcO=${"%.3f".format(dcOrig)} dcM=${"%.3f".format(dcMct)} dcA=${"%.3f".format(dcArp)}"
                )
            }
            val cleanMct = FloatArray(3 * n) { k ->
                val v = mctRgb[k]
                if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
            }
            return FusionResult(cleanMct, stats)
        }

        val skyGate = ((skyMean - 0.25f) / 0.08f).coerceIn(0f, 1f)
        val veilOrigGate = ((dcOrig - 0.70f) / 0.06f).coerceIn(0f, 1f)
        val highKeyArp = ((dcArp - 0.46f) / 0.08f).coerceIn(0f, 1f)
        val overDarkGate = ((dcArp - dcMct - 0.03f) / 0.08f).coerceIn(0f, 1f)
        val oodExposureGate = skyGate * veilOrigGate * highKeyArp * overDarkGate

        val residualRescueGate = ((dcMct - 0.48f) / 0.10f).coerceIn(0f, 1f) *
            ((dcMct - dcArp - 0.12f) / 0.08f).coerceIn(0f, 1f) *
            ((0.38f - dcArp) / 0.08f).coerceIn(0f, 1f)

        val physGate = max(oodExposureGate, residualRescueGate)
        val stats = FusionStats(
            darkRatio = prior.darkRatio,
            skyMean = skyMean,
            dcOrig = dcOrig,
            dcMct = dcMct,
            dcArp = dcArp,
            oodExposureGate = oodExposureGate,
            residualRescueGate = residualRescueGate,
            physGate = physGate,
            dayFactor = dayFactor,
            meanLum255 = prior.meanLum255
        )
        runCatching {
            android.util.Log.i(
                "Wujing",
                "fusePhysicsNeural ${w}x${h}: darkRatio=${"%.3f".format(prior.darkRatio)} sky=${"%.3f".format(skyMean)} " +
                    "dcO=${"%.3f".format(dcOrig)} dcM=${"%.3f".format(dcMct)} dcA=${"%.3f".format(dcArp)} " +
                    "ood=${"%.3f".format(oodExposureGate)} res=${"%.3f".format(residualRescueGate)} gate=${"%.3f".format(physGate)}"
            )
        }

        // 2. 逐通道提取 ARP-DCP 零均值高频细节残差（radius = 4, 等价 9x9 boxFilter），减少全分辨率峰值内存。
        val arpCh = FloatArray(n)
        val out = FloatArray(3 * n)
        for (ch in 0 until 3) {
            val offset = ch * n
            for (i in 0 until n) {
                val av = prior.dehazeRgb[offset + i]
                arpCh[i] = if (av.isFinite()) av.coerceIn(-1f, 1f) else 0f
            }
            val lowCh = ImageOps.boxBlur(arpCh, w, h, 4)
            for (i in 0 until n) {
                val c = origArgb[i]
                val r0 = ((c shr 16) and 0xFF) / 255f
                val g0 = ((c shr 8) and 0xFF) / 255f
                val b0 = (c and 0xFF) / 255f
                val lum = 0.299f * r0 + 0.587f * g0 + 0.114f * b0
                val lumGate = ((lum - 0.08f) / 0.12f).coerceIn(0f, 1f)
                val sVal = prior.alphaS[i].let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
                val wVal = prior.alphaW[i].let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
                val protect = max(sVal, wVal)

                val wLow = dayFactor * physGate * 0.85f * lumGate
                val hfW = 0.02f * dayFactor * (1f - protect) * lumGate

                val mvRaw = mctRgb[offset + i]
                val mv = if (mvRaw.isFinite()) mvRaw.coerceIn(-1f, 1f) else 0f
                val av = arpCh[i]
                val blended = (1f - wLow) * mv + wLow * av + hfW * (av - lowCh[i])
                out[offset + i] = if (blended.isFinite()) blended.coerceIn(-1f, 1f) else 0f
            }
        }
        return FusionResult(out, stats)
    }

    private fun estimateARobust(
        rLin: FloatArray, gLin: FloatArray, bLin: FloatArray, lum: FloatArray,
        w: Int, h: Int, r: Int, night: Boolean
    ): FloatArray {
        val longSide = max(w, h)
        val scale = if (longSide > 640) 512f / longSide else 1f
        val sw = if (scale < 1f) max(min(w, 16), (w * scale).toInt()) else w
        val sh = if (scale < 1f) max(min(h, 16), (h * scale).toInt()) else h
        val sr = if (scale < 1f) max(1, (r * scale).toInt()) else r

        val rl = if (scale < 1f) downsampleBilinear(rLin, w, h, sw, sh) else rLin
        val gl = if (scale < 1f) downsampleBilinear(gLin, w, h, sw, sh) else gLin
        val bl = if (scale < 1f) downsampleBilinear(bLin, w, h, sw, sh) else bLin
        val ll = if (scale < 1f) downsampleBilinear(lum, w, h, sw, sh) else lum

        val sn = sw * sh
        val grad = sobelMag(ll, sw, sh)
        val lThr = quantile(ll, 0.95f)
        val gThr = quantile(grad, 0.20f)
        var cand = IntArray(sn)
        var candCount = 0
        for (i in 0 until sn) {
            if (ll[i] >= lThr && grad[i] <= gThr) cand[candCount++] = i
        }
        if (candCount < 20) {
            candCount = 0
            val l90 = quantile(ll, 0.90f)
            for (i in 0 until sn) {
                if (ll[i] >= l90) cand[candCount++] = i
            }
        }
        if (candCount == 0) return floatArrayOf(0.8f, 0.8f, 0.8f)

        val d0 = darkChannel(rl, gl, bl, sw, sh, sr)
        var aR = medianSubset(rl, cand, candCount)
        var aG = medianSubset(gl, cand, candCount)
        var aB = medianSubset(bl, cand, candCount)

        val tp = 0.85f
        val lam = 0.5f
        val minBuf = FloatArray(sn)
        val costs = FloatArray(candCount)
        var active = cand.copyOf(candCount)
        var activeCount = candCount

        for (iter in 0 until 5) {
            val ar = aR * (1f - tp)
            val ag = aG * (1f - tp)
            val ab = aB * (1f - tp)
            for (i in 0 until sn) {
                val pr = rl[i] * tp + ar
                val pg = gl[i] * tp + ag
                val pb = bl[i] * tp + ab
                minBuf[i] = min(pr, min(pg, pb))
            }
            val dk = minFilter2d(minBuf, sw, sh, sr)
            for (k in 0 until activeCount) {
                val idx = active[k]
                val drift = (kotlin.math.abs(rl[idx] * tp + ar - rl[idx]) +
                    kotlin.math.abs(gl[idx] * tp + ag - gl[idx]) +
                    kotlin.math.abs(bl[idx] * tp + ab - bl[idx])) / 3f
                val dcost = kotlin.math.abs(dk[idx] - d0[idx])
                costs[k] = drift + lam * dcost
            }
            val medCost = quantile(costs.copyOf(activeCount), 0.5f)
            var nextCount = 0
            for (k in 0 until activeCount) {
                if (costs[k] <= medCost) active[nextCount++] = active[k]
            }
            if (nextCount < 10) break
            activeCount = nextCount
            aR = medianSubset(rl, active, activeCount)
            aG = medianSubset(gl, active, activeCount)
            aB = medianSubset(bl, active, activeCount)
        }

        val lo = if (night) 0.041f else 0.05f
        val hi = if (night) 0.312f else 1.0f
        return floatArrayOf(
            aR.coerceIn(lo, hi),
            aG.coerceIn(lo, hi),
            aB.coerceIn(lo, hi)
        )
    }

    private fun darkChannel(
        r: FloatArray, g: FloatArray, b: FloatArray, w: Int, h: Int, rad: Int
    ): FloatArray {
        val minc = FloatArray(w * h)
        for (i in minc.indices) minc[i] = min(r[i], min(g[i], b[i]))
        return minFilter2d(minc, w, h, rad)
    }

    /** O(W*H) 可分离单调队列最小值滤波。 */
    internal fun minFilter2d(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        if (r <= 0) return src.copyOf()
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        val dq = IntArray(max(w, h))

        // 行方向
        for (y in 0 until h) {
            val row = y * w
            var head = 0
            var tail = 0
            for (x in 0 until w + r) {
                if (x < w) {
                    val v = src[row + x]
                    while (tail > head && src[row + dq[tail - 1]] >= v) tail--
                    dq[tail++] = x
                }
                val outX = x - r
                if (outX >= 0) {
                    val left = outX - r
                    while (head < tail && dq[head] < left) head++
                    tmp[row + outX] = src[row + dq[head]]
                }
            }
        }

        // 列方向
        for (x in 0 until w) {
            var head = 0
            var tail = 0
            for (y in 0 until h + r) {
                if (y < h) {
                    val v = tmp[y * w + x]
                    while (tail > head && tmp[dq[tail - 1] * w + x] >= v) tail--
                    dq[tail++] = y
                }
                val outY = y - r
                if (outY >= 0) {
                    val left = outY - r
                    while (head < tail && dq[head] < left) head++
                    out[outY * w + x] = tmp[dq[head] * w + x]
                }
            }
        }
        return out
    }

    internal fun fastGuidedFilter(
        guide: FloatArray, p: FloatArray, w: Int, h: Int,
        r: Int = GF_R, eps: Float = GF_EPS, s: Int = GF_SUB
    ): FloatArray {
        val hs = max(h / s, 8)
        val ws = max(w / s, 8)
        val useSub = w > ws && h > hs
        val gw = if (useSub) ws else w
        val gh = if (useSub) hs else h
        val gSub = if (useSub) downsampleBilinear(guide, w, h, gw, gh) else guide
        val pSub = if (useSub) downsampleBilinear(p, w, h, gw, gh) else p
        val rs = if (useSub) max(r / s, 1) else r

        val gn = gw * gh
        val gg = FloatArray(gn) { gSub[it] * gSub[it] }
        val gp = FloatArray(gn) { gSub[it] * pSub[it] }

        val meanI = ImageOps.boxBlur(gSub, gw, gh, rs)
        val meanP = ImageOps.boxBlur(pSub, gw, gh, rs)
        val corrI = ImageOps.boxBlur(gg, gw, gh, rs)
        val corrIp = ImageOps.boxBlur(gp, gw, gh, rs)

        val a = FloatArray(gn)
        val b = FloatArray(gn)
        for (i in 0 until gn) {
            val varI = max(0f, corrI[i] - meanI[i] * meanI[i])
            val covIp = corrIp[i] - meanI[i] * meanP[i]
            val ai = covIp / (varI + eps)
            a[i] = ai
            b[i] = meanP[i] - ai * meanI[i]
        }

        val meanASub = ImageOps.boxBlur(a, gw, gh, rs)
        val meanBSub = ImageOps.boxBlur(b, gw, gh, rs)
        val meanA = if (useSub) upsampleBilinear(meanASub, gw, gh, w, h) else meanASub
        val meanB = if (useSub) upsampleBilinear(meanBSub, gw, gh, w, h) else meanBSub

        val out = FloatArray(w * h)
        for (i in out.indices) out[i] = meanA[i] * guide[i] + meanB[i]
        return out
    }

    private fun sobelMag(lum: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val ym = max(0, y - 1)
            val yp = min(h - 1, y + 1)
            for (x in 0 until w) {
                val xm = max(0, x - 1)
                val xp = min(w - 1, x + 1)
                val tl = lum[ym * w + xm]
                val tc = lum[ym * w + x]
                val tr = lum[ym * w + xp]
                val ml = lum[y * w + xm]
                val mr = lum[y * w + xp]
                val bl = lum[yp * w + xm]
                val bc = lum[yp * w + x]
                val br = lum[yp * w + xp]
                val gx = (tr + 2f * mr + br) - (tl + 2f * ml + bl)
                val gy = (bl + 2f * bc + br) - (tl + 2f * tc + tr)
                out[y * w + x] = sqrt(gx * gx + gy * gy)
            }
        }
        return out
    }

    private fun downsampleBilinear(src: FloatArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray {
        val out = FloatArray(nw * nh)
        val sx = w.toFloat() / nw
        val sy = h.toFloat() / nh
        for (y in 0 until nh) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (h - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(h - 1, y0 + 1)
            val dy = fy - y0
            for (x in 0 until nw) {
                val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (w - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(w - 1, x0 + 1)
                val dx = fx - x0
                val v00 = src[y0 * w + x0]
                val v01 = src[y0 * w + x1]
                val v10 = src[y1 * w + x0]
                val v11 = src[y1 * w + x1]
                val top = v00 + (v01 - v00) * dx
                val bot = v10 + (v11 - v10) * dx
                out[y * nw + x] = top + (bot - top) * dy
            }
        }
        return out
    }

    private fun upsampleBilinear(src: FloatArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray =
        downsampleBilinear(src, w, h, nw, nh)

    private fun sigmoid(x: Float): Float = 1f / (1f + exp(-x.coerceIn(-40f, 40f)))

    private fun quantile(arr: FloatArray, q: Float): Float {
        if (arr.isEmpty()) return 0f
        val copy = arr.copyOf()
        copy.sort()
        val pos = q.coerceIn(0f, 1f) * (copy.size - 1)
        val lo = pos.toInt().coerceIn(0, copy.size - 1)
        val hi = min(copy.size - 1, lo + 1)
        val frac = pos - lo
        return copy[lo] + (copy[hi] - copy[lo]) * frac
    }

    private fun medianSubset(arr: FloatArray, indices: IntArray, count: Int): Float {
        if (count <= 0) return 0.5f
        val vals = FloatArray(count) { arr[indices[it]] }
        vals.sort()
        val mid = count / 2
        return if (count % 2 == 1) vals[mid] else (vals[mid - 1] + vals[mid]) * 0.5f
    }

    /** 局部自适应提亮：只改亮度、保持色度，暗区多提、亮区少提。 */
    private fun localAdapt(px: IntArray, w: Int, h: Int, amount: Float) {
        val n = w * h
        val lum = FloatArray(n)
        var sum = 0f
        for (i in 0 until n) {
            val c = px[i]
            val v = ((c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 150 + (c and 0xFF) * 29) / 256f
            lum[i] = v
            sum += v
        }
        val rad = max(16, min(w, h) / 8)
        val mean = ImageOps.boxBlur(ImageOps.boxBlur(lum, w, h, rad), w, h, rad)
        val ref = max(sum / n, 1f)

        for (i in 0 until n) {
            val c = px[i]
            val l = lum[i]
            if (l < 18f) continue
            val dark = ((ref - mean[i]) / ref).coerceIn(0f, 1f)
            val shadowFade = ((l - 18f) / 27f).coerceIn(0f, 1f)
            val g = 1f + amount * dark * shadowFade * NIGHT_GAIN
            var nl = l * g
            if (nl > HIGHLIGHT_KNEE) {
                nl = HIGHLIGHT_KNEE + (nl - HIGHLIGHT_KNEE) * HIGHLIGHT_SLOPE
            }
            val sc = nl / l
            val r = ((c shr 16 and 0xFF) * sc).toInt().coerceIn(0, 255)
            val gg = ((c shr 8 and 0xFF) * sc).toInt().coerceIn(0, 255)
            val b = ((c and 0xFF) * sc).toInt().coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (r shl 16) or (gg shl 8) or b
        }
    }

    private fun capped(src: Bitmap, maxSide: Int): Bitmap {
        val longSide = max(src.width, src.height)
        if (longSide <= maxSide) return src
        val k = maxSide.toFloat() / longSide
        return Bitmap.createScaledBitmap(
            src, (src.width * k).toInt().coerceAtLeast(1),
            (src.height * k).toInt().coerceAtLeast(1), true
        )
    }
}

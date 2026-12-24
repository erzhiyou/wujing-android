package com.wujing.app

import android.content.Context
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * 离线去雾与深度估计推理引擎。
 *
 * - 去雾：`models/dehazeformer_mct.tflite`（DehazeFormer-MCT，MIT 许可），
 *   在 256×256 上预测 72 通道曲线参数，再通过三线性插值映射到全分辨率（无放大发糊）。
 * - 深度：`models/depth_anything_v2_small_quantized.onnx`（Depth Anything V2 Small，Apache-2.0 许可），
 *   在 252×252 上估计相对视差（越大越近），用于远景雾感保留。
 */
class DclEngine(
    context: Context,
    val feedW: Int = 640,
    val feedH: Int = 192,
    val backend: Backend = Backend.XNNPACK
) {

    enum class Backend(val label: String) {
        CPU("CPU"),
        XNNPACK("XNNPACK"),
        NNAPI("NNAPI")
    }

    companion object {
        private const val TAG = "Wujing"
        private const val DEHAZE_ASSET = "models/dehazeformer_mct.tflite"
        private const val DEPTH_ASSET = "models/depth_anything_v2_small_quantized.onnx"
        private const val MCT_SIZE = 256
        private const val MCT_LEVELS = 8
        private const val DEPTH_SIZE = 252

        private val IMAGENET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val IMAGENET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        private val CURVE_WORKERS: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        private val CURVE_POOL: ThreadPoolExecutor = ThreadPoolExecutor(
            CURVE_WORKERS,
            CURVE_WORKERS,
            15L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue()
        ) { r ->
            Thread(r, "wujing-mct-curve").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }

        /**
         * DehazeFormer-MCT 主机端三线性曲线映射（等价于 PyTorch `F.grid_sample(..., 'bilinear', 'border', align_corners=True)`）。
         *
         * @param feedArgb 原图或 feed 分辨率 ARGB 像素
         * @param curves 形状 `[3(out), 3(in), levels(8), ts, ts]` 展平后的一维数组
         * @return CHW 顺序的 RGB 浮点数组，范围 `[-1f, 1f]`
         */
        internal fun mctCurveMap(
            feedArgb: IntArray, w: Int, h: Int,
            curves: FloatArray, ts: Int = MCT_SIZE, levels: Int = MCT_LEVELS
        ): FloatArray {
            if (w <= 0 || h <= 0) return FloatArray(0)
            val planeOut = w * h
            val out = FloatArray(3 * planeOut)
            val tsPlane = ts * ts
            val levelStride = levels * tsPlane
            val maxCoord = ts - 1
            val maxLevel = levels - 1
            val inv255 = 1f / 255f
            val invW = if (w > 1) maxCoord.toFloat() / (w - 1) else 0f
            val invH = if (h > 1) maxCoord.toFloat() / (h - 1) else 0f

            val x0Arr = IntArray(w)
            val x1Arr = IntArray(w)
            val wxArr = FloatArray(w)
            for (x in 0 until w) {
                val fx = x * invW
                val x0 = fx.toInt().coerceIn(0, maxCoord)
                x0Arr[x] = x0
                x1Arr[x] = min(maxCoord, x0 + 1)
                wxArr[x] = fx - x0
            }

            fun processRows(yStart: Int, yEnd: Int) {
                for (y in yStart until yEnd) {
                    val fy = y * invH
                    val y0 = fy.toInt().coerceIn(0, maxCoord)
                    val y1 = min(maxCoord, y0 + 1)
                    val wy = fy - y0
                    val omwy = 1f - wy
                    val rowBase = y * w
                    val y0Off = y0 * ts
                    val y1Off = y1 * ts

                    for (x in 0 until w) {
                        val x0 = x0Arr[x]
                        val x1 = x1Arr[x]
                        val wx = wxArr[x]
                        val omwx = 1f - wx

                        val w00 = omwx * omwy
                        val w01 = wx * omwy
                        val w10 = omwx * wy
                        val w11 = wx * wy

                        val p000 = y0Off + x0
                        val p001 = y0Off + x1
                        val p010 = y1Off + x0
                        val p011 = y1Off + x1

                        val c = feedArgb[rowBase + x]
                        val rIn = ((c shr 16) and 0xFF) * inv255
                        val gIn = ((c shr 8) and 0xFF) * inv255
                        val bIn = (c and 0xFF) * inv255

                        var rSum = 0f
                        var gSum = 0f
                        var bSum = 0f

                        for (ic in 0 until 3) {
                            val vNorm = if (ic == 0) rIn else if (ic == 1) gIn else bIn
                            val fz = vNorm * maxLevel
                            val z0 = fz.toInt().coerceIn(0, maxLevel)
                            val z1 = min(maxLevel, z0 + 1)
                            val wz = fz - z0
                            val omwz = 1f - wz

                            val z0Off = z0 * tsPlane
                            val z1Off = z1 * tsPlane

                            val b0 = ic * levelStride
                            val b0z0 = b0 + z0Off
                            val b0z1 = b0 + z1Off
                            val r0 = curves[b0z0 + p000] * w00 + curves[b0z0 + p001] * w01 +
                                curves[b0z0 + p010] * w10 + curves[b0z0 + p011] * w11
                            val r1 = curves[b0z1 + p000] * w00 + curves[b0z1 + p001] * w01 +
                                curves[b0z1 + p010] * w10 + curves[b0z1 + p011] * w11
                            rSum += r0 * omwz + r1 * wz

                            val b1 = (3 + ic) * levelStride
                            val b1z0 = b1 + z0Off
                            val b1z1 = b1 + z1Off
                            val g0 = curves[b1z0 + p000] * w00 + curves[b1z0 + p001] * w01 +
                                curves[b1z0 + p010] * w10 + curves[b1z0 + p011] * w11
                            val g1 = curves[b1z1 + p000] * w00 + curves[b1z1 + p001] * w01 +
                                curves[b1z1 + p010] * w10 + curves[b1z1 + p011] * w11
                            gSum += g0 * omwz + g1 * wz

                            val b2 = (6 + ic) * levelStride
                            val b2z0 = b2 + z0Off
                            val b2z1 = b2 + z1Off
                            val bl0 = curves[b2z0 + p000] * w00 + curves[b2z0 + p001] * w01 +
                                curves[b2z0 + p010] * w10 + curves[b2z0 + p011] * w11
                            val bl1 = curves[b2z1 + p000] * w00 + curves[b2z1 + p001] * w01 +
                                curves[b2z1 + p010] * w10 + curves[b2z1 + p011] * w11
                            bSum += bl0 * omwz + bl1 * wz
                        }

                        val outIdx = rowBase + x
                        out[outIdx] = if (rSum.isFinite()) rSum.coerceIn(-1f, 1f) else 0f
                        out[planeOut + outIdx] = if (gSum.isFinite()) gSum.coerceIn(-1f, 1f) else 0f
                        out[2 * planeOut + outIdx] = if (bSum.isFinite()) bSum.coerceIn(-1f, 1f) else 0f
                    }
                }
            }

            if (planeOut >= 64_000 && h >= CURVE_WORKERS * 4) {
                val workers = CURVE_WORKERS
                val futures = ArrayList<Future<*>>(workers - 1)
                for (t in 1 until workers) {
                    val yStart = h * t / workers
                    val yEnd = h * (t + 1) / workers
                    futures.add(CURVE_POOL.submit { processRows(yStart, yEnd) })
                }
                var firstErr: Throwable? = null
                try {
                    processRows(0, h / workers)
                } catch (e: Throwable) {
                    firstErr = e
                }
                for (f in futures) {
                    try {
                        f.get()
                    } catch (e: ExecutionException) {
                        if (firstErr == null) firstErr = e.cause ?: e
                    } catch (e: Throwable) {
                        if (firstErr == null) firstErr = e
                    }
                }
                if (firstErr != null) throw firstErr
            } else {
                processRows(0, h)
            }
            return out
        }
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val dehazeInterpreter: Interpreter
    private val depthSession: OrtSession
    private val mctPlane = MCT_SIZE * MCT_SIZE
    private val mctInBuf: ByteBuffer = ByteBuffer.allocateDirect(3 * mctPlane * 4).order(ByteOrder.nativeOrder())
    private val mctOutBuf: ByteBuffer = ByteBuffer.allocateDirect(72 * mctPlane * 4).order(ByteOrder.nativeOrder())
    private val mctCurves = FloatArray(72 * mctPlane)

    init {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val tflOpts = Interpreter.Options().apply {
            setNumThreads(threads)
            setUseXNNPACK(backend == Backend.XNNPACK || backend == Backend.CPU)
        }
        val interp = Interpreter(loadMappedAsset(context, DEHAZE_ASSET), tflOpts)
        try {
            depthSession = options().use { env.createSession(readAsset(context, DEPTH_ASSET), it) }
            dehazeInterpreter = interp
        } catch (t: Throwable) {
            interp.close()
            throw t
        }
    }

    private fun loadMappedAsset(context: Context, name: String): MappedByteBuffer {
        context.assets.openFd(name).use { fd ->
            FileInputStream(fd.fileDescriptor).use { fis ->
                return fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    fd.startOffset,
                    fd.declaredLength
                )
            }
        }
    }

    private fun options(): OrtSession.SessionOptions {
        val opts = OrtSession.SessionOptions()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        opts.setIntraOpNumThreads(if (backend == Backend.XNNPACK) 1 else threads)
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        when (backend) {
            Backend.XNNPACK -> runCatching {
                opts.addXnnpack(mapOf("intra_op_num_threads" to "$threads"))
            }.onFailure { Log.w(TAG, "XNNPACK 不可用：${it.message}") }
            Backend.NNAPI -> runCatching {
                opts.addNnapi()
            }.onFailure { Log.w(TAG, "NNAPI 不可用：${it.message}") }
            Backend.CPU -> Unit
        }
        return opts
    }

    private fun readAsset(context: Context, name: String): ByteArray =
        context.assets.open(name).use { it.readBytes() }

    /**
     * 对一张 feedW x feedH 的 ARGB 图做一次推理。
     *
     * @return dehazeRgb 去雾结果（长度 3*W*H，RGB 顺序，-1..1）
     *         disp 相对视差（长度 W*H，数值越大越近）
     */
    fun run(feedArgb: IntArray): Result {
        val plane = feedW * feedH
        require(feedArgb.size == plane) { "输入尺寸必须为 ${feedW}x${feedH}" }

        // 1. DehazeFormer-MCT (LiteRT, 256x256 -> 72x256x256 -> 曲线映射回 feedW x feedH)
        val t0 = System.nanoTime()
        mctInBuf.clear()
        fillResizedMctInput(feedArgb, feedW, feedH, MCT_SIZE, MCT_SIZE, mctInBuf.asFloatBuffer())
        mctOutBuf.clear()
        dehazeInterpreter.run(mctInBuf, mctOutBuf)
        mctOutBuf.rewind()
        mctOutBuf.asFloatBuffer().get(mctCurves)
        val mctRgb = mctCurveMap(feedArgb, feedW, feedH, mctCurves)
        val t1 = System.nanoTime()

        // 2. 自研 ARP-DCP 物理先验 + 双机制物理-神经融合（夜景暗部自动退回纯 MCT）
        val prior = Dcp.analyzePhysicsPrior(feedArgb, feedW, feedH)
        val fusion = Dcp.fusePhysicsNeuralDetailed(feedArgb, mctRgb, prior, feedW, feedH)
        val dehazeOut = fusion.rgb
        val t1b = System.nanoTime()

        // 3. Depth Anything V2 Small (ONNX Runtime, 252x252 -> feedW x feedH)
        val depthPlane = DEPTH_SIZE * DEPTH_SIZE
        val depthIn = FloatArray(3 * depthPlane)
        fillResizedImageNetInput(feedArgb, feedW, feedH, DEPTH_SIZE, DEPTH_SIZE, depthIn)
        val depthShape = longArrayOf(1, 3, DEPTH_SIZE.toLong(), DEPTH_SIZE.toLong())
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(depthIn), depthShape)
        val dispRaw = FloatArray(depthPlane)
        try {
            depthSession.run(mapOf("pixel_values" to tensor)).use { res ->
                flattenDepth(res[0].value, DEPTH_SIZE, DEPTH_SIZE, dispRaw)
            }
        } finally {
            tensor.close()
        }
        val dispOut = resizeFloatBilinear(dispRaw, DEPTH_SIZE, DEPTH_SIZE, feedW, feedH)
        val t2 = System.nanoTime()

        val mctMs = (t1 - t0) / 1_000_000
        val arpMs = (t1b - t1) / 1_000_000
        val depthMs = (t2 - t1b) / 1_000_000
        Log.d(
            TAG,
            "infer ${feedW}x${feedH} ${backend.label}: mct ${mctMs}ms fuse ${arpMs}ms depth ${depthMs}ms"
        )
        return Result(dehazeOut, dispOut, mctRgb, fusion.stats, mctMs, arpMs, depthMs)
    }

    /**
     * 照片全分辨率推理：
     * 1. MCT 在 256×256 预测曲线参数，直接三线性映射到 fullW × fullH 原图（无任何低分辨率放大发糊）；
     * 2. ARP-DCP 在 fullW × fullH 上提取物理先验并与 MCT 融合；
     * 3. Depth Anything V2 Small 在与 FeedMeta 一致的 depthFeedArgb（必要时已旋转并加边）上输出 feedW × feedH 相对视差。
     */
    fun runFullPhoto(
        fullArgb: IntArray, fullW: Int, fullH: Int,
        depthFeedArgb: IntArray? = null, depthW: Int = fullW, depthH: Int = fullH
    ): Result {
        val fullPlane = fullW * fullH
        require(fullArgb.size == fullPlane) { "原图尺寸必须为 ${fullW}x${fullH}" }

        val t0 = System.nanoTime()
        mctInBuf.clear()
        fillResizedMctInput(fullArgb, fullW, fullH, MCT_SIZE, MCT_SIZE, mctInBuf.asFloatBuffer())
        mctOutBuf.clear()
        dehazeInterpreter.run(mctInBuf, mctOutBuf)
        mctOutBuf.rewind()
        mctOutBuf.asFloatBuffer().get(mctCurves)
        val mctRgb = mctCurveMap(fullArgb, fullW, fullH, mctCurves)
        val t1 = System.nanoTime()

        val prior = Dcp.analyzePhysicsPrior(fullArgb, fullW, fullH)
        val fusion = Dcp.fusePhysicsNeuralDetailed(fullArgb, mctRgb, prior, fullW, fullH)
        val dehazeOut = fusion.rgb
        val t1b = System.nanoTime()

        val dSrc = depthFeedArgb ?: fullArgb
        val dW = if (depthFeedArgb != null) depthW else fullW
        val dH = if (depthFeedArgb != null) depthH else fullH
        require(dSrc.size == dW * dH) { "深度输入尺寸必须为 ${dW}x${dH}" }
        val depthPlane = DEPTH_SIZE * DEPTH_SIZE
        val depthIn = FloatArray(3 * depthPlane)
        fillResizedImageNetInput(dSrc, dW, dH, DEPTH_SIZE, DEPTH_SIZE, depthIn)
        val depthShape = longArrayOf(1, 3, DEPTH_SIZE.toLong(), DEPTH_SIZE.toLong())
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(depthIn), depthShape)
        val dispRaw = FloatArray(depthPlane)
        try {
            depthSession.run(mapOf("pixel_values" to tensor)).use { res ->
                flattenDepth(res[0].value, DEPTH_SIZE, DEPTH_SIZE, dispRaw)
            }
        } finally {
            tensor.close()
        }
        val dispOut = resizeFloatBilinear(dispRaw, DEPTH_SIZE, DEPTH_SIZE, feedW, feedH)
        val t2 = System.nanoTime()

        val mctMs = (t1 - t0) / 1_000_000
        val arpMs = (t1b - t1) / 1_000_000
        val depthMs = (t2 - t1b) / 1_000_000
        Log.d(
            TAG,
            "inferPhoto full=${fullW}x${fullH} disp=${feedW}x${feedH} ${backend.label}: " +
                "mct ${mctMs}ms fuse ${arpMs}ms depth ${depthMs}ms"
        )
        return Result(dehazeOut, dispOut, mctRgb, fusion.stats, mctMs, arpMs, depthMs)
    }

    private fun fillResizedMctInput(
        argb: IntArray, sw: Int, sh: Int, dw: Int, dh: Int, out: FloatBuffer
    ) {
        val dPlane = dw * dh
        val sx = sw.toFloat() / dw
        val sy = sh.toFloat() / dh
        for (y in 0 until dh) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(sh - 1, y0 + 1)
            val dy = fy - y0
            for (x in 0 until dw) {
                val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(sw - 1, x0 + 1)
                val dx = fx - x0
                val c00 = argb[y0 * sw + x0]
                val c01 = argb[y0 * sw + x1]
                val c10 = argb[y1 * sw + x0]
                val c11 = argb[y1 * sw + x1]
                val idx = y * dw + x
                val r = bilerpChan(c00, c01, c10, c11, 16, dx, dy) / 255f * 2f - 1f
                val g = bilerpChan(c00, c01, c10, c11, 8, dx, dy) / 255f * 2f - 1f
                val b = bilerpChan(c00, c01, c10, c11, 0, dx, dy) / 255f * 2f - 1f
                out.put(idx, r)
                out.put(dPlane + idx, g)
                out.put(2 * dPlane + idx, b)
            }
        }
    }

    private fun fillResizedImageNetInput(
        argb: IntArray, sw: Int, sh: Int, dw: Int, dh: Int, out: FloatArray
    ) {
        val dPlane = dw * dh
        val sx = sw.toFloat() / dw
        val sy = sh.toFloat() / dh
        for (y in 0 until dh) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(sh - 1, y0 + 1)
            val dy = fy - y0
            for (x in 0 until dw) {
                val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(sw - 1, x0 + 1)
                val dx = fx - x0
                val c00 = argb[y0 * sw + x0]
                val c01 = argb[y0 * sw + x1]
                val c10 = argb[y1 * sw + x0]
                val c11 = argb[y1 * sw + x1]
                val idx = y * dw + x
                out[idx] = (bilerpChan(c00, c01, c10, c11, 16, dx, dy) / 255f - IMAGENET_MEAN[0]) / IMAGENET_STD[0]
                out[dPlane + idx] = (bilerpChan(c00, c01, c10, c11, 8, dx, dy) / 255f - IMAGENET_MEAN[1]) / IMAGENET_STD[1]
                out[2 * dPlane + idx] = (bilerpChan(c00, c01, c10, c11, 0, dx, dy) / 255f - IMAGENET_MEAN[2]) / IMAGENET_STD[2]
            }
        }
    }

    private fun bilerpChan(
        c00: Int, c01: Int, c10: Int, c11: Int, shift: Int, dx: Float, dy: Float
    ): Float {
        val v00 = ((c00 shr shift) and 0xFF).toFloat()
        val v01 = ((c01 shr shift) and 0xFF).toFloat()
        val v10 = ((c10 shr shift) and 0xFF).toFloat()
        val v11 = ((c11 shr shift) and 0xFF).toFloat()
        val top = v00 + (v01 - v00) * dx
        val bot = v10 + (v11 - v10) * dx
        return top + (bot - top) * dy
    }

    @Suppress("UNCHECKED_CAST")
    private fun flattenDepth(value: Any, w: Int, h: Int, out: FloatArray) {
        val n = value as? Array<*> ?: throw IllegalStateException("未预期的深度输出类型：${value.javaClass.name}")
        val first = n[0] as? Array<*> ?: throw IllegalStateException("深度输出维度不足")
        val rows: Array<*> = if (first.isNotEmpty() && first[0] is FloatArray) {
            first
        } else {
            first[0] as Array<*>
        }
        for (y in 0 until h) {
            val row = rows[y] as FloatArray
            System.arraycopy(row, 0, out, y * w, w)
        }
    }

    private fun resizeFloatBilinear(
        src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int
    ): FloatArray {
        if (sw == dw && sh == dh) return src.copyOf()
        val out = FloatArray(dw * dh)
        val sx = sw.toFloat() / dw
        val sy = sh.toFloat() / dh
        for (y in 0 until dh) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(sh - 1, y0 + 1)
            val dy = fy - y0
            for (x in 0 until dw) {
                val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(sw - 1, x0 + 1)
                val dx = fx - x0
                val v00 = src[y0 * sw + x0]
                val v01 = src[y0 * sw + x1]
                val v10 = src[y1 * sw + x0]
                val v11 = src[y1 * sw + x1]
                val top = v00 + (v01 - v00) * dx
                val bot = v10 + (v11 - v10) * dx
                out[y * dw + x] = top + (bot - top) * dy
            }
        }
        return out
    }

    fun close() {
        try {
            dehazeInterpreter.close()
        } finally {
            depthSession.close()
        }
    }

    class Result(
        val dehazeRgb: FloatArray,
        val disp: FloatArray,
        val pureMctRgb: FloatArray = dehazeRgb,
        val fusionStats: Dcp.FusionStats? = null,
        val mctMs: Long = 0L,
        val arpMs: Long = 0L,
        val depthMs: Long = 0L
    )
}

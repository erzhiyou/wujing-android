package com.wujing.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.util.Log
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 处理流水线（v5.0 物理-神经融合管线）。
 *
 * 阶段 A（runPass）：对片段逐帧跑一次混合推理（DehazeFormer-MCT + 自研 ARP-DCP + Depth Anything V2），结果写入 FrameStore。
 * 阶段 B（renderAll / renderOne）：按用户参数从缓存合成，不重跑模型。
 */
class Processor(private val context: Context) {

    /** 阶段 A：逐帧离线推理与融合并缓存。 */
    fun runPass(
        uri: Uri,
        startMs: Long,
        endMs: Long,
        maxFrames: Int,
        store: FrameStore,
        feedW: Int = 640,
        feedH: Int = 192,
        backend: DclEngine.Backend = DclEngine.Backend.CPU,
        keyGap: Int = 0,
        checkActive: () -> Unit = {},
        onProgress: (Float, String) -> Unit
    ) {
        val retriever = MediaMetadataRetriever()
        var engine: DclEngine? = null
        try {
            checkActive()
            retriever.setDataSource(context, uri)
            checkActive()
            val model = DclEngine(context, feedW, feedH, backend)
            engine = model
            checkActive()
            val spanUs = (endMs - startMs) * 1000L
            require(spanUs > 0) { "片段时长无效" }

            // 尽量按原片帧率取帧，避免重复帧造成的卡顿；超出上限时再均匀抽稀。
            val srcFps = VideoFrames.sourceFps(retriever)
            val count = FrameSampling.count(endMs - startMs, srcFps, maxFrames)
            val stepUs = spanUs / count
            val times = LongArray(count) { startMs * 1000L + it * stepUs }
            val fps = (count * 1_000_000f / spanUs).coerceIn(1f, 120f)

            val thumbs = ArrayList<IntArray>(count)
            val keyIdx = ArrayList<Int>()
            var meta: FeedMeta? = null
            var fullW = 0
            var fullH = 0
            val tStart = System.nanoTime()

            // 第一遍：解码全部帧并落盘，同时挑出关键帧。
            // 关键帧之间画面变化不大时不必逐帧跑模型，细节仍取自每帧自己的原片。
            var lastKeyThumb: IntArray? = null
            for (i in 0 until count) {
                checkActive()
                val bmp = VideoFrames.frameAt(retriever, times[i])
                    ?: throw IllegalStateException("第 $i 帧解码失败")
                try {
                    if (i == 0) {
                        fullW = bmp.width
                        fullH = bmp.height
                    }
                    saveBitmap(bmp, store.fullPath(i), 95)

                    val (feed, m) = VideoFrames.makeFeed(bmp, feedW, feedH)
                    meta = m
                    saveArgb(feed, feedW, feedH, store.origPath(i), 97, false)
                    val thumb = VideoFrames.thumbGray(feed, feedW, feedH)
                    thumbs.add(thumb)

                    val needKey = keyGap <= 0 || keyIdx.isEmpty() ||
                        (i - keyIdx.last()) >= keyGap ||
                        meanAbsDiff(thumb, lastKeyThumb!!) >= REUSE_MOTION
                    if (needKey) {
                        keyIdx.add(i)
                        lastKeyThumb = thumb
                    }
                } finally {
                    bmp.recycle()
                }
                onProgress(0.35f * (i + 1) / count, "解码与取帧 ${i + 1}/$count")
            }

            // 第二遍：只对关键帧跑模型。
            val keyDisp = ArrayList<FloatArray>(keyIdx.size)
            for (k in keyIdx.indices) {
                checkActive()
                val raw = store.loadOrig(keyIdx[k])
                val res = model.run(raw)
                checkActive()
                // 关键帧的模型输出先落盘，第三遍用它算“去雾增益图”
                saveArgb(
                    dehazeToArgb(res.dehazeRgb, feedW * feedH), feedW, feedH,
                    store.dehazePath(keyIdx[k]), 97, false
                )
                keyDisp.add(res.disp)
                onProgress(
                    0.35f + 0.5f * (k + 1) / keyIdx.size,
                    "模型推理 ${k + 1}/${keyIdx.size}（共 $count 帧）"
                )
            }

            // 归一化区间取自关键帧，整段统一，避免逐帧归一化造成远景分区漂移
            val sample = ArrayList<Float>()
            for (d in keyDisp) {
                for (k in d.indices step 7) {
                    val v = d[k]
                    if (v.isFinite()) sample.add(v)
                }
            }
            val lo: Float
            val hi: Float
            if (sample.isEmpty()) {
                lo = 0f
                hi = 1f
            } else {
                val sorted = sample.sorted()
                lo = sorted[(sorted.size * 2 / 100).coerceIn(0, sorted.size - 1)]
                val eps = max(1e-6f, abs(lo) * 1e-5f)
                hi = max(sorted[(sorted.size * 98 / 100).coerceIn(0, sorted.size - 1)], lo + eps)
            }

            // 切镜检测：相邻帧灰度差显著增大
            val cuts = ArrayList<Int>()
            cuts.add(0)
            for (i in 1 until thumbs.size) {
                var diff = 0f
                val a = thumbs[i]
                val b = thumbs[i - 1]
                for (k in a.indices) diff += abs(a[k] - b[k])
                diff /= a.size
                if (diff > 28f) cuts.add(i)
            }

            // 第三遍：把关键帧的“去雾增益图”迁移到每一帧。
            // 直接插值去雾图像会在镜头运动时产生重影（两帧错位叠加）；
            // 增益图是低频的，插值后作用在当前帧原片上，边缘结构保持当前帧自己的。
            var a = 0
            var ratioA: FloatArray? = null
            var ratioB: FloatArray? = null
            var idxA = -1
            var idxB = -1
            for (i in 0 until count) {
                checkActive()
                while (a + 1 < keyIdx.size && keyIdx[a + 1] <= i) a++
                val b = min(a + 1, keyIdx.size - 1)
                if (idxA != keyIdx[a]) {
                    ratioA = gainMap(
                        store.loadOrig(keyIdx[a]), store.loadDehaze(keyIdx[a]), feedW, feedH
                    )
                    idxA = keyIdx[a]
                }
                if (idxB != keyIdx[b]) {
                    ratioB = gainMap(
                        store.loadOrig(keyIdx[b]), store.loadDehaze(keyIdx[b]), feedW, feedH
                    )
                    idxB = keyIdx[b]
                }
                val disp: FloatArray
                val ratio: FloatArray = if (a == b || keyIdx[a] == i) {
                    disp = keyDisp[a]
                    ratioA!!
                } else {
                    val t = (i - keyIdx[a]).toFloat() / (keyIdx[b] - keyIdx[a]).toFloat()
                    disp = lerp(keyDisp[a], keyDisp[b], t)
                    lerp(ratioA!!, ratioB!!, t)
                }

                saveArgb(
                    applyGain(store.loadOrig(i), ratio), feedW, feedH,
                    store.dehazePath(i), 97, false
                )
                val px = IntArray(disp.size)
                for (k in disp.indices) {
                    val rawDisp = if (disp[k].isFinite()) disp[k] else lo
                    val n = ((rawDisp - lo) / (hi - lo)).coerceIn(0f, 1f)
                    val v = (n * 255).toInt()
                    px[k] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
                saveArgb(px, feedW, feedH, store.dispPath(i), 100, true)
                onProgress(0.85f + 0.15f * (i + 1) / count, "写入缓存 ${i + 1}/$count")
            }
            val inferred = keyIdx.size

            val elapsedMs = (System.nanoTime() - tStart) / 1_000_000
            checkActive()
            store.writeMeta(
                count, fps, fullW, fullH, cuts, lo, hi, times, meta!!, uri.toString(),
                inferred, elapsedMs
            )
            Log.d(
                "Wujing",
                "runPass 完成：${count} 帧，其中推理 $inferred 帧，耗时 ${elapsedMs}ms"
            )
        } finally {
            try {
                engine?.close()
            } finally {
                retriever.release()
            }
        }
    }

    /**
     * 去雾增益图 = 去雾结果 ÷ 原片（逐通道），再做小半径平滑。
     * 它描述的是“这一处该提亮/去雾多少”，与画面内容解耦，因此可以跨帧迁移。
     */
    private fun gainMap(orig: IntArray, dehaze: IntArray, w: Int, h: Int): FloatArray {
        val plane = w * h
        val out = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val o = orig[i]
            val d = dehaze[i]
            out[i] = (d shr 16 and 0xFF) / max(6f, (o shr 16 and 0xFF).toFloat())
            out[plane + i] = (d shr 8 and 0xFF) / max(6f, (o shr 8 and 0xFF).toFloat())
            out[2 * plane + i] = (d and 0xFF) / max(6f, (o and 0xFF).toFloat())
        }
        return blur3(out, w, h, 2)
    }

    private fun applyGain(orig: IntArray, ratio: FloatArray): IntArray {
        val plane = orig.size
        val out = IntArray(plane)
        for (i in 0 until plane) {
            val o = orig[i]
            val r = ((o shr 16 and 0xFF) * ratio[i]).toInt().coerceIn(0, 255)
            val g = ((o shr 8 and 0xFF) * ratio[plane + i]).toInt().coerceIn(0, 255)
            val b = ((o and 0xFF) * ratio[2 * plane + i]).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    /** 对三个通道平面分别做可分离盒式模糊。 */
    private fun blur3(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val plane = w * h
        val out = FloatArray(src.size)
        for (c in 0 until 3) {
            val base = c * plane
            val tmp = FloatArray(plane)
            for (y in 0 until h) {
                val row = base + y * w
                val pre = FloatArray(w + 1)
                for (x in 0 until w) pre[x + 1] = pre[x] + src[row + x]
                for (x in 0 until w) {
                    val lo = max(0, x - r)
                    val hi = min(w - 1, x + r)
                    tmp[y * w + x] = (pre[hi + 1] - pre[lo]) / (hi - lo + 1)
                }
            }
            for (x in 0 until w) {
                val pre = FloatArray(h + 1)
                for (y in 0 until h) pre[y + 1] = pre[y] + tmp[y * w + x]
                for (y in 0 until h) {
                    val lo = max(0, y - r)
                    val hi = min(h - 1, y + r)
                    out[base + y * w + x] = (pre[hi + 1] - pre[lo]) / (hi - lo + 1)
                }
            }
        }
        return out
    }

    private fun lerp(x: FloatArray, y: FloatArray, t: Float): FloatArray {
        val out = FloatArray(x.size)
        for (i in x.indices) out[i] = x[i] + (y[i] - x[i]) * t
        return out
    }

    private fun meanAbsDiff(a: IntArray, b: IntArray): Float {
        if (a.size != b.size) return Float.MAX_VALUE
        var d = 0f
        for (k in a.indices) d += abs(a[k] - b[k])
        return d / a.size
    }

    /** 读取原片帧率：优先用帧数与时长推算，取不到时退回 30。 */
    /** 阶段 B：逐帧合成。必须按帧序调用，切镜处自动重置平滑状态。 */
    class FrameRenderer(
        private val store: FrameStore,
        private val params: BlendParams,
        private val maxLongSide: Int = 1920
    ) {
        private var prev: FloatArray? = null

        fun render(i: Int): Bitmap {
            val orig = store.loadOrig(i)
            val deh = store.loadDehaze(i)
            val disp = store.loadDisp(i)
            var w = Blender.weights(disp, params, store.feedW, store.feedH)
            if (store.cuts.contains(i)) prev = null
            w = Blender.smooth(w, prev, params.smoothLevel)
            prev = w
            val blended = Blender.blendFeed(orig, deh, w)
            val full = store.loadFull(i) ?: throw IllegalStateException("原始帧缺失：$i")
            // 推理像素越少，放大倍数越大；用更强的原片细节回填补偿锐度。
            val detailEff = boostedDetail(params.detail, store.feedW * store.feedH)
            val bmp = Blender.compose(blended, store.meta!!, full, detailEff)
            full.recycle()
            return capResolution(bmp)
        }

        /** 导出分辨率上限：超过长边上限时缩小，控制编码耗时与内存。0 表示不限制。 */
        private fun capResolution(bmp: Bitmap): Bitmap {
            if (maxLongSide <= 0) return bmp
            val longSide = max(bmp.width, bmp.height)
            if (longSide <= maxLongSide) return bmp
            val scale = maxLongSide.toFloat() / longSide
            val out = Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (out !== bmp) bmp.recycle()
            return out
        }
    }

    /**
     * 照片去雾：解码一次、推理一次，返回可反复调节的会话对象。
     * 与视频走同一条模型链路，只是不需要跨帧平滑。
     */
    fun analyzePhoto(
        uri: Uri,
        budget: Int = 640 * 192,
        maxLongSide: Int = PhotoSession.MAX_LONG_SIDE,
        checkActive: () -> Unit = {}
    ): PhotoSession {
        checkActive()
        val src = decodePhoto(uri, maxLongSide)
        try {
            checkActive()
            val rotated = src.height > src.width * 1.05f
            val aw = if (rotated) src.height else src.width
            val ah = if (rotated) src.width else src.height
            val (fw, fh) = VideoFrames.fitFeed(aw, ah, budget)
            val (feed, meta) = VideoFrames.makeFeed(src, fw, fh)
            val fullW = src.width
            val fullH = src.height
            val fullPx = IntArray(fullW * fullH)
            src.getPixels(fullPx, 0, fullW, 0, 0, fullW, fullH)
            checkActive()
            val engine = DclEngine(context, fw, fh, DclEngine.Backend.CPU)
            val res = try {
                engine.runFullPhoto(fullPx, fullW, fullH, feed, fw, fh)
            } finally {
                engine.close()
            }
            checkActive()
            val dehazeArgb = dehazeToArgb(res.dehazeRgb, fullW * fullH)
            val pureMctArgb = dehazeToArgb(res.pureMctRgb, fullW * fullH)
            // 与视频一致：整张图统一归一化后存成灰度，Blender 按 0..255 读取
            val finiteDisp = res.disp.filter { it.isFinite() }.sorted()
            val lo: Float
            val hi: Float
            if (finiteDisp.isEmpty()) {
                lo = 0f
                hi = 1f
            } else {
                lo = finiteDisp[(finiteDisp.size * 2 / 100).coerceIn(0, finiteDisp.size - 1)]
                val eps = max(1e-6f, abs(lo) * 1e-5f)
                hi = max(finiteDisp[(finiteDisp.size * 98 / 100).coerceIn(0, finiteDisp.size - 1)], lo + eps)
            }
            val disp8 = IntArray(res.disp.size)
            for (k in res.disp.indices) {
                val rawDisp = if (res.disp[k].isFinite()) res.disp[k] else lo
                val v = (((rawDisp - lo) / (hi - lo)).coerceIn(0f, 1f) * 255).toInt()
                disp8[k] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            return PhotoSession(
                src, fullPx, dehazeArgb, disp8, meta, pureMctArgb,
                res.fusionStats, res.mctMs, res.arpMs, res.depthMs
            )
        } catch (t: Throwable) {
            if (!src.isRecycled) src.recycle()
            throw t
        }
    }

    /** 按长边上限解码并精确缩放，同时自动纠正 EXIF 方向，避免超大照片撑爆内存。 */
    internal fun decodePhoto(uri: Uri, maxLongSide: Int = PhotoSession.MAX_LONG_SIDE): Bitmap {
        val cap = max(256, maxLongSide)
        val cr = context.contentResolver
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        val longSide = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longSide / (sample * 2) >= cap) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = cr.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, opts)
        } ?: throw IllegalStateException("无法解码这张照片")
        val oriented = VideoFrames.applyExifOrientation(context, uri, bmp)
        val orientedLong = max(oriented.width, oriented.height)
        if (orientedLong <= cap) return oriented
        val scale = cap.toFloat() / orientedLong
        val nw = max(1, (oriented.width * scale).toInt())
        val nh = max(1, (oriented.height * scale).toInt())
        val scaled = Bitmap.createScaledBitmap(oriented, nw, nh, true)
        if (scaled !== oriented && !oriented.isRecycled) oriented.recycle()
        return scaled
    }

    /** 单帧预览：只算一帧，不做跨帧平滑。 */
    fun renderOne(store: FrameStore, index: Int, params: BlendParams): Bitmap {
        require(store.count > 0) { "缓存为空" }
        val i = index.coerceIn(0, store.count - 1)
        val w = Blender.weights(store.loadDisp(i), params, store.feedW, store.feedH)
        val blended = Blender.blendFeed(store.loadOrig(i), store.loadDehaze(i), w)
        val full = store.loadFull(i) ?: throw IllegalStateException("原始帧缺失：$i")
        val detailEff = boostedDetail(params.detail, store.feedW * store.feedH)
        val bmp = Blender.compose(blended, store.meta!!, full, detailEff)
        full.recycle()
        return bmp
    }

    fun originalOne(store: FrameStore, index: Int): Bitmap? {
        if (store.count <= 0) return null
        return store.loadFull(index.coerceIn(0, store.count - 1))
    }

    /**
     * 去雾权重热力图：偏蓝=基本保留原片（雾感保留），偏橙=去雾力度大。
     * 用来看“远景雾感保留”到底作用在画面的哪些区域。
     */
    fun weightMapOne(store: FrameStore, index: Int, params: BlendParams): Bitmap {
        require(store.count > 0) { "缓存为空" }
        val i = index.coerceIn(0, store.count - 1)
        val meta = store.meta ?: throw IllegalStateException("缺少画面映射信息")
        val w = Blender.weights(store.loadDisp(i), params, store.feedW, store.feedH)
        val heat = Blender.weightHeat(w, store.feedW, store.feedH)
        // 与合成一致：裁掉填充边、竖屏转回原方向，再放大到原始尺寸
        var arr = Blender.crop(heat, meta.feedW, meta.feedH, meta.padL, meta.padT, meta.nw, meta.nh)
        var aw = meta.nw
        var ah = meta.nh
        if (meta.rotated) {
            val r = Blender.rotateCcw(arr, aw, ah)
            arr = r.first
            val nw = ah
            val nh = aw
            aw = nw
            ah = nh
        }
        val small = toBitmap(arr, aw, ah)
        val full = store.loadFull(i) ?: throw IllegalStateException("原始帧缺失：$i")
        val up = Bitmap.createScaledBitmap(small, full.width, full.height, true)
        if (up !== small) small.recycle()
        // 叠在原片上：既能看出分区在哪，又不至于完全看不出画面内容
        val out = ImageOps.overlay(full, up, 0.5f)
        full.recycle()
        up.recycle()
        return out
    }

    /** 单帧暗通道：全分辨率求解，不经过模型。 */
    fun dcpOne(
        store: FrameStore, index: Int, params: BlendParams, lift: Float, night: Boolean
    ): Bitmap {
        require(store.count > 0) { "缓存为空" }
        val i = index.coerceIn(0, store.count - 1)
        val full = store.loadFull(i) ?: throw IllegalStateException("原始帧缺失：$i")
        val out = Dcp.dehaze(full, params.strength, lift, 0.95f, night)
        full.recycle()
        return out
    }

    /** 暗通道的左右分屏对比。 */
    fun splitDcpOne(
        store: FrameStore, index: Int, params: BlendParams, ratio: Float, lift: Float,
        night: Boolean
    ): Bitmap {
        require(store.count > 0) { "缓存为空" }
        val i = index.coerceIn(0, store.count - 1)
        val original = store.loadFull(i) ?: throw IllegalStateException("原始帧缺失：$i")
        val processed = Dcp.dehaze(original, params.strength, lift, 0.95f, night)
        val left = if (original.width == processed.width && original.height == processed.height) {
            original
        } else {
            Bitmap.createScaledBitmap(original, processed.width, processed.height, true)
        }
        val out = Blender.splitCompose(left, processed, ratio)
        if (left !== original) left.recycle()
        original.recycle()
        processed.recycle()
        return out
    }

    /** 左右分屏对比：左侧原片，右侧处理结果。 */
    fun splitOne(store: FrameStore, index: Int, params: BlendParams, ratio: Float): Bitmap {
        require(store.count > 0) { "缓存为空" }
        val i = index.coerceIn(0, store.count - 1)
        val original = store.loadFull(i) ?: throw IllegalStateException("原始帧缺失：$i")
        val processed = renderOne(store, i, params)
        if (original.width != processed.width || original.height != processed.height) {
            val fixed = Bitmap.createScaledBitmap(original, processed.width, processed.height, true)
            original.recycle()
            val out = Blender.splitCompose(fixed, processed, ratio)
            fixed.recycle()
            processed.recycle()
            return out
        }
        val out = Blender.splitCompose(original, processed, ratio)
        original.recycle()
        processed.recycle()
        return out
    }

    /**
     * 并排对比帧：左原片、右处理结果，中间分割线并标注文字。
     * 导出后可直接用于演示与评测，避免答辩时来回切换两个视频。
     */
    fun sideBySideOne(store: FrameStore, index: Int, params: BlendParams, maxLongSide: Int = 1920): Bitmap {
        require(store.count > 0) { "缓存为空" }
        val i = index.coerceIn(0, store.count - 1)
        val original = store.loadFull(i) ?: throw IllegalStateException("原始帧缺失：$i")
        var processed: Bitmap? = null
        var left: Bitmap? = null
        return try {
            processed = renderOne(store, i, params)
            val maxSingleW = max(2, maxLongSide / 2)
            val scale = min(1f, min(maxSingleW.toFloat() / processed.width, maxLongSide.toFloat() / processed.height))
            val w = max(2, (processed.width * scale).toInt() and 1.inv())
            val h = max(2, (processed.height * scale).toInt() and 1.inv())
            val rightBmp = if (processed.width == w && processed.height == h) processed
            else Bitmap.createScaledBitmap(processed, w, h, true)
            try {
                left = if (original.width == w && original.height == h) original
                else Bitmap.createScaledBitmap(original, w, h, true)
                val canvas = android.graphics.Bitmap.createBitmap(w * 2, h, Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(canvas)
                val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                c.drawBitmap(left, 0f, 0f, paint)
                c.drawBitmap(rightBmp, w.toFloat(), 0f, paint)
                // 分割线
                c.drawRect(w - 2f, 0f, w + 2f, h.toFloat(),
                    android.graphics.Paint().apply { color = 0xFFFFFFFF.toInt() })
                // 角标：白底黑字，任何画面上都看得清
                val tag = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF202830.toInt()
                    textSize = h * 0.06f
                    typeface = android.graphics.Typeface.create(
                        "sans-serif-medium", android.graphics.Typeface.NORMAL
                    )
                }
                val box = android.graphics.Paint().apply { color = 0xCCFFFFFF.toInt() }
                fun label(text: String, x: Float) {
                    val tw = tag.measureText(text)
                    val th = h * 0.06f
                    c.drawRect(x, 0f, x + tw + th * 0.8f, th * 1.5f, box)
                    c.drawText(text, x + th * 0.4f, th * 1.1f, tag)
                }
                label("原片", h * 0.03f)
                label("雾镜", w + h * 0.03f)
                canvas
            } finally {
                if (rightBmp !== processed && !rightBmp.isRecycled) rightBmp.recycle()
            }
        } finally {
            if (left != null && left !== original && !left.isRecycled) left.recycle()
            if (!original.isRecycled) original.recycle()
            if (processed != null && !processed.isRecycled) processed.recycle()
        }
    }

    /** 相对深度可视化（近处亮），仅用于检查分区是否合理，不代表真实距离。 */
    fun depthOne(store: FrameStore, index: Int): Bitmap {
        require(store.count > 0) { "缓存为空" }
        val i = index.coerceIn(0, store.count - 1)
        val disp = store.loadDisp(i)
        val px = IntArray(disp.size)
        for (k in disp.indices) {
            val v = disp[k] and 0xFF
            val r = (v * 0.95f).toInt()
            val g = (v * 0.45f).toInt()
            val b = (min(255, 40 + v / 3))
            px[k] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val meta = store.meta
        val small: Bitmap
        if (meta != null) {
            var arr = Blender.crop(px, meta.feedW, meta.feedH, meta.padL, meta.padT, meta.nw, meta.nh)
            var aw = meta.nw
            var ah = meta.nh
            if (meta.rotated) {
                val r = Blender.rotateCcw(arr, aw, ah)
                arr = r.first
                val nw = ah
                val nh = aw
                aw = nw
                ah = nh
            }
            small = toBitmap(arr, aw, ah)
        } else {
            small = toBitmap(px, store.feedW, store.feedH)
        }
        val out = Bitmap.createScaledBitmap(small, store.width, store.height, true)
        if (out !== small) small.recycle()
        return out
    }

    private fun dehazeToArgb(rgb: FloatArray, plane: Int): IntArray {
        val out = IntArray(plane)
        for (i in 0 until plane) {
            val r = (((rgb[i] + 1f) / 2f) * 255f).toInt().coerceIn(0, 255)
            val g = (((rgb[plane + i] + 1f) / 2f) * 255f).toInt().coerceIn(0, 255)
            val b = (((rgb[2 * plane + i] + 1f) / 2f) * 255f).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    private fun toBitmap(px: IntArray, w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    /** 保存位图，不回收，由调用方决定生命周期。 */
    private fun saveBitmap(bmp: Bitmap, file: File, quality: Int) {
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
    }

    /** 由像素数组生成临时位图并保存，保存后立即回收。 */
    private fun saveArgb(px: IntArray, w: Int, h: Int, file: File, quality: Int, png: Boolean) {
        val bmp = toBitmap(px, w, h)
        try {
            FileOutputStream(file).use {
                bmp.compress(
                    if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
                    quality, it
                )
            }
        } finally {
            bmp.recycle()
        }
    }

    companion object {
        /**
         * 三档预设。参数来自 23 号雾天序列上的扫参，按"主观观感 + 无参考指标"折中，
         * 不是随手填的：clear 全量去雾、natural 保留约三成远景、misty 保留八成远景。
         * 四个值依次是 强度 / 远景雾感保留 / 细节回填 / 平滑档位。
         */
        val MODES = mapOf(
            "clear" to BlendParams(1.0f, 0.0f, 0.6f, 2),
            "natural" to BlendParams(0.7f, 0.35f, 0.7f, 2),
            "misty" to BlendParams(0.85f, 0.8f, 0.7f, 2)
        )
        val MODE_LABELS = mapOf(
            "clear" to "清晰优先",
            "natural" to "自然修复",
            "misty" to "保留雾感"
        )
        val COLOR_BG = Color.parseColor("#F5F7F8")

        /**
         * 缩略图平均灰度差低于该值才允许复用上一次推理结果。
         *
         * 早期定在 6，89 帧的素材实跑 69 帧，几乎等于没省；放到 12 之后只推理 25 帧，
         * 运动镜头里也看不出"复用"的痕迹。继续放大会开始出现轻微的重量感，
         * 所以没有取更宽松的值。
         */
        const val REUSE_MOTION = 12f
    }
}

/** 推理像素越少，越依赖原片细节来补锐度。 */
internal fun boostedDetail(detail: Float, pixels: Int): Float = when {
    pixels <= 40_000 -> min(1f, detail * 1.45f)
    pixels <= 70_000 -> min(1f, detail * 1.25f)
    else -> detail
}

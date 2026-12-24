package com.wujing.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * 一次离线去雾推理（物理-神经融合 + 相对深度）的结果缓存。
 *
 * 参数调节（强度、远景雾感、细节、平滑）只读缓存重新合成，不重跑模型。
 * 全部文件保存在应用缓存目录，可随时清理。
 */
class FrameStore(val dir: File) {

    var count: Int = 0
        private set
    var fps: Float = 24f
        private set
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var cuts: List<Int> = emptyList()
        private set
    /**
     * 深度图写盘时使用的归一化区间（整段 2% / 98% 分位）。
     *
     * 归一化在 [Processor.runPass] 写 p_*.png 那一步就完成了，落盘的是 0..255 的相对视差；
     * 读盘侧（[Blender.farMask]）直接按 0..255 反相，不再做第二次归一化，否则同一段区间
     * 会被压两遍，远景权重整体漂移。
     *
     * 这两个值保留下来是为了复现与排查：换模型、换素材之后可以核对区间有没有明显变化。
     */
    var dispLo: Float = 0f
        private set
    var dispHi: Float = 1f
        private set
    var timesUs: LongArray = LongArray(0)
        private set
    var meta: FeedMeta? = null
        private set
    /** 本次推理使用的模型分辨率，合成时必须一致。 */
    var feedW: Int = 640
        private set
    var feedH: Int = 192
        private set
    /** 原视频 Uri：重启后仍需它才能复制音轨。 */
    var srcUri: String? = null
        private set
    /** 实际跑过模型推理的帧数（其余帧复用了关键帧结果）。 */
    var inferred: Int = 0
        private set
    /** 整段处理耗时，含解码与存盘。 */
    var elapsedMs: Long = 0L
        private set

    init {
        dir.mkdirs()
    }

    fun fullPath(i: Int) = File(dir, "full_$i.jpg")
    fun origPath(i: Int) = File(dir, "o_$i.jpg")
    fun dehazePath(i: Int) = File(dir, "d_$i.jpg")
    fun dispPath(i: Int) = File(dir, "p_$i.png")

    fun writeMeta(
        count: Int, fps: Float, width: Int, height: Int, cuts: List<Int>,
        lo: Float, hi: Float, timesUs: LongArray, meta: FeedMeta, srcUri: String? = null,
        inferred: Int = 0, elapsedMs: Long = 0L
    ) {
        val o = JSONObject().apply {
            put("count", count)
            put("fps", fps.toDouble())
            put("width", width)
            put("height", height)
            put("cuts", JSONArray(cuts))
            put("lo", lo.toDouble())
            put("hi", hi.toDouble())
            put("times", JSONArray(timesUs.map { it }))
            put("nw", meta.nw)
            put("nh", meta.nh)
            put("padL", meta.padL)
            put("padT", meta.padT)
            put("rotated", meta.rotated)
            put("feedW", meta.feedW)
            put("feedH", meta.feedH)
            put("srcUri", srcUri ?: "")
            put("inferred", inferred)
            put("elapsedMs", elapsedMs)
        }
        val tmp = File(dir, "meta.json.tmp")
        val dst = File(dir, "meta.json")
        val bak = File(dir, "meta.json.bak")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(dst)) {
            bak.delete()
            val backedUp = dst.exists() && dst.renameTo(bak)
            if (!tmp.renameTo(dst)) {
                if (backedUp) bak.renameTo(dst)
                tmp.delete()
                throw IOException("写入 meta.json 失败")
            }
            if (backedUp) bak.delete()
        }
        this.count = count
        this.fps = fps
        this.width = width
        this.height = height
        this.cuts = cuts
        this.dispLo = lo
        this.dispHi = hi
        this.timesUs = timesUs
        this.meta = meta
        this.feedW = meta.feedW
        this.feedH = meta.feedH
        this.srcUri = srcUri
        this.inferred = inferred
        this.elapsedMs = elapsedMs
    }

    fun loadMeta(): Boolean {
        val f = File(dir, "meta.json")
        if (!f.exists()) return false
        val o = JSONObject(f.readText())
        // 先全部解析到局部变量并校验，成功后再统一写入对象字段，防止半残状态。
        val lo = o.getDouble("lo").toFloat()
        val hi = o.getDouble("hi").toFloat()
        if (!lo.isFinite() || !hi.isFinite() || hi <= lo) {
            Log.w("Wujing", "meta 的归一化区间异常：lo=$lo hi=$hi，判为不可用")
            return false
        }
        val newCount = o.getInt("count")
        val newFps = o.getDouble("fps").toFloat()
        val newWidth = o.getInt("width")
        val newHeight = o.getInt("height")
        val newCuts = o.getJSONArray("cuts").let { arr -> (0 until arr.length()).map { arr.getInt(it) } }
        val t = o.getJSONArray("times")
        val newTimes = LongArray(t.length()) { t.getLong(it) }
        val newMeta = FeedMeta(
            o.getInt("nw"), o.getInt("nh"), o.getInt("padL"), o.getInt("padT"),
            o.getBoolean("rotated"),
            o.optInt("feedW", 640), o.optInt("feedH", 192)
        )
        val newSrcUri = o.optString("srcUri", "").takeIf { it.isNotEmpty() }
        val newInferred = o.optInt("inferred", 0)
        val newElapsed = o.optLong("elapsedMs", 0L)

        count = newCount
        fps = newFps
        width = newWidth
        height = newHeight
        cuts = newCuts
        dispLo = lo
        dispHi = hi
        timesUs = newTimes
        meta = newMeta
        feedW = newMeta.feedW
        feedH = newMeta.feedH
        srcUri = newSrcUri
        inferred = newInferred
        elapsedMs = newElapsed
        return true
    }

    /** 仅检查元数据与所有帧文件是否完整，不解码大图。用于提交前后与启动恢复。 */
    fun isComplete(): Boolean {
        val ok = try {
            loadMeta() && count in 2..FrameSampling.MAX_FRAMES &&
                width > 0 && height > 0 && feedW > 0 && feedH > 0 &&
                meta?.let { m ->
                    m.nw > 0 && m.nh > 0 && m.padL >= 0 && m.padT >= 0 &&
                        m.padL + m.nw <= feedW && m.padT + m.nh <= feedH
                } == true &&
                fps.isFinite() && fps > 0 && timesUs.size == count &&
                (1 until timesUs.size).all { timesUs[it] > timesUs[it - 1] } &&
                (0 until count).all { i ->
                    listOf(fullPath(i), origPath(i), dehazePath(i), dispPath(i))
                        .all { it.isFile && it.length() > 0 }
                }
        } catch (e: Exception) {
            // 这里吞掉异常是故意的：完整性校验失败只表示"这份缓存不能用"，
            // 不该让启动流程因为一个坏目录而崩掉。但必须留日志——否则用户看到
            // "上次的工程不见了"，本地却没有任何线索。
            Log.w("Wujing", "缓存完整性校验失败：${dir.name}", e)
            false
        }
        if (!ok) resetMemory()
        return ok
    }

    fun loadOrig(i: Int): IntArray = readPixels(origPath(i))
    fun loadDehaze(i: Int): IntArray = readPixels(dehazePath(i))
    fun loadDisp(i: Int): IntArray = readPixels(dispPath(i))
    fun loadFull(i: Int): Bitmap? = BitmapFactory.decodeFile(fullPath(i).absolutePath)

    private fun readPixels(f: File): IntArray {
        val bmp = BitmapFactory.decodeFile(f.absolutePath)
            ?: throw IllegalStateException("缓存帧缺失：${f.name}")
        return try {
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            px
        } finally {
            bmp.recycle()
        }
    }

    private fun resetMemory() {
        count = 0
        fps = 24f
        width = 0
        height = 0
        cuts = emptyList()
        dispLo = 0f
        dispHi = 1f
        timesUs = LongArray(0)
        meta = null
        srcUri = null
        feedW = 640
        feedH = 192
        inferred = 0
        elapsedMs = 0L
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
        // 同时清掉残留的事务备份目录，避免后续 recover 因备份残缺而永久失败。
        val oldDir = File(dir.parentFile, dir.name + "_old")
        if (oldDir.exists()) oldDir.deleteRecursively()
        // 内存中的元数据必须一起清空，否则界面仍会按旧帧数去读已删除的缓存。
        resetMemory()
    }

    fun sizeBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L
}

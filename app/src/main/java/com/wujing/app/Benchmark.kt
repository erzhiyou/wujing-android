package com.wujing.app

import android.content.Context
import android.util.Log

/**
 * 实机推理性能测试。
 *
 * 用合成画面测量单帧耗时，不依赖具体素材；模型加载时间不计入统计。
 * 结果用于选择默认推理分辨率，也可在答辩时展示设备实测数据。
 */
object Benchmark {

    data class Row(
        val width: Int,
        val height: Int,
        val backend: String,
        val msPerFrame: Long,
        val ok: Boolean,
        val note: String = ""
    )

    val PRESETS = listOf(
        Triple("高清 640×192", 640, 192),
        Triple("均衡 448×128", 448, 128),
        Triple("极速 320×96", 320, 96)
    )

    private fun sampleFeed(w: Int, h: Int): IntArray {
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = (x * 255 / maxOf(1, w - 1))
                val g = (y * 255 / maxOf(1, h - 1))
                val b = ((x + y) * 255 / maxOf(1, w + h - 2))
                px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return px
    }

    /** 测一个组合：预热一次，再取 frames 次平均。 */
    fun measure(
        context: Context,
        w: Int,
        h: Int,
        backend: DclEngine.Backend,
        frames: Int = 3
    ): Row {
        var engine: DclEngine? = null
        return try {
            engine = DclEngine(context, w, h, backend)
            val feed = sampleFeed(w, h)
            engine.run(feed)
            val t0 = System.nanoTime()
            repeat(frames) { engine.run(feed) }
            val ms = (System.nanoTime() - t0) / 1_000_000 / frames
            Log.i("Wujing", "BENCH ${w}x${h} ${backend.label} = ${ms} ms/frame")
            Row(w, h, backend.label, ms, true)
        } catch (e: Throwable) {
            Log.w("Wujing", "BENCH ${w}x${h} ${backend.label} FAILED ${e.message}")
            Row(w, h, backend.label, 0, false, e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { engine?.close() }
        }
    }

    fun report(context: Context, checkActive: () -> Unit = {}): List<Row> {
        val out = ArrayList<Row>()
        for ((_, w, h) in PRESETS) {
            checkActive()
            out.add(measure(context, w, h, DclEngine.Backend.XNNPACK))
            checkActive()
            out.add(measure(context, w, h, DclEngine.Backend.CPU))
        }
        return out
    }
}

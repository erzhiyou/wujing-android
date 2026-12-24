package com.wujing.app

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 使用独立测试缓存，不修改用户的正式工程、参数或相册。
 *
 * 素材说明：
 * - short38.mp4：H.264、38 帧、约 1.6 秒，来自 App 自身导出；
 * - sampling300.mp4：早期用 OpenCV 写成 mp4v 的 300 帧长片段，
 *   在本机 MediaMetadataRetriever 上做跨段精确定位解码会卡死（D 状态），已不用于默认用例。
 *
 * 两个用例都带 JUnit 超时，防止原生解码偶发卡住时无限等待。
 */
@RunWith(AndroidJUnit4::class)
class ProcessorDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext

    private fun withFixture(asset: String, block: (File, File) -> Unit) {
        val root = File(context.cacheDir, "pipeline_test_" + java.util.UUID.randomUUID())
        root.mkdirs()
        try {
            val source = File(root, asset)
            inst.context.assets.open(asset).use { input ->
                source.outputStream().use { output -> input.copyTo(output) }
            }
            block(root, source)
        } finally {
            root.deleteRecursively()
        }
    }

    /** 预算小于素材帧数时，应按预算均匀采样整段，而不是截断尾部；提交后目录完整。 */
    @Test(timeout = 120_000)
    fun smallBudgetSamplesWholeClipAndCommitsCompleteDirectory() = withFixture("short38.mp4") { root, source ->
        val uri = Uri.fromFile(source)
        val info = VideoFrames.probe(context, uri)
        val budget = 12
        val stage = FrameStore(File(root, "stage"))
        val expected = FrameSampling.count(info.durationMs, info.sourceFps, budget)
        Processor(context).runPass(uri, 0, info.durationMs, budget, stage,
            320, 96, DclEngine.Backend.CPU, 4) { _, _ -> }
        assertEquals(budget, expected)
        assertEquals(expected, stage.count)
        assertTrue(stage.isComplete())
        // 整段均匀采样：最后一个时间点应落在全片 90% 之后，而不是只取开头
        assertTrue(stage.timesUs.last() > info.durationMs * 1000L * 9 / 10)
        val current = File(root, "current")
        CacheTransaction(current).commit(stage.dir) { FrameStore(it).isComplete() }
        assertTrue(FrameStore(current).isComplete())
        assertFalse(stage.dir.exists())
    }

    @Test(timeout = 120_000)
    fun cancelledInferenceStopsBeforeMetadataAndPreservesExistingCache() = withFixture("short38.mp4") { root, source ->
        val old = File(root, "current").apply { mkdirs() }
        val marker = File(old, "keep.txt").apply { writeText("old project") }
        val before = marker.readBytes()
        val stage = FrameStore(File(root, "stage"))
        val task = Job()
        var inferredProgress = 0
        try {
            Processor(context).runPass(Uri.fromFile(source), 0, 1600, FrameSampling.MAX_FRAMES,
                stage, 320, 96, DclEngine.Backend.CPU, 0,
                checkActive = { task.ensureActive() }) { _, text ->
                if (text.startsWith("模型推理")) {
                    inferredProgress++
                    task.cancel()
                }
            }
            fail("Cancelled processing must not finish")
        } catch (_: CancellationException) {
            assertEquals(1, inferredProgress)
            assertFalse(File(stage.dir, "meta.json").exists())
            assertArrayEquals(before, marker.readBytes())
        }
    }
}

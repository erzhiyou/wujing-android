package com.wujing.app

import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DatasetDeviceTest {

    @Test(timeout = 120_000)
    fun realDatasetImagesRunThroughFullAndroidPipeline() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val processor = Processor(context)
        val params = Processor.MODES["clear"]!!

        for (asset in listOf("dense_01.png", "ohaze_01.png")) {
            val tmp = File(context.cacheDir, asset)
            try {
                inst.context.assets.open(asset).use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                val t0 = System.nanoTime()
                val session = processor.analyzePhoto(Uri.fromFile(tmp), 640 * 480)
                val tAnalyze = (System.nanoTime() - t0) / 1_000_000
                try {
                    val t1 = System.nanoTime()
                    val hybrid = session.processed(params, pureNeural = false)
                    val tHybrid = (System.nanoTime() - t1) / 1_000_000

                    val t2 = System.nanoTime()
                    val mct = session.processed(params, pureNeural = true)
                    val tMct = (System.nanoTime() - t2) / 1_000_000

                    val t3 = System.nanoTime()
                    val dcp = Dcp.dehaze(session.full, params.strength, 0.4f, 0.95f, false)
                    val tDcp = (System.nanoTime() - t3) / 1_000_000

                    assertEquals(session.width, hybrid.width)
                    assertEquals(session.height, hybrid.height)
                    assertEquals(session.width, mct.width)
                    assertEquals(session.height, mct.height)
                    assertTrue(dcp.width > 0 && dcp.height > 0)

                    Log.i(
                        "WujingDatasetTest",
                        "$asset (${session.width}x${session.height}): " +
                            "analyze=${tAnalyze}ms, hybrid=${tHybrid}ms, mct=${tMct}ms, arp_dcp=${tDcp}ms"
                    )
                    hybrid.recycle()
                    mct.recycle()
                    dcp.recycle()
                } finally {
                    session.recycle()
                }
            } finally {
                tmp.delete()
            }
        }
    }
}

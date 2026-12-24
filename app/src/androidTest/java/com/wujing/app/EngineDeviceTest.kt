package com.wujing.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EngineDeviceTest {

    @Test(timeout = 60_000)
    fun mctAndDepthAnythingRunCleanlyOnDevice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val w = 320
        val h = 192
        val engine = DclEngine(context, w, h, DclEngine.Backend.CPU)
        try {
            val argb = IntArray(w * h) { i ->
                val v = (i % 256)
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            val res = engine.run(argb)
            assertEquals(3 * w * h, res.dehazeRgb.size)
            assertEquals(w * h, res.disp.size)
            for (v in res.dehazeRgb) {
                assertTrue("dehazeRgb not finite: $v", v.isFinite())
                assertTrue("dehazeRgb out of [-1,1]: $v", v in -1f..1f)
            }
            for (v in res.disp) {
                assertTrue("disp not finite: $v", v.isFinite())
            }
        } finally {
            engine.close()
        }
    }
}

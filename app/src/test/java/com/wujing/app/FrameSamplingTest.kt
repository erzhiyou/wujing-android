package com.wujing.app

import org.junit.Assert.*
import org.junit.Test

class FrameSamplingTest {
    @Test fun budgetIsSharedAndCoversWholeSpan() {
        assertEquals(96, FrameSampling.count(12500, 24f))
        assertEquals(96, FrameSampling.count(5000, 24f))
        assertEquals(38, FrameSampling.count(1600, 23.8f))
        assertEquals(48, FrameSampling.count(1600, 30f))
        assertEquals(96, FrameSampling.count(12500, 24f, 240))
    }
    @Test fun metadataFpsWinsOverCaptureFps() {
        assertEquals(23.8f, FrameSampling.sourceFps(10000, 238, 60f), 0.001f)
        assertEquals(60f, FrameSampling.sourceFps(0, 0, 60f), 0f)
        assertEquals(30f, FrameSampling.sourceFps(0, 0, Float.NaN), 0f)
    }
    @Test fun invalidFpsAndTinySpanAreSafe() {
        assertEquals(30, FrameSampling.count(1000, Float.NaN))
        assertEquals(2, FrameSampling.count(1, 30f))
    }
    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptySpan() { FrameSampling.count(0, 24f) }
}

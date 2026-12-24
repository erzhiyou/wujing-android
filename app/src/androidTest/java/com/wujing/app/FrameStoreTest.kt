package com.wujing.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class FrameStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private fun populateDummyFrames(store: FrameStore, count: Int) {
        for (i in 0 until count) {
            listOf(store.fullPath(i), store.origPath(i), store.dehazePath(i), store.dispPath(i))
                .forEach { it.writeBytes(byteArrayOf(1)) }
        }
    }

    @Test
    fun writeMetaWritesAtomicallyWithoutLeavingTmp() {
        val dir = temp.newFolder("atomic")
        val store = FrameStore(dir)
        val meta = FeedMeta(nw = 320, nh = 180, padL = 0, padT = 6, rotated = false, feedW = 320, feedH = 192)
        store.writeMeta(
            count = 2,
            fps = 24f,
            width = 1920,
            height = 1080,
            cuts = listOf(0),
            lo = 0.1f,
            hi = 0.9f,
            timesUs = longArrayOf(0L, 41_666L),
            meta = meta
        )
        assertTrue(File(dir, "meta.json").isFile)
        assertFalse(File(dir, "meta.json.tmp").exists())
        assertTrue(store.loadMeta())
    }

    @Test
    fun isCompleteRejectsOutOfBoundsMetaAndResetsMemory() {
        val dir = temp.newFolder("oob")
        val store = FrameStore(dir)
        populateDummyFrames(store, 2)
        val badMeta = FeedMeta(nw = 300, nh = 180, padL = 40, padT = 0, rotated = false, feedW = 320, feedH = 192)
        store.writeMeta(
            count = 2,
            fps = 24f,
            width = 1920,
            height = 1080,
            cuts = listOf(0),
            lo = 0.1f,
            hi = 0.9f,
            timesUs = longArrayOf(0L, 41_666L),
            meta = badMeta
        )

        assertFalse(store.isComplete())
        assertEquals(0, store.count)
        assertNull(store.meta)
    }

    @Test
    fun isCompleteRejectsNonPositiveMetaDimensionsAndResetsMemory() {
        val dir = temp.newFolder("zero")
        val store = FrameStore(dir)
        populateDummyFrames(store, 2)
        val badMeta = FeedMeta(nw = 0, nh = 180, padL = 0, padT = 0, rotated = false, feedW = 320, feedH = 192)
        store.writeMeta(
            count = 2,
            fps = 24f,
            width = 1920,
            height = 1080,
            cuts = listOf(0),
            lo = 0.1f,
            hi = 0.9f,
            timesUs = longArrayOf(0L, 41_666L),
            meta = badMeta
        )

        assertFalse(store.isComplete())
        assertEquals(0, store.count)
        assertNull(store.meta)
    }
}

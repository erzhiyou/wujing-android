package com.wujing.app

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CacheTransactionTest {
    @get:Rule val temp = TemporaryFolder()
    private fun cache(name: String, value: String): File = File(temp.root, name).apply {
        mkdirs()
        File(this, "meta.json").writeText(value)
        File(this, "frame").writeText(value)
    }
    private fun complete(dir: File) = File(dir, "meta.json").isFile && File(dir, "frame").isFile
    private fun value(dir: File) = File(dir, "meta.json").readText()

    @Test fun successReplacesWholeDirectory() {
        val current = cache("cache", "old")
        File(current, "stale-frame").writeText("old")
        val staged = cache("staged", "new")
        CacheTransaction(current).commit(staged, ::complete)
        assertEquals("new", value(current))
        assertFalse(File(current, "stale-frame").exists())
        assertFalse(staged.exists())
        assertFalse(File(temp.root, "cache_old").exists())
    }
    @Test fun failedNewRenameRollsBackOld() {
        val current = cache("cache", "old")
        val staged = cache("staged", "new")
        val tx = CacheTransaction(current) { a, b -> if (a == staged) false else a.renameTo(b) }
        assertThrows(java.io.IOException::class.java) { tx.commit(staged, ::complete) }
        assertEquals("old", value(current))
        assertEquals("new", value(staged))
    }
    @Test fun failedOldRenameLeavesEverythingUntouched() {
        val current = cache("cache", "old")
        val staged = cache("staged", "new")
        val tx = CacheTransaction(current) { _, _ -> false }
        assertThrows(java.io.IOException::class.java) { tx.commit(staged, ::complete) }
        assertEquals("old", value(current))
        assertEquals("new", value(staged))
    }
    @Test fun incompleteStageCannotReplaceOld() {
        val current = cache("cache", "old")
        val staged = cache("staged", "new")
        File(staged, "frame").delete()
        assertThrows(java.io.IOException::class.java) { CacheTransaction(current).commit(staged, ::complete) }
        assertEquals("old", value(current))
    }
    @Test fun startupRecoversInterruptedCommit() {
        cache("cache_old", "old")
        val current = File(temp.root, "cache")
        CacheTransaction(current).recover(::complete)
        assertEquals("old", value(current))
    }
    @Test fun startupKeepsCompletedNewCommit() {
        cache("cache_old", "old")
        val current = cache("cache", "new")
        CacheTransaction(current).recover(::complete)
        assertEquals("new", value(current))
        assertFalse(File(temp.root, "cache_old").exists())
    }
    @Test fun failedRollbackKeepsBackupForNextStartup() {
        val current = cache("cache", "old")
        val staged = cache("staged", "new")
        val backup = File(temp.root, "cache_old")
        val tx = CacheTransaction(current) { a, b ->
            if (a == staged || a == backup) false else a.renameTo(b)
        }
        assertThrows(java.io.IOException::class.java) { tx.commit(staged, ::complete) }
        assertEquals("old", value(backup))
        CacheTransaction(current).recover(::complete)
        assertEquals("old", value(current))
    }
    @Test fun recoverIsolatesBrokenCurrentWithoutOverwritingBackup() {
        cache("cache_old", "old")
        val current = cache("cache", "broken")
        File(current, "frame").delete()
        CacheTransaction(current).recover(::complete)
        assertEquals("old", value(current))
        assertTrue(temp.root.listFiles()!!.any { it.name.startsWith("cache_failed_") })
    }
}

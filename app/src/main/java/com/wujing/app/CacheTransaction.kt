package com.wujing.app

import java.io.File
import java.io.IOException

/**
 * 同一父目录内提交完整工程：旧目录留作备份，新目录整体改名。
 * 两次改名不是单次原子事务，因此启动时必须先 recover，再创建正式 FrameStore。
 * move 可注入，便于在 JVM 测试中验证磁盘改名失败与回滚。
 */
class CacheTransaction(
    private val current: File,
    private val move: (File, File) -> Boolean = { from, to -> from.renameTo(to) }
) {
    private val previous = File(current.parentFile, current.name + "_old")

    fun recover(isComplete: (File) -> Boolean) {
        if (!previous.exists()) return
        if (current.isDirectory && isComplete(current)) {
            // 新目录已提交，旧目录只是残留备份。清理失败也不丢任何有效工程。
            previous.deleteRecursively()
            return
        }
        if (!isComplete(previous)) throw IOException("备份工程不完整，保留目录待恢复")
        if (current.exists()) {
            // 不覆盖不完整的新目录，留在独立路径供排查。
            val failed = File(current.parentFile, current.name + "_failed_" + java.util.UUID.randomUUID())
            if (!move(current, failed)) throw IOException("无法隔离未完成工程，备份仍保留")
        }
        if (!move(previous, current)) throw IOException("无法恢复旧工程，备份仍保留")
    }

    fun commit(staged: File, isComplete: (File) -> Boolean) {
        require(staged.canonicalFile.parentFile == current.canonicalFile.parentFile) {
            "工程提交必须位于同一父目录"
        }
        require(staged.canonicalFile != current.canonicalFile && staged.canonicalFile != previous.canonicalFile)
        recover(isComplete)
        if (previous.exists()) throw IOException("旧备份尚未清理，暂不覆盖工程")
        if (!staged.isDirectory || !isComplete(staged)) throw IOException("新工程未完整写入")

        val hadCurrent = current.exists()
        if (hadCurrent && !move(current, previous)) throw IOException("无法备份旧工程，旧工程未改动")
        try {
            if (!move(staged, current)) throw IOException("无法提交新工程")
            if (!isComplete(current)) throw IOException("新工程提交后校验失败")
        } catch (failure: Exception) {
            try {
                if (current.exists()) {
                    val isolate = if (!staged.exists()) staged
                    else File(current.parentFile, current.name + "_failed_" + java.util.UUID.randomUUID())
                    if (!move(current, isolate)) {
                        throw IOException("无法隔离提交失败的工程，旧工程保留在备份目录")
                    }
                }
                if (hadCurrent && !move(previous, current)) {
                    throw IOException("回滚失败，旧工程保留在备份目录，重启后恢复")
                }
            } catch (rollback: Exception) {
                failure.addSuppressed(rollback)
            }
            throw failure
        }
        // 提交完成后才清理备份；失败时由下次启动 recover 处理。
        if (hadCurrent) previous.deleteRecursively()
    }
}

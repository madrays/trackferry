package com.trackferry.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TvAcquireBatchTest {
    @Test
    fun failedChunkKeepsConfirmedTasksSeparateFromUnsentSongs() {
        val tasks = listOf("queued", "existed", "done", "failed").mapIndexed { i, status ->
            TvAcquireTask("task-i" + i, "demo:" + i, "示例曲", "示例歌手", status, "", 0L)
        }
        val overview = TvAcquire(true, true, false, "", tasks)
        val result = AcquireBatchResult(tasks, overview, uncertain = 3, remaining = 6, problem = IOException())
        assertEquals("队列中 1 首，曲库已有 1 首，已保存 1 首，未完成 1 首，未确认 3 首，未提交 6 首，请核对队列后重试", result.message)
    }

    @Test
    fun savedOrIndexedTasksAreNotFailedDownloads() {
        val failed = TvAcquireTask("task", "demo:1", "示例曲", "示例歌手", "failed", "下载到一半断了", 0L)
        val waiting = failed.copy(message = "已存好，曲库还没扫到，收藏和歌单没同步；点重试再同步")
        val indexed = failed.copy(message = "", trackId = 5)
        assertEquals(AcquireHint.DownloadFailed, failed.hint)
        assertTrue(failed.actionLabel.contains("重试"))
        assertTrue(failed.shortActionLabel.contains("重试"))
        val fresh = failed.copy(message = "下载失败，文件不完整", trackId = 5)
        assertEquals(AcquireHint.DownloadFailed, fresh.hint)
        assertFalse(fresh.detail.contains("原任务"))
        assertEquals(AcquireHint.Unindexed, waiting.hint)
        assertTrue(waiting.detail.indexOf("扫描范围") in 1 until waiting.detail.indexOf("重试"))
        assertFalse(waiting.detail.contains("写入权限"))
        assertEquals(AcquireHint.Unsynced, indexed.hint)
        assertTrue(indexed.detail.contains("写入权限"))
        val tasks = listOf(failed, waiting, indexed)
        val summary = AcquireBatchResult(tasks, TvAcquire(true, true, true, "", tasks)).message
        for (task in tasks) assertTrue(summary.contains("${task.label} 1 首"))
    }

    @Test
    fun syncFailuresPointToOriginalTaskInsteadOfAnotherTransfer() {
        val waiting = TvAcquireTask("task", "demo:1", "示例曲", "示例歌手", "failed",
            "已存好，曲库还没扫到，歌单未同步。请先确认转存目录在目标曲库的扫描范围内，再重试", 5L)
        val indexed = waiting.copy(message = "已入库，收藏未同步。请先核对目标曲库的扫描范围和写入权限，再重试")
        assertEquals(AcquireHint.Unindexed, waiting.hint)
        assertTrue(waiting.detail.contains("歌单未同步"))
        assertFalse(waiting.detail.contains("收藏"))
        assertTrue(waiting.detail.indexOf("扫描范围") in 1 until waiting.detail.indexOf("入库后"))
        assertEquals(waiting.detail.indexOf("扫描范围"), waiting.detail.lastIndexOf("扫描范围"))
        assertEquals(AcquireHint.Unsynced, indexed.hint)
        assertTrue(indexed.detail.contains("收藏未同步"))
        assertFalse(indexed.detail.contains("歌单"))
        assertFalse(indexed.detail.contains("扫描范围"))
        assertTrue(indexed.detail.indexOf("写入权限") in 1 until indexed.detail.indexOf("网页"))
        for (task in listOf(waiting, indexed)) {
            assertFalse(task.actionLabel.contains("重试"))
            assertFalse(task.shortActionLabel.contains("重试"))
            assertWebRetry(task.detail)
        }
    }

    @Test
    fun oldCombinedMessageDoesNotImplyBothTargetsFailed() {
        for (message in listOf(
            "已存好，曲库还没扫到，收藏和歌单没同步；点重试再同步",
            "已入库，收藏和歌单有的没同步上；点重试再同步",
            "曲库里已经有了，但收藏和歌单没同步上",
        )) {
            val task = TvAcquireTask("task", "demo:1", "示例曲", "示例歌手", "failed", message, 0L)
            assertEquals(if (message.startsWith("已存好")) AcquireHint.Unindexed else AcquireHint.Unsynced, task.hint)
            assertFalse(task.detail.contains("收藏"))
            assertFalse(task.detail.contains("歌单"))
            assertTrue(task.detail.contains("同步"))
            assertWebRetry(task.detail)
        }
    }

    private fun assertWebRetry(message: String) {
        assertTrue(message.contains("网页") && message.contains("设置 → 找歌 → 转存"))
        assertTrue(message.indexOf("原任务") in 1 until message.indexOf("重试这首"))
        assertEquals(message.indexOf("重试"), message.lastIndexOf("重试"))
    }

    @Test
    fun savingOnlyAndWaitingForIndexDoNotPromisePlaylistWrites() {
        val saved = TvAcquireTask("task", "demo:1", "示例曲", "示例歌手", "done", "已存好，自动扫描已关闭", 0L)
        assertEquals(AcquireHint.Saved, saved.hint)
        assertFalse(saved.detail.contains("重试"))
        assertEquals(AcquireHint.Saved, saved.copy(message = "已存进文件夹").hint)
        val waiting = saved.copy(message = "已存好，曲库还没扫到")
        assertEquals(AcquireHint.Unindexed, waiting.hint)
        assertTrue(waiting.detail.contains("扫描范围"))
        assertFalse(waiting.detail.contains("重试"))
        assertEquals(AcquireHint.Imported, saved.copy(message = "", trackId = 5).hint)
        assertEquals(AcquireHint.Scanning, waiting.copy(status = "scanning").hint)
        for (manual in listOf(queuedPlaylistMessage("示例歌单", false), queuedFavoriteMessage(false))) {
            assertTrue(manual.contains("手动"))
            assertFalse(manual.contains("重试"))
        }
        for (setting in listOf(true, null)) {
            val playlist = queuedPlaylistMessage("示例歌单", setting)
            assertFalse(playlist.contains("收藏"))
            for (note in listOf(playlist, queuedFavoriteMessage(setting))) {
                assertTrue(note.contains("等目标曲库"))
                assertTrue(note.indexOf("扫描范围") in 1 until note.indexOf("待处理"))
                assertFalse(note.contains("已关闭"))
                assertWebRetry(note)
            }
        }
    }
}

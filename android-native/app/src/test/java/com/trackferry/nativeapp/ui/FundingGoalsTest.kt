package com.trackferry.nativeapp.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FundingGoalsTest {
    @Test fun oldPlansDoNotOverrideCurrentClientStatus() {
        val old = FundingGoalData(3210.0, "下一站：iOS 与 Mac", "还未开工", 1100.0, "调整了计划")
        val current = builtinFundingData().goals[1]
        assertEquals(old.copy(title = current.title, detail = current.detail), old.forDisplay())
        val updated = old.copy(detail = "支持后台播放；Mac 桌面端同步开工")
        assertTrue(updated.forDisplay().detail.contains("支持后台播放"))
        for (title in listOf("Windows 桌面歌词", "Mac 另一功能", "iOS 原生客户端的新功能")) {
            val other = old.copy(title = title)
            assertEquals(other, other.forDisplay())
        }
    }
}

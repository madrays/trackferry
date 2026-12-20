package com.trackferry.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayModeTest {
    @Test
    fun cyclesAllFourModesInOrder() {
        assertEquals("one", nextPlayMode("loop"))
        assertEquals("shuffle", nextPlayMode("one"))
        assertEquals("order", nextPlayMode("shuffle"))
        assertEquals("loop", nextPlayMode("order"))
        assertEquals("loop", nextPlayMode("unknown"))
    }

    @Test
    fun mapsLabelsAndNotices() {
        assertEquals("列表循环", playModeLabel("loop"))
        assertEquals("单曲循环", playModeLabel("one"))
        assertEquals("随机播放", playModeLabel("shuffle"))
        assertEquals("顺序播放", playModeLabel("order"))
        assertEquals("顺序播放（播完停止）", playModeNotice("order"))
        assertEquals("随机播放", playModeNotice("shuffle"))
    }
}

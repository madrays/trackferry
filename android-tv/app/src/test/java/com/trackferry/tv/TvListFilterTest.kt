package com.trackferry.tv

import org.junit.Assert.*
import org.junit.Test

class TvListFilterTest {
    @Test fun overlapAndLockedEntriesStayInOriginalOrder() {
        val local = CarPageKit.song(1)
        val web = local.copy(id = 0, online = "demo:5")
        val missing = web.copy(online = "")
        val locked = web.copy(memberOnly = true)
        val dead = web.copy(dead = "下架")
        val list = ListeningQueue(listOf(local, missing, web, locked, dead, local))
        assertEquals(listOf(missing, web, locked, dead), list.filtered(ChartShow.Missing))
        assertEquals(listOf(local, web, local), list.filtered(ChartShow.Plays))
        assertTrue(list.filtered(ChartShow.All) === list.tracks)
        assertFalse(list.entries)
        val chart = ChartEntry(1,"歌","","",0,"online",null,"","demo:1","",false)
        assertNotNull(chart.playable)
        assertNull(chart.copy(blocked = true).playable)
        assertNull(chart.copy(state = "missing", track = local).playable)
    }
}

package com.trackferry.nativeapp.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.FeatureCatalog
import com.trackferry.nativeapp.FeatureTerms
import com.trackferry.nativeapp.model.ClientMeInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

internal fun phoneFeatures() = FeatureCatalog("phone", FeatureTerms.LIBRARY, FeatureTerms.LOCAL, FeatureTerms.SERVER)

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FeatureSettingsTest {
    @Test fun directorySearchAndOpenRespectAccountAndMode() {
        val catalog = phoneFeatures()
        val admin = ClientMeInfo(experienceMode = "home_control")
        val member = admin.copy(role = "member", canSettings = false, allAlarmDevices = false)
        val scenes = mapOf("homeAdmin" to admin, "member" to member,
            "alarmMember" to member.copy(alarmDevices = setOf("one")), "localPlayer" to admin.copy(experienceMode = "local_player"))
        val targets = mapOf("acquire" to "deck_find_extra", "alarms" to "alarms",
            "announce" to "announce", "folders-view" to "folders-view")
        assertEquals(targets.keys, catalog.settings)
        for ((scene, me) in scenes) {
            val rows = settingsDirectory(me, true, true, true, true)
            for ((id, key) in targets + ("servers" to "deck_find_sources")) {
                val where = "phone $scene $id"
                val hits = rows.filter { it.id == id }
                if (scene == "homeAdmin" && id != "servers") catalog.check(id, hits.size)
                else {
                    val visible = scene == "homeAdmin" || scene != "localPlayer" &&
                        (id == "announce" || id == "alarms" && scene == "alarmMember")
                    assertEquals(where, if (visible) 1 else 0, hits.size)
                }
                assertEquals(where, hits.singleOrNull(), rows.settingsOpenTarget(id))
                if (hits.isEmpty()) {
                    assertFalse(where, rows.searchSettings(id).any { it.id == id })
                    continue
                }
                val row = hits.single()
                assertEquals(where, row, rows.searchSettings(row.title).first())
                assertEquals(where, key, row.listItemKey)
                assertEquals(where, MoreSubPage.Speakers.takeIf { id == "alarms" }, row.page)
                assertNull(where, row.sheet)
            }
        }
    }
}

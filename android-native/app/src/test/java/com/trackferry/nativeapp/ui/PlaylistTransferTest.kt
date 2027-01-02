package com.trackferry.nativeapp.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistTransferTest {
    @Test fun renamedListCannotReuseOriginalReplacementTarget() {
        assertFalse(importMatch("其他", "原名"))
        assertTrue(importMatch(" abc ", "ABC"))
        assertTrue(importMatch("", "原名"))
    }

    @Test fun importAcquireCapabilityHidesOnLegacyServerAndReportsReasonWhenUnready() {
        val legacy = parseImportAcquireCapability(JSONObject("""{"status":{"ready":true}}"""))
        assertFalse(legacy.supported)
        assertFalse(legacy.ready)

        val unready = parseImportAcquireCapability(
            JSONObject("""{"batch_supported":true,"status":{"ready":false,"error":"还没加或没打开音乐服务器"}}""")
        )
        assertTrue(unready.supported)
        assertFalse(unready.ready)
        assertEquals("还没加或没打开音乐服务器", unready.reason)

        val ready = parseImportAcquireCapability(
            JSONObject("""{"batch_supported":true,"status":{"ready":true}}""")
        )
        assertTrue(ready.supported)
        assertTrue(ready.ready)
    }

    @Test fun importAcquireReceiptHandlesBatchAllExistingAndError() {
        val legacy = parseImportAcquireReceipt(JSONObject("""{"imported":[{"id":"local:1","name":"QQ红心","added":3}]}"""))
        assertFalse(legacy.requested)
        assertNull(legacy.batch)

        val submitted = parseImportAcquireReceipt(
            JSONObject("""{"acquire_requested":true,"acquire_batch_id":"b-9","acquire_batch_name":"QQ红心","acquire_submitted":2}""")
        )
        assertTrue(submitted.requested)
        assertEquals("b-9", submitted.batch?.id)
        assertEquals("QQ红心", submitted.batch?.name)
        assertEquals(2, submitted.batch?.submitted)
        assertEquals("已发起 2 首转存到曲库", submitted.summary)

        val allOwned = parseImportAcquireReceipt(JSONObject("""{"acquire_requested":true,"acquire_existing":5}"""))
        assertTrue(allOwned.requested)
        assertNull(allOwned.batch)
        assertEquals("歌单里的歌都已在曲库中，无需转存", allOwned.summary)

        val failed = parseImportAcquireReceipt(JSONObject("""{"acquire_requested":true,"acquire_error":"目录不可写"}"""))
        assertTrue(failed.requested)
        assertNull(failed.batch)
        assertEquals("目录不可写", failed.error)
    }
}

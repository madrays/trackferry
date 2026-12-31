package com.trackferry.nativeapp.ui

import com.trackferry.nativeapp.data.SpeakerTimer
import com.trackferry.nativeapp.network.AdminApiException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class SpeakerSleepTest {
    private val idle = SpeakerTimer("idle", 200_000L, 0, "0")
    private val active = SpeakerTimer("active", 200_000L, 215_100L, "new")

    @Test fun conflictRereadsWithoutReplayingAndOldClickCannotCancelNewPlan() = runTest {
        val calls = mutableListOf<Pair<Int?, String?>>()
        val sleep = SpeakerSleep("one", this, { true }, { minutes, expected ->
            calls.add(minutes to expected?.revision)
            when (calls.size) {
                1 -> active.copy(revision = "old")
                2 -> throw AdminApiException(409, "revision_conflict", "")
                3 -> active
                else -> idle
            }
        }, {}, { 1_000L })
        sleep.read()
        val old = sleep.reading
        sleep.write(old, 0)
        assertTrue(sleep.reading.saving)
        sleep.write(old, 30)
        runCurrent()
        assertEquals(listOf(null to null, 0 to "old", null to null), calls)
        assertTrue(sleep.reading.conflict)
        assertEquals(active.copy(sampledAt = 1_000L), sleep.reading.timer)
        sleep.write(old, 0)
        runCurrent()
        assertEquals(3, calls.size)
        sleep.write(sleep.reading, 0)
        runCurrent()
        assertEquals(0 to "new", calls.last())
        assertFalse(sleep.reading.conflict)
        assertEquals(idle.copy(sampledAt = 1_000L), sleep.reading.timer)
    }

    @Test fun slowReadsCannotOverwriteWritesOrAChangedOutput() = runTest {
        val late = CompletableDeferred<SpeakerTimer>()
        var selected = true
        var reads = 0
        var reconciled = 0
        val sleep = SpeakerSleep("one", this, { selected }, { minutes, expected ->
            if (minutes == null) {
                if (++reads == 1) idle else late.await()
            } else {
                assertEquals(15, minutes)
                assertEquals("0", expected?.revision)
                active
            }
        }, { if (it.running) reconciled++ }, { 500L })
        sleep.read()
        launch { sleep.read() }
        runCurrent()
        sleep.write(sleep.reading, 15)
        runCurrent()
        late.complete(idle)
        runCurrent()
        assertEquals(active.copy(sampledAt = 500L), sleep.reading.timer)
        assertEquals(2_100L, sleep.reading.remaining(13_500L))
        assertFalse(sleep.reading.writable(15_600L))
        assertEquals(1, reconciled)
        selected = false
        sleep.write(sleep.reading, 0)
        sleep.read()
        runCurrent()
        assertEquals(2, reads)
        assertEquals(1, reconciled)
    }

    @Test fun lateWriteCannotRetireTheNextAccountsPhoneTimer() = runTest {
        var current = true
        val result = CompletableDeferred<SpeakerTimer>()
        val sleep = SpeakerSleep("one", this, { current }, { minutes, _ ->
            if (minutes == null) idle else result.await()
        }, { assertTrue(current) }, { 0L })
        sleep.read()
        sleep.write(sleep.reading, 45)
        runCurrent()
        current = false
        result.complete(active)
        runCurrent()
        assertEquals(idle, sleep.reading.timer)
    }

    @Test fun reselectingSameDeviceDoesNotRevivePreviousReadsOrActions() = runTest {
        val late = CompletableDeferred<SpeakerTimer>()
        var calls = 0
        val old = SpeakerSleep("one", this, { true }, { _, _ ->
            if (++calls == 1) idle else late.await()
        }, { assertEquals(idle, it) }, { 0L })
        old.read()
        launch { old.read() }
        runCurrent()
        old.dispose()
        late.complete(active)
        runCurrent()
        old.write(old.reading, 30)
        runCurrent()
        assertEquals(2, calls)
        assertEquals(idle.copy(sampledAt = 0L), old.reading.timer)
    }

    @Test fun timeoutNeedsFreshReadAndStoppingBlocksWrites() = runTest {
        var reply = idle
        var writes = 0
        val sleep = SpeakerSleep("one", this, { true }, { minutes, _ ->
            if (minutes == null) reply else { writes++; throw SocketTimeoutException() }
        }, {}, { 0L })
        sleep.read()
        sleep.write(sleep.reading, 60)
        runCurrent()
        assertFalse(sleep.reading.legacy)
        assertTrue(sleep.reading.writable(0))
        assertTrue(!sleep.reading.writeError.isNullOrBlank())
        assertEquals(idle.copy(sampledAt = 0L), sleep.reading.timer)
        assertTrue(sleep.reading.error == null)
        reply = active.copy(state = "stopping")
        sleep.read()
        sleep.write(sleep.reading, 0)
        runCurrent()
        assertEquals(1, writes)
        reply = active.copy(state = "failed", message = "设备未确认")
        sleep.read()
        assertEquals(reply.copy(sampledAt = 0L), sleep.reading.timer)
        assertTrue(sleep.reading.writable(0))
    }

    @Test fun deadlineOnlyReadsAndAnOverdueReplyDoesNotStartABusyLoop() = runTest {
        val calls = mutableListOf<Int?>()
        val sleep = SpeakerSleep("one", this, { true }, { minutes, _ ->
            calls.add(minutes)
            when (calls.size) {
                1 -> active.copy(deadline = active.serverNow + 900L)
                2 -> active.copy(serverNow = active.deadline)
                else -> idle
            }
        }, {}, { testScheduler.currentTime })
        sleep.read()
        launch { repeat(2) { sleep.syncNext(sleep.reading) } }
        advanceTimeBy(900L)
        assertEquals(listOf(null), calls)
        runCurrent()
        assertEquals(listOf(null, null), calls)
        assertFalse(sleep.canUse(sleep.reading))
        advanceTimeBy(12_000L)
        runCurrent()
        assertEquals(listOf(null, null, null), calls)
        assertEquals(idle.copy(sampledAt = 12_900L), sleep.reading.timer)
    }
}

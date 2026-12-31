package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.RouteSelector
import com.trackferry.nativeapp.player.SleepTarget
import com.trackferry.nativeapp.player.waitToPause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 全部应答在拦截器内生成，不连接任何设备。 */
class SpeakerTimerContractTest {
    private val files = kotlin.io.path.createTempDirectory("tf-timer").toFile()
    private val base = "http://127.0.0.1:1/prefix"
    private val id = "room +/a"
    private val idle = """{"state":"idle","server_now_ms":2000000000000,"deadline_ms":0,"revision":"0"}"""
    private val active = """{"state":"active","server_now_ms":2000000000000,"deadline_ms":2000000900000,"revision":"rev/a"}"""
    private val outputs = """{"speakers":[{"id":"$id","mode":"takeover","takeover_allowed":true},
        {"id":"watch","mode":"observe","takeover_allowed":true},{"id":"off","mode":"takeover"},
        {"id":"unknown"}],"tvs":[{"id":"tv"}]}"""
    private var config = ServerConfig(lanUrl = base, serverId = "demo", deviceToken = "demo")
    private var route = RouteStatus(RouteKind.Lan, base, serverId = "demo")
    private var listen = false
    private val requests = mutableListOf<Request>()
    private var reply: (Request) -> Pair<Int, String> = { 200 to idle }
    private val api = ClientApiService(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val (code, text) = if (request.url.encodedPath == "/prefix/api/client/v1/outputs") 200 to outputs else {
            requests.add(request)
            reply(request)
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .body(text.toResponseBody()).build()
    }.build())
    private val repository = NetworkRepository(files, api, RouteSelector(api), { config }, { route },
        scope = CoroutineScope(Job().apply { cancel() }), listeningProvider = { listen })

    @After fun clean() { files.deleteRecursively() }

    @Test fun readSetAndCancelUseMemberRouteAndOpaqueRevisions() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val session = repository.SpeakerTimerSession(id)
        val initial = checkNotNull(session.request())
        assertEquals(2_000_000_000_000L, initial.serverNow)
        reply = { 200 to active }
        val set = checkNotNull(session.request(15, initial.revision))
        assertTrue(set.running)
        reply = { 200 to idle }
        assertEquals("idle", session.request(0, set.revision)?.state)
        assertEquals(listOf("GET", "POST", "POST"), requests.map { it.method })
        for (request in requests) {
            assertEquals("/prefix/api/devices/room%20%2B%2Fa/sleep-timer", request.url.encodedPath)
            assertTrue(request.header("Authorization") == "Bearer demo")
            assertEquals("trackferry", request.header("X-Requested-With"))
        }
        val writes = requests.drop(1).map { req -> JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8()) }
        assertTrue(requests.drop(1).all { it.body?.isOneShot() == true })
        assertEquals(listOf(15, 0), writes.map { it.getInt("minutes") })
        assertEquals(listOf("0", "rev/a"), writes.map { it.getString("expected_revision") })
    }

    @Test fun unconfirmedDevicesAndAccountsNeverSendRequests() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        for (target in listOf("local", "tv", "watch", "off", "unknown", "missing")) {
            assertTrue(runCatching { repository.SpeakerTimerSession(target).request() }.isFailure)
        }
        val session = repository.SpeakerTimerSession(id)
        listen = true
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request(15, "0") }.isFailure)
        listen = false
        config = config.copy(isSandboxMode = true)
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request() }.isFailure)
        config = config.copy(isSandboxMode = false)
        repository.setHomeControlAllowed(false)
        repository.setHomeControlAllowed(true)
        repository.refreshOutputs().getOrThrow()
        assertTrue(runCatching { session.request(0, "old") }.isFailure)
        assertTrue(requests.isEmpty())
    }

    @Test fun lateAccountRouteAndPermissionResponsesAreDiscarded() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val original = config
        reply = { config = config.copy(deviceToken = "demo" + 2); 200 to active }
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request(15, "0") }.isFailure)
        config = original
        val first = route
        reply = { route = RouteStatus(RouteKind.Offline); 200 to active }
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request() }.isFailure)
        route = first
        reply = { repository.setHomeControlAllowed(false); 404 to "" }
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request() }.isFailure)
        assertEquals(3, requests.size)
    }

    @Test fun onlyAMissingGetRouteEnablesLegacyAndNeverAfterSupportWasConfirmed() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val session = repository.SpeakerTimerSession(id)
        for (status in listOf(404, 405)) {
            reply = { status to """{"error":"not_found"}""" }
            assertNull(session.request())
            assertTrue(runCatching { session.request(30, "old") }.isFailure)
        }
        for (response in listOf(404 to """{"error":"no_device"}""", 403 to """{"error":"local_only"}""",
            409 to """{"error":"device_off"}""", 500 to "", 200 to "<html></html>", 404 to "<html></html>", 200 to "{}",
            200 to JSONObject(active).put("revision", 1).toString(), 200 to JSONObject(active).put("state", "other").toString(),
            200 to JSONObject(active).put("deadline_ms", "123").toString(), 200 to JSONObject(active).put("revision", "").toString())) {
            reply = { response }
            assertTrue(runCatching { session.request() }.isFailure)
        }
        reply = { 200 to idle }
        assertTrue(runCatching { session.request(15, "0") }.isFailure)
        reply = { 200 to active }
        assertTrue(runCatching { session.request(0, "rev/a") }.isFailure)
        assertTrue(runCatching { session.request(30, "rev/a") }.isFailure)
        reply = { 404 to "" }
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request() }.isFailure)
    }

    @Test fun upgradeBeforeLegacyDeadlineDoesNotPauseOrCancel() = runBlocking {
        val target = repository.refreshOutputs().getOrThrow().first { it.id == id }
        val plan = SleepTarget(id, target.name, 1L, 0, null)
        reply = { 200 to active }
        assertTrue(runCatching { repository.waitToPause(target, plan) }.isFailure)
        assertEquals("GET", requests.single().method)
        assertTrue(requests.single().url.encodedPath.endsWith("/sleep-timer"))
        assertFalse(plan.afterSong)
    }

    private fun playbackResponse(request: Request, timer: Pair<Int, String>) = when (request.url.pathSegments.last()) {
        "sleep-timer" -> timer
        "handoff" -> 200 to """{"run_id":12,"position_ms":9000,"items":[{"id":4}],"tracks":[{"id":4,"duration_ms":9000}]}"""
        "control" -> 200 to """{"state":"playing"}"""
        "pause" -> 204 to ""
        else -> error("意外请求")
    }

    @Test fun legacyDeadlinePausesOnlyTheCapturedRun() = runBlocking {
        val target = repository.refreshOutputs().getOrThrow().first { it.id == id }
        reply = { playbackResponse(it, 404 to """{"error":"not_found"}""") }
        repository.waitToPause(target, SleepTarget(id, target.name, 1L, 0, null))
        val pause = requests.single { it.method == "POST" }
        assertTrue(pause.url.encodedPath.endsWith("/room%20%2B%2Fa/handoff/pause"))
        assertEquals(12, JSONObject(Buffer().also { pause.body!!.writeTo(it) }.readUtf8()).getInt("run_id"))
    }

    @Test fun sharedMinuteTimerTakesPriorityAtSongEnd() = runBlocking {
        val target = repository.refreshOutputs().getOrThrow().first { it.id == id }
        reply = { playbackResponse(it, 200 to active) }
        val plan = SleepTarget(id, target.name, 0, 0, "4")
        assertTrue(runCatching { repository.waitToPause(target, plan) }.isFailure)
        assertEquals("sleep-timer", requests.last().url.pathSegments.last())
        assertTrue(requests.all { it.method == "GET" })
        reply = { playbackResponse(it, 200 to idle) }
        repository.waitToPause(target, plan)
        assertEquals("pause", requests.single { it.method == "POST" }.url.pathSegments.last())
    }
}

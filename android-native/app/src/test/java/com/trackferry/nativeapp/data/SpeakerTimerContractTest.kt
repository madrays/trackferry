package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.network.AdminApiException
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.RouteSelector
import com.trackferry.nativeapp.network.parseSpeakerTimerReply
import com.trackferry.nativeapp.player.AppMvHost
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

    @Test fun mvReturnUsesPausedRunButManualPlayDoesNot() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val target = repository.outputTargets.value.first { it.id == id }
        val far = AppMvHost.SpeakerFar(repository, target, 42, 7) { true }
        far.resume()
        far.next()
        repository.sendRemoteControl(target, "play").getOrThrow()
        val bodies = requests.map { req -> JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8()) }
        assertEquals(listOf("play", "next", "play"), bodies.map { it.getString("action") })
        assertEquals(listOf(42L, 42L), bodies.take(2).map { it.getLong("run_id") })
        assertFalse(bodies.last().has("run_id"))
        repository.setHomeControlAllowed(false)
        assertTrue(runCatching { far.stop() }.isFailure)
        assertTrue(runCatching { far.resume() }.isFailure)
        assertTrue(runCatching { far.next() }.isFailure)
        assertEquals(bodies.size, requests.size)
    }

    @After fun clean() { files.deleteRecursively() }

    @Test fun readSetAndCancelUseMemberRouteAndOpaqueRevisions() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val session = repository.SpeakerTimerSession(id)
        val initial = checkNotNull(session.request())
        assertEquals(2_000_000_000_000L, initial.serverNow)
        reply = { 200 to active }
        val set = checkNotNull(session.request(15, initial))
        assertTrue(set.running)
        reply = { 200 to idle }
        assertEquals("idle", session.request(0, set)?.state)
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
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request(15, SpeakerTimer.parse(JSONObject(idle))) }.isFailure)
        listen = false
        config = config.copy(isSandboxMode = true)
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request() }.isFailure)
        config = config.copy(isSandboxMode = false)
        repository.setHomeControlAllowed(false)
        repository.setHomeControlAllowed(true)
        repository.refreshOutputs().getOrThrow()
        assertTrue(runCatching { session.request(0, SpeakerTimer.parse(JSONObject(idle))) }.isFailure)
        assertTrue(requests.isEmpty())
    }

    @Test fun strictRepliesRequireIdleAndActiveRevisionContracts() {
        assertEquals("idle", SpeakerTimer.parse(JSONObject(idle)).state)
        assertTrue(runCatching { SpeakerTimer.parse(JSONObject(idle).put("revision", "old")) }.isFailure)
        assertTrue(runCatching { SpeakerTimer.parse(JSONObject(active).put("revision", "0")) }.isFailure)
        assertTrue(runCatching { SpeakerTimer.parse(JSONObject(active).put("message", 3)) }.isFailure)
        assertTrue(runCatching { SpeakerTimer.parse(JSONObject(active).put("server_now_ms", "200")) }.isFailure)
        assertTrue(runCatching { parseSpeakerTimerReply(404, "", "application/json") }.isFailure)
        assertTrue(runCatching { parseSpeakerTimerReply(405, "", "") }.isFailure)
        assertEquals("not_found", runCatching {
            parseSpeakerTimerReply(404, """{"error":"not_found"}""", "application/json")
        }.exceptionOrNull().let { (it as AdminApiException).errorCode })
        assertTrue(runCatching { parseSpeakerTimerReply(404, "<html>missing</html>", "text/html") }.isFailure)
        assertTrue(runCatching { parseSpeakerTimerReply(200, "{} trailing", "application/json") }.isFailure)
    }

    @Test fun requestTimeUsesMonotonicMidpointAndExpiredActiveIsReadOnly() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        var now = 1_000L
        reply = { now = 1_101L; 200 to active }
        val session = repository.SpeakerTimerSession(id) { now }
        val reading = checkNotNull(session.request())
        assertEquals(1_050L, reading.sampledAt)
        assertTrue(reading.writable(1_050L))
        val expired = reading.copy(sampledAt = 10L, serverNow = reading.deadline)
        assertFalse(expired.writable(10L))
        assertTrue(runCatching { session.request(30, expired) }.isFailure)
        assertEquals(listOf("GET"), requests.map { it.method })
    }

    @Test fun failedAndConflictingWritesAreNeverRetried() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val session = repository.SpeakerTimerSession(id)
        val expected = SpeakerTimer.parse(JSONObject(idle))
        reply = { 200 to """{"state":"failed","server_now_ms":2000000000000,"deadline_ms":2000000000001,"revision":"bad","message":"failed"}""" }
        assertTrue(runCatching { session.request(15, expected) }.isFailure)
        reply = { 409 to """{"error":"revision_conflict"}""" }
        assertTrue(runCatching { session.request(30, expected) }.isFailure)
        assertEquals(2, requests.count { it.method == "POST" })
    }

    @Test fun lateAccountRouteAndPermissionResponsesAreDiscarded() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val original = config
        reply = { config = config.copy(deviceToken = "demo" + 2); 200 to active }
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request(15, SpeakerTimer.parse(JSONObject(idle))) }.isFailure)
        config = original
        val first = route
        reply = { route = RouteStatus(RouteKind.Offline); 200 to active }
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request() }.isFailure)
        route = first
        reply = { repository.setHomeControlAllowed(false); 404 to "" }
        assertTrue(runCatching { repository.SpeakerTimerSession(id).request() }.isFailure)
        assertEquals(3, requests.size)
    }

    @Test fun firstDeviceOffProvesTimerSupport() = checkDeviceError(409, "device_off")

    @Test fun firstMissingDeviceProvesTimerSupport() = checkDeviceError(404, "no_device")

    private fun checkDeviceError(status: Int, code: String) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        reply = { status to """{"error":"$code"}""" }
        val denied = runCatching { repository.SpeakerTimerSession(id).request() }.exceptionOrNull() as? AdminApiException
        assertEquals(code, denied?.errorCode)
        reply = { 404 to """{"error":"not_found"}""" }
        val missing = runCatching { repository.SpeakerTimerSession(id).request() }.exceptionOrNull() as? AdminApiException
        assertEquals("not_found", missing?.errorCode)
    }

    @Test fun onlyAMissingGetRouteEnablesLegacyAndNeverAfterSupportWasConfirmed() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val session = repository.SpeakerTimerSession(id)
        reply = { 405 to "" }
        assertTrue(runCatching { session.request() }.isFailure)
        reply = { 404 to """{"error":""}""" }
        assertTrue(runCatching { session.request() }.isFailure)
        reply = { 200 to idle }
        assertEquals("idle", session.request()?.state)
        reply = { 404 to """{"error":"not_found"}""" }
        assertTrue(runCatching { session.request() }.isFailure)
        reply = { 200 to idle }
        assertEquals("idle", repository.SpeakerTimerSession(id).request()?.state)
        reply = { 404 to """{"error":"not_found"}""" }
        assertTrue(runCatching { session.request() }.isFailure)
        assertTrue(runCatching { session.request(30, SpeakerTimer.parse(JSONObject(idle))) }.isFailure)
        for (response in listOf(404 to """{"error":"no_device"}""", 403 to """{"error":"local_only"}""",
            409 to """{"error":"device_off"}""", 500 to "", 200 to "<html></html>", 404 to "<html></html>", 200 to "{}",
            200 to JSONObject(active).put("revision", 1).toString(), 200 to JSONObject(active).put("state", "other").toString(),
            200 to JSONObject(active).put("deadline_ms", "123").toString(), 200 to JSONObject(active).put("revision", "").toString())) {
            reply = { response }
            assertTrue(runCatching { session.request() }.isFailure)
        }
        reply = { 200 to idle }
        assertTrue(runCatching { session.request(15, SpeakerTimer.parse(JSONObject(idle))) }.isFailure)
        reply = { 200 to active }
        assertTrue(runCatching { session.request(0, SpeakerTimer.parse(JSONObject(active))) }.isFailure)
        assertTrue(runCatching { session.request(30, SpeakerTimer.parse(JSONObject(active))) }.isFailure)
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

    @Test fun songEndPauseCarriesReadRevisionAndConflictNeverRetriesPause() = runBlocking {
        val target = repository.refreshOutputs().getOrThrow().first { it.id == id }
        val plan = SleepTarget(id, target.name, 0, 0, "4")
        reply = { playbackResponse(it, 200 to idle) }
        repository.waitToPause(target, plan)
        val pause = requests.single { it.method == "POST" }
        assertEquals("pause", pause.url.pathSegments.last())
        assertEquals("0", JSONObject(Buffer().also { pause.body!!.writeTo(it) }.readUtf8()).getString("expected_sleep_revision"))

        requests.clear()
        reply = { request -> when (request.url.pathSegments.last()) {
            "sleep-timer" -> 200 to idle
            "handoff" -> 200 to """{"run_id":12,"position_ms":9000,"items":[{"id":4}],"tracks":[{"id":4,"duration_ms":9000}]}"""
            "control" -> 200 to """{"state":"playing"}"""
            "pause" -> 409 to """{"error":"revision_conflict"}"""
            else -> error("unexpected request")
        } }
        assertTrue(runCatching { repository.waitToPause(target, plan) }.isFailure)
        assertEquals("0", JSONObject(Buffer().also { requests.last().body!!.writeTo(it) }.readUtf8()).getString("expected_sleep_revision"))
        assertEquals(1, requests.count { it.method == "POST" })
    }

    @Test fun ordinaryPauseBodyRemainsRunIdOnly() = runBlocking {
        repository.pauseSpeakerHandoff(id, 12).getOrThrow()
        val pause = requests.single()
        assertEquals("pause", pause.url.pathSegments.last())
        assertEquals(setOf("run_id"), JSONObject(Buffer().also { pause.body!!.writeTo(it) }.readUtf8()).keys().asSequence().toSet())
        assertFalse(pause.body!!.isOneShot())
    }
}

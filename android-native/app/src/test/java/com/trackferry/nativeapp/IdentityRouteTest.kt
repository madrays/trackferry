package com.trackferry.nativeapp

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.network.AdminApiHelper
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IdentityRouteTest {
    private val app get() = ApplicationProvider.getApplicationContext<TrackFerryApp>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    private val mine = "http://127.0.0.1:${server.address.port}/music"
    private val other = "http://127.0.0.1:${server.address.port}/other"
    private val saved = ServerConfig(lanUrl = other, wanUrl = mine, serverId = "mine", deviceToken = "fictional")
    private val calls = CopyOnWriteArrayList<String>()
    private val held = CountDownLatch(1)
    private val release = CountDownLatch(1)
    @Volatile private var online = true
    @Volatile private var meStatus = 200
    @Volatile private var user = 7
    @Volatile private var holdNext = ""

    @Before fun start() {
        server.executor = pool
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            calls += path
            val id = user
            val reply = meStatus
            if (path == holdNext) {
                holdNext = ""
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            var status = 200
            val body = when (path) {
                "/music/api/client/v1/auth" -> """{"server_id":"mine","token":"fictional","device":{"id":"phone"}}"""
                "/music/api/client/v1/ping" -> if (online) """{"server_id":"mine"}""" else {
                    status = 503
                    "{}"
                }
                "/other/api/client/v1/ping" -> """{"server_id":"other"}"""
                "/music/api/client/v1/me" -> {
                    status = reply
                    """{"server_id":"mine","user":{"id":$id,"name":"成员","role":"member"},"can":{"settings":false}}"""
                }
                else -> {
                    status = if (path.startsWith("/other/")) 401 else 404
                    "{}"
                }
            }.toByteArray()
            if (status == 401) ex.responseHeaders.add("WWW-Authenticate", "Bearer realm=\"trackferry-client\"")
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @After fun stop() {
        release.countDown()
        app.updateServerConfig(ServerConfig())
        server.stop(0)
        pool.shutdownNow()
    }

    private fun await(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(done())
    }

    @Test fun loginConfirmsTheChosenMemberBeforeProbingAndKeepsThemWhenProbesFail() {
        // 用回环地址登录会记为内网，另一个保存的地址仍会参与随后的选路。
        app.updateServerConfig(ServerConfig(serverId = "mine", lanUrl = mine, wanUrl = other))
        online = false
        val auth = runBlocking { app.networkRepository.loginWithPassword(mine, "fictional", "phone", "member") }
        assertTrue(auth.ok)
        await { app.currentMe.value.userId == 7L && app.routeStatus.value.kind == RouteKind.Offline }
        assertEquals(listOf("/music/api/client/v1/auth", "/music/api/client/v1/me"), calls.take(2))
        assertFalse(app.currentMe.value.canSettings)
        assertTrue(AdminApiHelper.isLive(app))
        assertTrue(app.activeBaseUrl().isEmpty())
        assertNull(app.signInNotice.value)
    }

    @Test fun aRejectionAtTheLoginAddressIsEffectiveEvenBeforeTheNextProbe() {
        meStatus = 401
        val auth = runBlocking { app.networkRepository.loginWithPassword(mine, "fictional", "phone") }
        assertTrue(auth.ok)
        await { app.signInNotice.value != null && app.serverConfig.value.deviceToken.isEmpty() }
        assertEquals(listOf("/music/api/client/v1/auth", "/music/api/client/v1/me"), calls.toList())
    }

    @Test fun retrySkipsTheWrongLanAndRecoversOnWanWithoutAnotherLogin() {
        online = false
        app.updateServerConfig(saved)
        await { app.identityError.value }
        runBlocking { app.probeRoute(isOnWifi = true) }
        assertTrue("/other/api/client/v1/ping" in calls)
        assertEquals(RouteKind.Offline, app.routeStatus.value.kind)
        val probes = calls.count { it == "/music/api/client/v1/ping" }
        app.refreshCurrentMe()
        await { calls.count { it == "/music/api/client/v1/ping" } > probes }
        assertTrue(runBlocking { app.networkRepository.syncLibrary() }.isFailure)
        assertTrue(calls.all { it.endsWith("/ping") })
        assertEquals(saved.deviceToken, app.serverConfig.value.deviceToken)
        assertFalse(app.networkRepository.canUseHomeControl)
        assertNull(app.signInNotice.value)

        online = true
        app.refreshCurrentMe()
        await { app.currentMe.value.userId == 7L }
        assertEquals(mine, app.activeBaseUrl())
        assertEquals(RouteKind.Wan, app.routeStatus.value.kind)
        assertFalse(app.identityError.value)
        assertTrue(calls.none { it.startsWith("/other/") && !it.endsWith("/ping") })
    }

    @Test fun aTemporaryIdentityErrorCanBeRetriedButAConfirmedRejectionSignsOut() {
        meStatus = 503
        app.updateServerConfig(saved)
        await { app.identityError.value }
        assertEquals(saved.deviceToken, app.serverConfig.value.deviceToken)
        assertNull(app.signInNotice.value)
        meStatus = 200
        app.refreshCurrentMe()
        await { app.currentMe.value.userId == 7L }
        meStatus = 401
        app.refreshCurrentMe()
        await { app.serverConfig.value.deviceToken.isEmpty() }
        assertTrue(app.signInNotice.value != null)
        assertEquals(0L, app.currentMe.value.userId)
        assertFalse(app.networkRepository.canUseHomeControl)
    }

    @Test fun aDifferentUserForTheSameLoginStillSignsOut() {
        app.updateServerConfig(saved)
        await { app.currentMe.value.userId == 7L }
        user = 8
        app.refreshCurrentMe()
        await { app.serverConfig.value.deviceToken.isEmpty() }
        assertEquals(0L, app.currentMe.value.userId)
    }

    @Test fun aLateRejectionCannotSignOutTheNewAccount() = changeAccountDuringRefresh(401)

    @Test fun aLateSuccessCannotRestoreTheOldAccount() = changeAccountDuringRefresh(200)

    @Test fun aPriorLoginResponseCannotReplaceTheNewSession() = runBlocking {
        val repository = app.networkRepository
        holdNext = "/music/api/client/v1/auth"
        val late = async(Dispatchers.IO) { repository.loginWithPassword(mine, "fictional", "phone") }
        await { held.count == 0L }
        app.updateServerConfig(saved.copy(deviceToken = "second"))
        release.countDown()
        assertTrue(late.await().ok)
        assertEquals("second", app.serverConfig.value.deviceToken)
    }

    private fun changeAccountDuringRefresh(oldStatus: Int) {
        app.updateServerConfig(saved)
        await { app.currentMe.value.userId == 7L }
        meStatus = oldStatus
        holdNext = "/music/api/client/v1/me"
        app.refreshCurrentMe()
        await { held.count == 0L }
        user = 8
        meStatus = 200
        app.updateServerConfig(saved.copy(deviceToken = "second"))
        release.countDown()
        await { app.currentMe.value.userId == 8L }
        assertEquals("second", app.serverConfig.value.deviceToken)
        assertNull(app.signInNotice.value)
    }
}

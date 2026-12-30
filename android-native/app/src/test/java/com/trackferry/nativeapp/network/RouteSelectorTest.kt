package com.trackferry.nativeapp.network

import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RouteSelectorTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun reloginKeepsBothAddressesAndReportsTheOneThatAuthenticatedTheMember() = runTest {
        val saved = ServerConfig(lanUrl = "http://192.168.1.10:18561", wanUrl = "https://music.example.com/tf", serverId = "mine")
        var username = ""
        val api = ClientApiService(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("${saved.wanUrl}/api/client/v1/auth", request.url.toString())
            val body = Buffer().also { request.body!!.writeTo(it) }
            username = JSONObject(body.readUtf8()).getString("username")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"server_id":"mine","token":"fictional","device":{"id":"phone"}}""".toResponseBody()).build()
        }.build())
        var updated = saved
        var login = RouteStatus()
        val repo = NetworkRepository(files.root, api, RouteSelector(api), { saved },
            onAuthenticated = { config, route -> updated = config; login = route }, scope = backgroundScope)
        assertTrue(repo.loginWithPassword(saved.wanUrl + "/", "fictional", "phone", "member").ok)
        assertEquals("member", username)
        assertEquals(saved.lanUrl, updated.lanUrl)
        assertEquals(saved.wanUrl, updated.wanUrl)
        assertEquals(RouteKind.Wan, login.kind)
        assertEquals(saved.wanUrl, login.baseUrlFor(updated))
        assertNull(login.baseUrlFor(updated.copy(serverId = "other")))
        assertNull(login.baseUrlFor(updated.copy(wanUrl = "")))
    }

    @Test fun offlineDoesNotRestoreTheWrongLanWhenWanTimesOut() = runTest {
        val config = ServerConfig(lanUrl = "http://192.168.1.10:18561", wanUrl = "https://music.example.com", serverId = "mine")
        var available = false
        val selector = RouteSelector(PingProbe { url, timeout ->
            if (url == config.lanUrl) PingResult(true, "other") else {
                if (!available) delay(timeout + 500)
                PingResult(true, "mine")
            }
        })
        val (offline, _) = selector.selectRoute(config, isOnWifi = true)
        assertEquals(RouteKind.Offline, offline.kind)
        assertNull(offline.baseUrlFor(config))
        available = true
        val (recovered, _) = selector.selectRoute(config, isOnWifi = true)
        assertEquals(config.wanUrl, recovered.baseUrlFor(config))
    }

    @Test
    fun selectsLanOnWifiWhenReachableAndServerIdMatches() = runTest {
        val selector = RouteSelector(
            probe = PingProbe { url, _ ->
                if (url.startsWith("http://192.168.")) {
                    PingResult(reachable = true, serverId = "srv-home-1", latencyMs = 6)
                } else {
                    PingResult(reachable = true, serverId = "srv-home-1", latencyMs = 42)
                }
            }
        )
        val config = ServerConfig(
            lanUrl = "http://192.168.1.10:18561",
            wanUrl = "https://music.example.com",
            serverId = "srv-home-1",
            isSandboxMode = false,
            lanQuality = QualityTier.Original,
            wanQuality = QualityTier.High320,
        )

        val (route, quality) = selector.selectRoute(config, isOnWifi = true)
        assertEquals(RouteKind.Lan, route.kind)
        assertEquals(QualityTier.Original, quality)
        assertEquals(6, route.latencyMs)
    }

    @Test
    fun fallsBackToWanWhenLanServerIdMismatchesOrOnCellular() = runTest {
        val selector = RouteSelector(
            probe = PingProbe { url, _ ->
                if (url.startsWith("http://192.168.")) {
                    PingResult(reachable = true, serverId = "wrong-server", latencyMs = 5)
                } else {
                    PingResult(reachable = true, serverId = "srv-home-1", latencyMs = 38)
                }
            }
        )
        val config = ServerConfig(
            lanUrl = "http://192.168.1.10:18561",
            wanUrl = "https://music.example.com",
            serverId = "srv-home-1",
            isSandboxMode = false,
            lanQuality = QualityTier.Original,
            wanQuality = QualityTier.Standard192,
        )

        val (routeWifi, qualityWifi) = selector.selectRoute(config, isOnWifi = true)
        assertEquals(RouteKind.Wan, routeWifi.kind)
        assertEquals(QualityTier.Standard192, qualityWifi)

        val (routeCell, qualityCell) = selector.selectRoute(config, isOnWifi = false)
        assertEquals(RouteKind.Wan, routeCell.kind)
        assertEquals(QualityTier.Standard192, qualityCell)
    }

    @Test
    fun entersOfflineWhenBothRoutesFail() = runTest {
        val selector = RouteSelector(probe = PingProbe { _, _ -> PingResult(reachable = false) })
        val config = ServerConfig(isSandboxMode = false)
        val (route, _) = selector.selectRoute(config, isOnWifi = true)
        assertEquals(RouteKind.Offline, route.kind)
    }
}

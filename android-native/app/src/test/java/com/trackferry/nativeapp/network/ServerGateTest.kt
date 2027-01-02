package com.trackferry.nativeapp.network

import com.sun.net.httpserver.HttpServer
import com.trackferry.nativeapp.model.ServerConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class ServerGateTest {
    private val servers = mutableListOf<HttpServer>()

    private class Seen(val path: String, val auth: String?)
    private class Fake(val base: String, val seen: CopyOnWriteArrayList<Seen>)

    private fun fake(reply: (path: String) -> Triple<Int, Map<String, String>, String> = { Triple(200, emptyMap(), "{}") }): Fake {
        val seen = CopyOnWriteArrayList<Seen>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            seen += Seen(ex.requestURI.toString(), ex.requestHeaders.getFirst("Authorization"))
            val (code, headers, body) = reply(ex.requestURI.path)
            headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return Fake("http://127.0.0.1:${server.address.port}", seen)
    }

    @After
    fun stop() = servers.forEach { it.stop(0) }

    private val rejected = CopyOnWriteArrayList<String>()

    private fun client(cfg: ServerConfig, active: String = "") =
        OkHttpClient.Builder().addInterceptor(ServerGate({ cfg }, { active }, { token, _ -> rejected += token })).build()

    private fun get(client: OkHttpClient, url: String, token: String? = null): Int {
        val req = Request.Builder().url(url).apply { if (token != null) header("Authorization", "Bearer $token") }.build()
        return client.newCall(req).execute().use { it.code }
    }

    @Test
    fun listeningModeOnlySendsMusicIdentityAndOwnDeviceRequests() {
        val service = fake()
        val config = ServerConfig(lanUrl = service.base, deviceToken = "fictional")
        val client = OkHttpClient.Builder().addInterceptor(ServerGate({ config }, { service.base }, { _, _ -> }, { false })).build()
        val blocked = listOf("live", "devices", "devices/1/play", "alarms", "library/missing", "acquire", "sources", "users",
            "tv/outputs", "client/v1/live", "client/v1/outputs", "client/v1/handoff", "client/v1/update/server/install")
        blocked.forEach { route ->
            val attempt = runCatching { get(client, "${service.base}/api/$route", config.deviceToken) }
            assertTrue(route, attempt.exceptionOrNull() is java.io.IOException)
        }
        assertTrue(service.seen.isEmpty())
        val allowed = listOf("me/devices", "client/v1/me", "here", "client/v1/update", "client/v1/stream/1",
            "lists/playlist-writes", "lists/playlist-writes/batch")
        allowed.forEach { route -> assertEquals(200, get(client, "${service.base}/api/$route", config.deviceToken)) }
        assertEquals(allowed.map { "/api/$it" }, service.seen.map { it.path })
    }

    @Test
    fun publicPlainHttpIsFlaggedNotBlocked() {
        listOf(
            "http://192.168.88.7:18561", "http://10.0.0.2", "http://172.16.3.4", "http://172.31.3.4",
            "http://100.100.1.2", "http://nas:18561", "http://nas.local", "http://nas.lan", "http://[fd12::1]:18561",
            "http://[::1]", "https://music.example.com", "https://8.8.8.8",
        ).forEach { assertFalse(it, ServerGate.isPublicCleartext(it.toHttpUrl())) }
        listOf(
            "http://music.example.com", "http://8.8.8.8", "http://172.32.0.1", "http://100.128.0.1",
            "http://192.168.1.10.example.com", "http://[2001:db8::1]",
        ).forEach { assertTrue(it, ServerGate.isPublicCleartext(it.toHttpUrl())) }
    }

    @Test
    fun ddnsOverHttpReachesTheConfiguredServer() = runTest {
        val server = fake { path ->
            if (path == "/api/session") Triple(200, emptyMap(), """{"setup_required":false}""")
            else Triple(200, emptyMap(), """{"server_id":"mine"}""")
        }
        val address = server.base.replace("127.0.0.1", "nas.example.org")
        val cfg = ServerConfig(wanUrl = address, serverId = "mine", deviceToken = "test")
        val api = ClientApiService(client(cfg).newBuilder().dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                assertEquals("nas.example.org", hostname)
                return listOf(InetAddress.getByName("127.0.0.1"))
            }
        }).build())
        assertEquals(address, (api.checkSavedServer(cfg) as ServerCheck.Ready).baseUrl)
        assertEquals(listOf("/api/session", "/api/client/v1/ping"), server.seen.map { it.path })
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun cleartextBlockKeepsCredentialsAndExplainsEveryConnectionStep() = runBlocking {
        val address = "http://nas.example.org:18561"
        val cfg = ServerConfig(wanUrl = address, serverId = "mine", deviceToken = "test")
        val api = ClientApiService(client(cfg).newBuilder().addInterceptor {
            throw java.net.UnknownServiceException("CLEARTEXT communication to nas.example.org not permitted")
        }.build())
        val messages = listOf(
            (api.checkServer(address) as ServerCheck.Failed).message,
            api.loginWithPassword(address, "test", "phone").error,
            api.startPairing(address, "phone").error,
            api.pollPairing(address, "pair").error,
            RouteSelector(api).selectRoute(cfg, false).first.bannerMessage,
        )
        messages.forEach { assertTrue(it, it.orEmpty().contains("HTTPS")) }
        assertTrue(api.fetchMe(address, "test").isFailure)
        assertTrue(api.syncLibrary(address, "test", since = 0).isFailure)
        assertTrue(rejected.isEmpty())
        assertTrue(connectErrorText(java.net.UnknownHostException()).contains("DNS"))
        assertTrue(connectErrorText(javax.net.ssl.SSLHandshakeException("test")).contains("证书"))
        assertTrue(connectErrorText(java.net.SocketTimeoutException()).contains("超时"))
    }

    @Test
    fun proxyChallengesAndRedirectsCannotRevokeTheToken() {
        val gateway = fake { Triple(401, mapOf("WWW-Authenticate" to "Bearer realm=\"trackferry-client\""), "{}") }
        val own = fake { path ->
            if (path == "/moved") Triple(302, mapOf("Location" to "${gateway.base}/login"), "{}")
            else Triple(401, mapOf("WWW-Authenticate" to "Bearer realm=\"trackferry-gateway\""), "{}")
        }
        val c = client(ServerConfig(wanUrl = own.base, deviceToken = "test"))
        assertEquals(401, get(c, "${own.base}/moved", "test"))
        assertEquals(401, get(c, "${own.base}/login", "test"))
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun tokenGoesToOwnServerOnly() {
        val own = fake()
        val other = fake()
        val c = client(ServerConfig(lanUrl = own.base, deviceToken = "tok"))
        get(c, "${own.base}/api/me", "tok")
        get(c, "${other.base}/cover.jpg", "tok")
        assertEquals("Bearer tok", own.seen.single().auth)
        assertNull(other.seen.single().auth)
    }

    @Test
    fun mediaFollowsTheActiveRoute() {
        val lan = fake()
        val wan = fake()
        val cfg = ServerConfig(lanUrl = lan.base, wanUrl = "${wan.base}/music", deviceToken = "tok")
        val c = client(cfg, active = "${wan.base}/music")
        get(c, "${lan.base}/api/client/v1/stream/12?quality=320", "tok")
        assertEquals("/music/api/client/v1/stream/12?quality=320", wan.seen.single().path)
        assertEquals("Bearer tok", wan.seen.single().auth)
        get(c, "${lan.base}/api/client/v1/mv/12/stream?v=3", "tok")
        assertEquals("/music/api/client/v1/mv/12/stream?v=3", wan.seen.last().path)
        // 选路探测必须打到指定的地址，不能被改写
        get(c, "${lan.base}/api/client/v1/ping")
        assertEquals("/api/client/v1/ping", lan.seen.single().path)
    }

    @Test
    fun anOfflineMediaAddressDoesNotConfirmOrRejectAnAccount() {
        val old = fake { Triple(401, mapOf("WWW-Authenticate" to "Bearer realm=\"trackferry-client\""), "{}") }
        val config = ServerConfig(lanUrl = old.base, serverId = "mine", deviceToken = "fictional")
        val c = client(config, active = "")
        val result = runCatching { get(c, "${old.base}/api/client/v1/cover/7", config.deviceToken) }
        assertTrue(result.exceptionOrNull() is java.io.IOException)
        assertTrue(old.seen.isEmpty())
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun aQueuedRequestCannotSendTheLoginToThePreviousRoute() {
        val lan = fake()
        val wan = fake()
        val cfg = ServerConfig(lanUrl = lan.base, wanUrl = wan.base, deviceToken = "fictional")
        val c = client(cfg, active = wan.base)
        val result = runCatching { get(c, "${lan.base}/api/client/v1/library/sync", cfg.deviceToken) }
        assertTrue(result.exceptionOrNull() is java.io.IOException)
        assertTrue(lan.seen.isEmpty())
        assertTrue(wan.seen.isEmpty())
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun aConfirmedPermissionChangeStillRequestsNewPermissions() {
        val own = fake { Triple(403, emptyMap(), """{"error":"local_only"}""") }
        val cfg = ServerConfig(lanUrl = own.base, deviceToken = "fictional")
        val changed = mutableListOf<String>()
        val c = OkHttpClient.Builder().addInterceptor(ServerGate({ cfg }, { own.base }, { token, _ -> rejected += token },
            onExperienceChanged = { changed += it })).build()
        assertEquals(403, get(c, "${own.base}/api/devices", cfg.deviceToken))
        assertEquals(listOf(cfg.deviceToken), changed)
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun onlyATokenRejectionSignsOut() {
        val server = fake { path ->
            if (path == "/api/password") Triple(401, emptyMap(), "{}")
            else Triple(401, mapOf("WWW-Authenticate" to "Bearer realm=\"trackferry-client\""), "{}")
        }
        val c = client(ServerConfig(lanUrl = server.base, deviceToken = "tok"))
        get(c, "${server.base}/api/password", "tok")
        get(c, "${server.base}/api/me", "older-token")
        get(c, "${server.base}/api/me")
        assertTrue(rejected.isEmpty())
        get(c, "${server.base}/api/me", "tok")
        assertEquals(listOf("tok"), rejected.toList())
    }

    @Test
    fun addressesAreCompleted() {
        assertEquals(listOf("http://192.168.8.8:18561", "http://192.168.8.8"), ServerAddress.candidates(" 192.168.8.8 "))
        assertEquals(listOf("http://192.168.8.8:9000"), ServerAddress.candidates("192.168.8.8:9000/"))
        assertEquals(listOf("https://music.example.com", "http://music.example.com"), ServerAddress.candidates("music.example.com"))
        assertEquals(listOf("https://203.0.113.9:18561", "http://203.0.113.9:18561"), ServerAddress.candidates("203.0.113.9:18561"))
        assertEquals(listOf("http://203.0.113.9:18561"), ServerAddress.candidates("http://203.0.113.9:18561"))
        assertEquals(listOf("https://music.example.com/tf"), ServerAddress.candidates("https://music.example.com/tf/#/settings"))
        assertEquals(listOf("http://[fd12::1]:18561", "http://[fd12::1]"), ServerAddress.candidates("http://[fd12::1]"))
        assertTrue(ServerAddress.candidates("").isEmpty())
        assertTrue(ServerAddress.candidates("my nas").isEmpty())
    }

    @Test
    fun savedAddressesMustFindTheOriginalServerButAnExplicitChoiceMayChangeIt() = runTest {
        fun instance(id: String) = fake { path ->
            val body = if (path == "/api/session") """{"setup_required":false}""" else """{"server_id":"$id"}"""
            Triple(200, emptyMap(), body)
        }
        val lan = instance("other")
        val wan = instance("mine")
        val saved = ServerConfig(lanUrl = lan.base, wanUrl = wan.base, serverId = "mine")
        val api = ClientApiService(client(saved))
        assertEquals(wan.base, (api.checkSavedServer(saved) as ServerCheck.Ready).baseUrl)
        assertTrue(api.checkSavedServer(saved.copy(serverId = "missing")) is ServerCheck.Failed)
        assertEquals("other", (api.checkServer(lan.base) as ServerCheck.Ready).serverId)
        assertEquals(lan.base, (api.checkSavedServer(saved.copy(serverId = "")) as ServerCheck.Ready).baseUrl)
        assertTrue((lan.seen + wan.seen).all { it.auth == null && it.path in listOf("/api/session", "/api/client/v1/ping") })
    }

    @Test
    fun checkServerTellsWhatIsThere() = runTest {
        val api = ClientApiService(client(ServerConfig()))
        val fresh = fake { path ->
            when (path) {
                "/api/session" -> Triple(200, emptyMap(), """{"setup_required":true,"packaged":true,"setup_code":"ABCD2345"}""")
                else -> Triple(200, emptyMap(), """{"server_id":"srv-1","name":"测试机","version":"9.9.9"}""")
            }
        }
        val ready = api.checkServer(fresh.base) as ServerCheck.Ready
        assertTrue(ready.setupRequired)
        assertEquals("ABCD2345", ready.setupCode)
        assertEquals("srv-1", ready.serverId)

        val old = fake { path ->
            if (path == "/api/session") Triple(200, emptyMap(), """{"setup_required":false}""") else Triple(404, emptyMap(), "")
        }
        assertTrue((api.checkServer(old.base) as ServerCheck.Failed).message.contains("版本太旧"))
        val stranger = fake { Triple(200, emptyMap(), "<html></html>") }
        assertEquals("这个地址不是 TrackFerry", (api.checkServer(stranger.base) as ServerCheck.Failed).message)
    }
}

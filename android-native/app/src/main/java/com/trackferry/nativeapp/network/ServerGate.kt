package com.trackferry.nativeapp.network

import com.trackferry.nativeapp.model.ServerConfig
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response

/**
 * 全部 HTTP 客户端共用的一道闸：
 * - 公网明文 HTTP 也放行（很多人没条件配 HTTPS），由连接页给出没加密的提醒；
 * - 设备令牌等同管理权限，只发给自己的服务端，绝不带给第三方图床或音源；
 * - 曲目里的音频、封面和正在看的 MV 地址是先前写下的，内外网切换后改走当前可用的地址；
 * - 服务端明确拒绝当前令牌时通知应用回到登录页。
 */
class ServerGate(
    private val config: () -> ServerConfig,
    private val activeBaseUrl: () -> String,
    private val onTokenRejected: (token: String, base: HttpUrl) -> Unit,
    private val allowHome: () -> Boolean = { true },
    private val onExperienceChanged: (String) -> Unit = {},
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val cfg = config()
        val original = chain.request()
        val ownToken = cfg.deviceToken
        val carriesOwnToken = ownToken.isNotBlank() && original.header("Authorization") == "Bearer $ownToken"
        val bases = serverBases(cfg)
        val url = followRoute(original.url, bases, carriesOwnToken)
        val base = bases.firstOrNull { suffixUnder(url, it) != null }
        val request = original.newBuilder().url(url).apply {
            if (carriesOwnToken && base == null) removeHeader("Authorization")
        }.build()

        if (base != null && !allowHome() && homePath(url.encodedPath))
            throw java.io.IOException("当前无法使用家庭控制")
        // 请求排队期间可能已经切线。普通接口不能把写操作改投到另一个地址。
        if (carriesOwnToken && base != null && !isCurrentBase(base, cfg, activeBaseUrl()))
            throw java.io.IOException("服务端地址已切换")
        val response = chain.proceed(request)
        if (!carriesOwnToken || base == null || (response.code != 401 && response.code != 403)) return response
        // 重定向后的登录页无权撤销原地址的令牌。
        if (response.request.url != request.url || !isCurrentBase(base, config(), activeBaseUrl())) return response
        if (isTokenRejection(response.code, response.header("WWW-Authenticate"))) {
            onTokenRejected(ownToken, base)
        } else if (response.code == 403 && allowHome() &&
            runCatching { org.json.JSONObject(response.peekBody(2048).string()).optString("error") == "local_only" }.getOrDefault(false)) {
            onExperienceChanged(ownToken)
        }
        return response
    }

    private fun followRoute(url: HttpUrl, bases: List<HttpUrl>, carriesOwnToken: Boolean): HttpUrl {
        if (MEDIA_PATHS.none { url.encodedPath.contains(it) }) return url
        val base = bases.firstOrNull { suffixUnder(url, it) != null } ?: return url
        val active = activeBaseUrl().trimEnd('/')
        // 离线镜像里的旧地址可以定位缓存，不能拿它代替选路发起带身份的取流。
        if (active.isBlank() && carriesOwnToken) throw java.io.IOException("未连接到 TrackFerry 服务端")
        if (active.isBlank()) return url
        return "$active${suffixUnder(url, base)}".toHttpUrlOrNull() ?: url
    }

    companion object {
        private val homeRoute = Regex("""/api/(?:devices|commands|live|alarms|cast|tv|observer|takeover|xiaomi|acquire|sources|feiniu|listening|playing|logs|hooks|home|ai-mode|users|storage|config|intent|route|status|public-url|library/missing(?:\.csv)?|client/v1/(?:live|outputs|handoff|update/server))(?:/|$)""")
        internal fun homePath(path: String) = homeRoute.containsMatchIn(path)
        private val MEDIA_PATHS = listOf("/api/client/v1/stream/", "/api/client/v1/cover/", "/api/client/v1/mv/")
        private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home.arpa", ".localhost")

        private fun serverBases(cfg: ServerConfig): List<HttpUrl> =
            listOf(cfg.lanUrl, cfg.wanUrl).mapNotNull { it.trim().trimEnd('/').toHttpUrlOrNull() }
                .sortedByDescending { it.encodedPath.length }

        // 离线手动同步会自行探测。只有已换到另一条线路或原地址已移除，旧请求才失效。
        internal fun isCurrentBase(base: HttpUrl, cfg: ServerConfig, activeUrl: String): Boolean {
            val active = activeUrl.trimEnd('/').toHttpUrlOrNull()
            return if (active != null) base == active else base in serverBases(cfg)
        }

        /** [url] 属于 [base] 时返回去掉地址前缀后的部分（含查询），否则 null。反代放在子路径下也能认。 */
        private fun suffixUnder(url: HttpUrl, base: HttpUrl): String? {
            if (url.scheme != base.scheme || url.host != base.host || url.port != base.port) return null
            val prefix = base.encodedPath.trimEnd('/')
            if (!url.encodedPath.startsWith("$prefix/")) return null
            return url.encodedPath.removePrefix(prefix) + (url.encodedQuery?.let { "?$it" } ?: "")
        }

        /** 密码填错、小米登录失败也是 401，但只有令牌被拒时服务端才带这个响应头。 */
        fun isTokenRejection(code: Int, authenticate: String?): Boolean =
            code == 401 && (authenticate.equals("Bearer realm=\"trackferry\"", ignoreCase = true) ||
                authenticate.equals("Bearer realm=\"trackferry-client\"", ignoreCase = true))

        /** 公网地址走明文 HTTP：能连，但密码和令牌在路上没加密，界面要提醒。 */
        fun isPublicCleartext(url: HttpUrl): Boolean = !url.isHttps && !isLocalHost(url.host)

        /** 只看字面，不查 DNS：域名解析结果可以被别人改，不能拿来决定能不能走明文。 */
        fun isLocalHost(rawHost: String): Boolean {
            val host = rawHost.lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
            if (host.isBlank()) return false
            if (host.contains(':')) return isLocalIpv6(host)
            val octets = host.split('.').map { it.toIntOrNull() }
            if (octets.size == 4 && octets.all { it != null && it in 0..255 }) {
                val a = octets[0]!!
                val b = octets[1]!!
                return a == 10 || a == 127 ||
                    (a == 172 && b in 16..31) ||
                    (a == 192 && b == 168) ||
                    (a == 169 && b == 254) ||
                    (a == 100 && b in 64..127)
            }
            return !host.contains('.') || LOCAL_SUFFIXES.any { host.endsWith(it) }
        }

        private fun isLocalIpv6(host: String): Boolean {
            if (host == "::1") return true
            val first = host.substringBefore(':').toIntOrNull(16) ?: return false
            return first in 0xfc00..0xfdff || first in 0xfe80..0xfebf
        }
    }
}

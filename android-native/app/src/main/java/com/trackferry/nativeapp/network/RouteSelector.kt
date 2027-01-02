package com.trackferry.nativeapp.network

import com.trackferry.nativeapp.core.TfCoreBridge
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

data class PingResult(
    val reachable: Boolean,
    val serverId: String = "",
    val version: String = "",
    val protocolVersion: String = "1",
    val latencyMs: Int = 0,
    val minClientProtocol: Int = 1,
    val error: String? = null,
)

fun interface PingProbe {
    suspend fun ping(baseUrl: String, timeoutMs: Long): PingResult
}

/** 只用登录或探测确认过、且仍属于当前配置的地址。离线时保存的地址只供下次探测。 */
internal fun RouteStatus.baseUrlFor(config: ServerConfig): String? {
    if (config.isSandboxMode || serverId.isBlank() || config.serverId.isNotBlank() && serverId != config.serverId) return null
    val configured = when (kind) {
        RouteKind.Lan -> config.lanUrl
        RouteKind.Wan -> config.wanUrl
        else -> return null
    }
    val base = activeUrl.trimEnd('/')
    return base.takeIf { it == configured.trimEnd('/') && (it.startsWith("http://") || it.startsWith("https://")) }
}

/**
 * 内外网双地址自动选路器：
 * - 处于 Wi-Fi 时优先 400ms 短超时探测局域网地址；
 * - 校验 `server_id` 防止串服；
 * - 不可达或处于蜂窝网时自动切公网反代，并按链路联动推荐音质档位。
 */
class RouteSelector(
    private val probe: PingProbe,
    private val lanProbeTimeoutMs: Long = 400L,
    private val wanProbeTimeoutMs: Long = 2000L,
) {
    suspend fun selectRoute(
        config: ServerConfig,
        isOnWifi: Boolean,
    ): Pair<RouteStatus, QualityTier> {
        if (config.isSandboxMode) {
            return RouteStatus(
                kind = RouteKind.Sandbox,
                activeUrl = "sandbox://local",
                latencyMs = 8,
                serverId = config.serverId,
            ) to routeQuality(config, "lan", config.lanQuality)
        }

        val lanIsOnlyRoute = config.wanUrl.isBlank()
        val plan = TfCoreBridge.clientPolicy("route") {
            put("platform", "android")
            put("lan", config.lanUrl.isNotBlank())
            put("wan", config.wanUrl.isNotBlank())
            put("local_network", isOnWifi)
        } as? JSONObject
        val tryLan = plan?.optBoolean("lan") ?: (!TfCoreBridge.isNativeAvailable && (isOnWifi || lanIsOnlyRoute) && config.lanUrl.isNotBlank())
        val tryWan = plan?.optBoolean("wan") ?: (!TfCoreBridge.isNativeAvailable && config.wanUrl.isNotBlank())
        fun failure(ping: PingResult?) = when {
            ping == null -> "连接超时，请检查网络后重试"
            ping.reachable -> "这个地址指向另一台服务端，请确认地址"
            else -> ping.error ?: "请检查地址和反代是否指向 TrackFerry"
        }
        var reason: String? = null
        if (tryLan) {
            val useWanTimeout = plan?.getBoolean("lan_uses_wan_timeout") ?: lanIsOnlyRoute
            val timeoutMs = if (useWanTimeout) wanProbeTimeoutMs else lanProbeTimeoutMs
            val lan = withTimeoutOrNull(timeoutMs + 50L) {
                probe.ping(config.lanUrl.trimEnd('/'), timeoutMs)
            }
            if (lan != null && lan.reachable && matchesServerId(config.serverId, lan.serverId)) {
                // 走手机流量时即使通过组网连到了在家地址，也一律按「在外」音质播放。
                val effectiveQualityRoute = if (isOnWifi) "lan" else "wan"
                val fallbackQuality = if (isOnWifi) config.lanQuality else config.wanQuality
                return RouteStatus(
                    kind = RouteKind.Lan,
                    activeUrl = config.lanUrl.trimEnd('/'),
                    latencyMs = lan.latencyMs.coerceAtLeast(1),
                    serverId = lan.serverId.ifBlank { config.serverId },
                    bannerMessage = "当前走在家线路（${lan.latencyMs}ms）",
                    minClientProtocol = lan.minClientProtocol,
                ) to routeQuality(config, effectiveQualityRoute, fallbackQuality)
            }
            reason = failure(lan)
        }

        if (tryWan) {
            val wan = withTimeoutOrNull(wanProbeTimeoutMs + 100L) {
                probe.ping(config.wanUrl.trimEnd('/'), wanProbeTimeoutMs)
            }
            if (wan != null && wan.reachable && matchesServerId(config.serverId, wan.serverId)) {
                return RouteStatus(
                    kind = RouteKind.Wan,
                    activeUrl = config.wanUrl.trimEnd('/'),
                    latencyMs = wan.latencyMs.coerceAtLeast(1),
                    serverId = wan.serverId.ifBlank { config.serverId },
                    bannerMessage = "当前走在外线路（${wan.latencyMs}ms）",
                    minClientProtocol = wan.minClientProtocol,
                ) to routeQuality(config, "wan", config.wanQuality)
            }
            reason = failure(wan)
        }

        return RouteStatus(
            kind = RouteKind.Offline,
            activeUrl = "",
            latencyMs = 0,
            serverId = config.serverId,
            bannerMessage = reason ?: "请检查服务端地址和网络",
        ) to routeQuality(config, "offline", QualityTier.Standard192)
    }

    private fun routeQuality(config: ServerConfig, route: String, fallback: QualityTier): QualityTier {
        val value = TfCoreBridge.clientPolicy("quality") {
            put("weak", false)
            put("route", route)
            put("lan", config.lanQuality.key)
            put("wan", config.wanQuality.key)
        } as? String
        return QualityTier.entries.firstOrNull { it.key == value } ?: fallback
    }

    /** 这个地址现在连得上，而且就是 [serverId] 这台。 */
    suspend fun reaches(baseUrl: String, serverId: String): Boolean {
        val r = withTimeoutOrNull(wanProbeTimeoutMs + 100L) { probe.ping(baseUrl.trimEnd('/'), wanProbeTimeoutMs) }
        return r != null && r.reachable && matchesServerId(serverId, r.serverId)
    }

    private fun matchesServerId(expected: String, actual: String): Boolean {
        return TfCoreBridge.clientPolicy("identity") {
            put("expected", expected)
            put("actual", actual)
        } as? Boolean ?: (!TfCoreBridge.isNativeAvailable && actual.isNotBlank() && (expected.isBlank() || expected == actual))
    }
}

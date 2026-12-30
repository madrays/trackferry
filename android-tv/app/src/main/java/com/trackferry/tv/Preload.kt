package com.trackferry.tv

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class PreloadNetwork(val label: String, val note: String) {
    Off("关闭", "只保留正常播放缓冲"),
    Free("仅非计费网络", "无法判断是否计费时不预加载"),
    All("允许移动数据", "所有已连接网络，可能产生流量费"),
}

internal val preloadSizes = listOf(32, 64, 128)

internal data class PreloadOptions(
    val network: PreloadNetwork = PreloadNetwork.Free,
    val weak: Boolean = false,
    val sizeMb: Int = 64,
) {
    val limit get() = sizeMb.toLong() shl 20
    fun allows(unmetered: Boolean?, saving: Boolean) = !saving &&
        (network == PreloadNetwork.All || network == PreloadNetwork.Free && unmetered == true)

    // 车机已有 60～180 秒缓冲，等到最后一分钟才准备往往会和播放器重复取流。
    fun ready(car: Boolean, remaining: Long, buffered: Long): Boolean {
        val window = if (car) (if (weak) 270_000L else 210_000L) else (if (weak) 120_000L else 60_000L)
        val reserve = if (weak) 30_000L else 15_000L
        return remaining in 1..window && buffered >= minOf(reserve, remaining)
    }
}

/** 两种模式共用本机偏好。车机容量仍由 CarMode.keep 管。 */
internal object PreloadSettings {
    private val current = MutableStateFlow(PreloadOptions())
    val options: StateFlow<PreloadOptions> = current
    val used = MutableStateFlow(0L)
    private fun store(context: Context) = context.getSharedPreferences("tv_preload", Context.MODE_PRIVATE)

    fun load(context: Context) {
        val prefs = store(context)
        current.value = PreloadOptions(
            PreloadNetwork.entries.firstOrNull { it.name == prefs.getString("network", null) } ?: PreloadNetwork.Free,
            prefs.getBoolean("weak", false),
            prefs.getInt("size", 64).takeIf { it in preloadSizes } ?: 64,
        )
    }

    fun choose(context: Context, value: PreloadOptions) {
        require(value.sizeMb in preloadSizes)
        store(context).edit().putString("network", value.network.name).putBoolean("weak", value.weak)
            .putInt("size", value.sizeMb).apply()
        current.value = value
    }
}

internal fun preloadNetwork(context: Context, nas: NasConnection, options: PreloadOptions, car: Boolean): Network? {
    if (options.network == PreloadNetwork.Off) return null
    return runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val now = manager.activeNetwork ?: return null
        val saving = Build.VERSION.SDK_INT >= 24 && when (manager.restrictBackgroundStatus) {
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED, ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> true
            else -> false
        }
        val unmetered = manager.getNetworkCapabilities(now)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) && !manager.isActiveNetworkMetered
        }
        now.takeIf { options.allows(unmetered, saving) && (!car || !CarKeeper.needsConsent(nas, now)) }
    }.getOrNull()
}

/** TvOrder 已排好真实顺序。只看自然走到的下一项，不触发手动切歌或重排。 */
internal fun Player.nextForPreload(): MediaItem? {
    if (repeatMode == Player.REPEAT_MODE_ONE || mediaItemCount < 2) return null
    val next = nextMediaItemIndex
    return if (next in 0 until mediaItemCount && next != currentMediaItemIndex) getMediaItemAt(next) else null
}

/** 车机只看接下来三个位置。沿播放器的实际顺序走，短队列绕回当前就停。 */
internal fun Player.carAhead(): List<MediaItem> {
    val first = nextForPreload() ?: return emptyList()
    val items = mutableListOf(first)
    val timeline = currentTimeline
    var index = nextMediaItemIndex
    while (items.size < 3 && index in 0 until timeline.windowCount) {
        index = timeline.getNextWindowIndex(index, repeatMode, shuffleModeEnabled)
        if (index !in 0 until mediaItemCount || index == currentMediaItemIndex) break
        items.add(getMediaItemAt(index))
    }
    return items
}

package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.PreloadNetwork
import com.trackferry.nativeapp.data.PreloadSettings
import com.trackferry.nativeapp.data.PreloadUsage
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.spec

private val PreloadNetwork.label get() = when (this) {
    PreloadNetwork.Off -> "关闭"
    PreloadNetwork.Unmetered -> "仅非计费网络"
    PreloadNetwork.All -> "允许移动数据"
}

@Composable
internal fun PreloadSettingsCard(app: TrackFerryApp, expanded: Boolean, toggle: () -> Unit) {
    val audio = app.playbackController.nextAudio ?: return
    val settings by audio.settings.collectAsState()
    val config by app.serverConfig.collectAsState()
    SettingAccordionCard(
        title = "预加载与缓存",
        says = "${settings.network.label} · ${if (settings.weakNetwork) "弱网" else "常规"} · ${settings.limitMb} MB",
        icon = { SettingNotesIcon(LocalPalette.current.ink2) },
        expanded = expanded,
        onToggle = toggle,
    ) {
        val usage by audio.usage.collectAsState()
        PreloadOptions(settings, usage, config.wifiOnlyLosslessDownload, audio::update, audio::clear)
    }
}

@Composable
internal fun PreloadOptions(
    settings: PreloadSettings, usage: PreloadUsage, wifiOnlyLossless: Boolean,
    update: (PreloadSettings) -> Unit, clear: () -> Unit,
) {
    val palette = LocalPalette.current
    val layout = DesignTokens.Layout
    Column(Modifier.fillMaxWidth().spec("preload.options"), verticalArrangement = Arrangement.spacedBy(layout.spaceXlDp)) {
        Column {
            Text("提前准备下一首", color = palette.inkBright, fontSize = DesignTokens.TypeSize.body, fontWeight = FontWeight.Medium)
            Text("只在这台设备上提前缓存下一首曲库歌曲。关闭后，正常缓冲和离线播放不受影响。",
                color = palette.ink2, fontSize = DesignTokens.TypeSize.caption)
            PreloadNetwork.entries.forEach { choice ->
                val hint = when (choice) {
                    PreloadNetwork.Off -> ""
                    PreloadNetwork.Unmetered -> "无法判断是否计费时不预加载"
                    PreloadNetwork.All -> "所有网络都可用，包括计费情况未知的网络"
                }
                ListenOption(choice.label, hint, chosen = settings.network == choice, tag = "preload.${choice.name}") {
                    update(settings.copy(network = choice))
                }
            }
            Text(if (wifiOnlyLossless) "系统省流量开启时暂停预加载。原文件仍只在非计费网络预加载。"
                else "系统省流量开启时暂停预加载。", color = palette.ink2, fontSize = DesignTokens.TypeSize.caption)
        }
        Box(Modifier.spec("preload.buffer")) {
            SettingSegmentedRow("播放缓冲", "弱网时为当前歌曲多缓冲一些，余量充足再准备下一首。",
                listOf("常规", "弱网"), if (settings.weakNetwork) "弱网" else "常规") {
                update(settings.copy(weakNetwork = it == "弱网"))
            }
        }
        Box(Modifier.spec("preload.limit")) {
            SettingSegmentedRow("临时预缓存上限", "已用 ${formatAcquireBytes(usage.usedBytes)}，清理时保留离线下载。",
                PreloadSettings.limits.map { "$it MB" }, "${settings.limitMb} MB") {
                update(settings.copy(limitMb = it.substringBefore(' ').toInt()))
            }
        }
        if (usage.playingBytes > 0L) {
            Text("正在使用的 ${formatAcquireBytes(usage.playingBytes)} 会在换歌后释放。",
                color = palette.ink2, fontSize = DesignTokens.TypeSize.caption)
        }
        SubActionPill("清理临时预缓存", modifier = Modifier.spec("preload.clear", layout.chipRadiusDp),
            enabled = usage.loading || usage.waitingBytes > 0L, onClick = clear)
    }
}

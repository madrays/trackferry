package com.trackferry.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester

/** 播放页里的五段音效切换：直接铺在舞台上。 */
@Composable
internal fun SoundPanel(short: Boolean, first: FocusRequester, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val chosen by SoundSettings.preset.collectAsState()
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(if (short) 10.dp else 18.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("均衡器", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
        }
        EqPresets(chosen, focus = first) { SoundSettings.choose(context, it) }
        PlaybackEffects()
    }
}

@Composable
internal fun PlaybackEffects() {
    val context = LocalContext.current
    val seconds by SoundSettings.fadeSeconds.collectAsState()
    var picking by remember { mutableStateOf(false) }
    fun label(n: Int) = if (n == 0) "关闭" else "$n 秒"
    if (picking) CarSheet("切歌淡化", { picking = false }) { first ->
        SoundSettings.fades.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (n in pair) TvButton(label(n), Modifier.weight(1f).then(if (n == seconds) Modifier.focusRequester(first) else Modifier), selected = n == seconds) {
                    SoundSettings.fade(context, n)
                    picking = false
                }
            }
        }
        CarBack("取消") { picking = false }
    }
    val on by SoundSettings.normalize.collectAsState()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TvButton("响度均衡", selected = on, trailing = if (on) "开" else "关") { SoundSettings.normalize(context, !on) }
        TvButton("切歌淡化", selected = seconds > 0, trailing = label(seconds)) { picking = true }
    }
}

/** 八个预设，四列两行。当前生效的亮字加光条；[onLook] 报告焦点停在哪个上，离开时是 null。 */
@Composable
internal fun EqPresets(chosen: String, modifier: Modifier = Modifier, focus: FocusRequester? = null,
                       onLook: (String?) -> Unit = {}, onChoose: (String) -> Unit) {
    var looking by remember { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        EQ_PRESETS.chunked(if (LocalCarFrame.current?.slim == true) 2 else 4).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { p ->
                    TvButton(
                        p.label,
                        (if (focus != null && p.name == chosen) Modifier.focusRequester(focus) else Modifier).weight(1f),
                        selected = p.name == chosen,
                        look = ButtonLook.Large,
                        onFocus = { on ->
                            if (on) looking = p.name else if (looking == p.name) looking = null
                            onLook(looking)
                        },
                    ) { onChoose(p.name) }
                }
            }
        }
    }
}

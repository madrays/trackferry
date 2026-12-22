package com.trackferry.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text

/** 通用冰透玻璃面板容器（播放页与各子面板共用，保持高通透质感）。 */
@Composable
internal fun StagePanel(modifier: Modifier = Modifier, padding: Dp = 14.dp, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier
            .clip(shape)
            .background(Brush.verticalGradient(listOf(Color(0x2AE3F5FA), Color(0x22233642), Color(0x3E283949))))
            .border(1.dp, Brush.verticalGradient(listOf(Color(0x66BDEDF4), Color(0x267CACC3), Color(0x3ADDA18D))), shape)
            .padding(padding),
        content = content,
    )
}

/** 播放页底部呼出的五段音效快速切换面板。 */
@Composable
internal fun SoundPanel(short: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val chosen by SoundSettings.preset.collectAsState()
    StagePanel(modifier.fillMaxWidth(), padding = 14.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                StageIcon(TvGlyph.Volume, Modifier.size(18.dp), Teal)
                Text("音效", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Text("和网页里的预设一样，只作用于这台电视", color = Muted, fontSize = 12.sp)
            }
            EQ_PRESETS.chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { p ->
                        EqPresetCapsule(
                            label = p.label,
                            chosen = p.name == chosen,
                            height = 44.dp,
                            modifier = Modifier.weight(1f),
                        ) { SoundSettings.choose(context, p.name) }
                    }
                }
            }
            if (!short) Text("小爱音箱自己解码播放，收不到这里的音效。", color = Muted, fontSize = 12.sp)
        }
    }
}

/** 音效预设胶囊按钮：平时玻璃，当前生效微亮带圆点，获得焦点亮白实底配深字。 */
@Composable
internal fun EqPresetCapsule(
    label: String,
    chosen: Boolean,
    height: Dp,
    modifier: Modifier = Modifier,
    onFocused: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale = rememberFocusScale(focused, 1.05f)
    val style = when {
        focused -> GlassStyle.Bright
        chosen -> GlassStyle.Selected
        else -> GlassStyle.Pill
    }
    val ink = when {
        focused -> GlassDarkInk
        chosen -> Ink
        else -> Ink.copy(alpha = .86f)
    }
    val itemShape = RoundedCornerShape(10.dp)
    Surface(
        onClick = onClick,
        modifier = modifier
            .tapToClick(onClick = onClick)
            .scaleBy(scale)
            .height(height)
            .onFocusChanged {
                focused = it.isFocused
                onFocused(it.isFocused)
            }
            .glass(itemShape, style),
        shape = ClickableSurfaceDefaults.shape(itemShape),
        colors = clearSurfaceColors(content = ink, focusedContent = ink),
        border = clearSurfaceBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .97f),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (chosen) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (focused) GlassDarkInk else Accent),
                )
            }
            Text(
                label,
                color = ink,
                fontSize = 15.sp,
                fontWeight = if (focused || chosen) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

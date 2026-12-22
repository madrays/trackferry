package com.trackferry.tv

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class SettingItem { Server, Sound, HomeQuality, AwayQuality, Screen, Update, About }

private val RowDivider = Color.White.copy(alpha = .08f)
private val OnlineGreen = Color(0xFF6FE0B8)

/**
 * 电视设置页：左栏 7 项干净列表，右栏整块玻璃面板。
 * 短屏及底部有播放条时，两栏独立滚动，焦点往返保留当前设置项。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun TvMineScreen(
    nas: NasConnection,
    shelf: Shelf?,
    busy: Boolean,
    gutter: Dp,
    short: Boolean,
    open: (Collection) -> Unit,
    settings: () -> Unit,
) {
    @Suppress("UNUSED_VARIABLE")
    val unusedShelf = shelf
    @Suppress("UNUSED_VARIABLE")
    val unusedBusy = busy
    @Suppress("UNUSED_VARIABLE")
    val unusedOpen = open

    val context = LocalContext.current
    val link = nas.link
    val version = remember(context) { TvUpdate.installed(context) }
    val sound by SoundSettings.preset.collectAsState()
    val awake by ScreenSettings.awake.collectAsState()
    val step by TvUpdate.step.collectAsState()
    var shown by remember { mutableStateOf(SettingItem.Server) }
    var inRightPane by remember { mutableStateOf(false) }
    val railRequesters = remember { SettingItem.entries.associateWith { FocusRequester() } }
    val rightTarget = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        withFrameNanos {}
        runCatching { railRequesters.getValue(shown).requestFocus() }
    }
    LaunchedEffect(nas) {
        val now = TvUpdate.step.value
        if (now is TvUpdate.Step.Idle || now is TvUpdate.Step.Current || now is TvUpdate.Step.Failed) {
            TvUpdate.launch { TvUpdate.check(context, nas) }
        }
    }
    // 从系统“允许安装未知应用”返回后自动继续安装。
    LaunchedEffect(step is TvUpdate.Step.Permission) {
        while (TvUpdate.step.value is TvUpdate.Step.Permission) {
            delay(1_000)
            TvUpdate.launch { TvUpdate.resume(context, nas) }
        }
    }

    // 焦点在右栏时按返回键先回到左栏原项，不直接离开设置页。
    BackHandler(enabled = inRightPane) {
        runCatching { railRequesters.getValue(shown).requestFocus() }
    }

    val both = link.hasBothRoutes
    val items = remember(both) {
        buildList {
            add(SettingItem.Server)
            add(SettingItem.Sound)
            add(SettingItem.HomeQuality)
            if (both) add(SettingItem.AwayQuality)
            add(SettingItem.Screen)
            add(SettingItem.Update)
            add(SettingItem.About)
        }
    }

    fun titleOf(item: SettingItem): String = when (item) {
        SettingItem.Server -> "曲库连接"
        SettingItem.Sound -> "音效"
        SettingItem.HomeQuality -> if (both) "在家音质" else "音质"
        SettingItem.AwayQuality -> "在外音质"
        SettingItem.Screen -> "屏保"
        SettingItem.Update -> "应用更新"
        SettingItem.About -> "关于"
    }

    fun valueOf(item: SettingItem): String = when (item) {
        SettingItem.Server -> if (link.server.web) "在外连接" else "在家直连"
        SettingItem.Sound -> eqPreset(sound).label
        SettingItem.HomeQuality -> qualityName(if (both) link.homeKbps else link.activeKbps)
        SettingItem.AwayQuality -> qualityName(link.awayKbps)
        SettingItem.Screen -> if (awake) "播放常亮" else "跟随系统"
        SettingItem.Update -> when (val s = step) {
            is TvUpdate.Step.Available -> "新版 ${s.version}"
            is TvUpdate.Step.Current -> "已是最新"
            is TvUpdate.Step.Failed -> "未检查成"
            TvUpdate.Step.Idle, TvUpdate.Step.Checking -> "检查中"
            else -> "更新中"
        }
        SettingItem.About -> "v$version"
    }

    fun glyphOf(item: SettingItem): TvGlyph = when (item) {
        SettingItem.Server -> TvGlyph.Home
        SettingItem.Sound -> TvGlyph.Volume
        SettingItem.HomeQuality, SettingItem.AwayQuality -> TvGlyph.Discover
        SettingItem.Screen -> TvGlyph.Screen
        SettingItem.Update -> TvGlyph.Download
        SettingItem.About -> TvGlyph.About
    }

    val hasUpdate = step is TvUpdate.Step.Available
    val canEnterRight = shown != SettingItem.About

    Row(
        Modifier
            .fillMaxSize()
            .padding(horizontal = gutter, vertical = if (short) 4.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(if (short) 20.dp else 30.dp),
    ) {
        // 左栏（38%）：无品牌头、无分组文字，仅以留白分隔三组
        Column(
            Modifier
                .weight(0.38f)
                .fillMaxHeight()
                .focusRestorer(railRequesters.getValue(shown))
                .focusGroup()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(if (short) 2.dp else 4.dp),
        ) {
            items.forEach { item ->
                if (item == SettingItem.Sound || item == SettingItem.Update) {
                    Spacer(Modifier.height(if (short) 8.dp else 12.dp))
                }
                val enterRight = {
                    if (item != SettingItem.About) {
                        runCatching { rightTarget.requestFocus() }
                    }
                }
                SettingNavRow(
                    title = titleOf(item),
                    value = valueOf(item),
                    glyph = glyphOf(item),
                    selected = shown == item,
                    alertDot = item == SettingItem.Update && hasUpdate,
                    short = short,
                    modifier = Modifier
                        .focusRequester(railRequesters.getValue(item))
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionRight) {
                                if (item != SettingItem.About) {
                                    enterRight()
                                    true
                                } else {
                                    true // 关于页无可操作项，右键停留在左栏不误跳
                                }
                            } else {
                                false
                            }
                        },
                    onFocused = {
                        shown = item
                        inRightPane = false
                    },
                    onClick = {
                        if (item == SettingItem.Server) settings()
                        else enterRight()
                    },
                )
            }
        }

        // 右栏（62%）：整块通透玻璃面板，不套二级装饰卡片
        Box(
            Modifier
                .weight(0.62f)
                .fillMaxHeight()
                .padding(bottom = if (short) 6.dp else 12.dp)
                .glass(RoundedCornerShape(26.dp), GlassStyle.Panel)
                .onFocusChanged { inRightPane = it.hasFocus }
                .focusProperties {
                    onEnter = { if (canEnterRight) rightTarget.requestFocus() }
                    onExit = {
                        if (requestedFocusDirection == FocusDirection.Left) {
                            railRequesters[shown]?.requestFocus()
                        }
                    }
                }
                .focusGroup()
                .padding(horizontal = if (short) 20.dp else 26.dp, vertical = if (short) 14.dp else 20.dp),
        ) {
            AnimatedContent(
                targetState = shown,
                transitionSpec = { fadeIn(tween(110)) togetherWith fadeOut(tween(80)) },
                label = "settings pane",
                modifier = Modifier.fillMaxSize(),
            ) { active ->
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(if (short) 10.dp else 14.dp),
                ) {
                    when (active) {
                        SettingItem.Server -> ServerPane(link, both, short, rightTarget, settings)
                        SettingItem.Sound -> SoundPane(sound, short, rightTarget) { SoundSettings.choose(context, it) }
                        SettingItem.HomeQuality, SettingItem.AwayQuality -> {
                            val away = active == SettingItem.AwayQuality || (!both && link.server.web)
                            val chosen = if (away) link.awayKbps else link.homeKbps
                            QualityPane(titleOf(active), away, chosen, short, rightTarget) { kbps ->
                                chooseQuality(context, nas, away, kbps)
                            }
                        }
                        SettingItem.Screen -> ScreenPane(awake, short, rightTarget) { ScreenSettings.choose(context, it) }
                        SettingItem.Update -> UpdatePane(nas, version, short, rightTarget)
                        SettingItem.About -> AboutPane(link.server.name, version, short)
                    }
                }
            }
        }
    }
}

private val QUALITIES = listOf(0 to "原文件", 320 to "320k", 192 to "192k", 128 to "128k")
private fun qualityName(kbps: Int) = QUALITIES.firstOrNull { it.first == kbps }?.second ?: "${kbps}k"

private fun qualityDesc(kbps: Int): String = when (kbps) {
    0 -> "保留无损与母带细节，局域网推荐"
    320 -> "高品 MP3，音质饱满兼顾带宽"
    192 -> "标准清晰，普通网络稳定流畅"
    else -> "弱网时优先不卡顿"
}

private fun chooseQuality(context: android.content.Context, nas: NasConnection, away: Boolean, kbps: Int) {
    val now = NasPlayback.connection?.takeIf { it.link.token == nas.link.token } ?: return
    val next = NasConnection(if (away) now.link.copy(awayKbps = kbps) else now.link.copy(homeKbps = kbps))
    if (next.link == now.link) return
    NasPlayback.connection = next
    NasPlayback.relocated.value = next
    CoroutineScope(Dispatchers.IO).launch { runCatching { TvCredentials(context).save(next.link) } }
}

/* ==================== 通用基础行（导航行 / 标题行 / 选项行 / 信息行） ==================== */

@Composable
private fun SettingNavRow(
    title: String,
    value: String,
    glyph: TvGlyph,
    selected: Boolean,
    alertDot: Boolean,
    short: Boolean,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val style = when {
        focused -> GlassStyle.Bright
        selected -> GlassStyle.Selected
        else -> null
    }
    val titleColor = when {
        focused -> GlassDarkInk
        selected -> Ink
        else -> Ink.copy(alpha = .88f)
    }
    val valueColor = when {
        focused -> GlassDarkInk.copy(alpha = .72f)
        alertDot -> FocusAmber
        selected -> Accent
        else -> Muted
    }
    val itemShape = RoundedCornerShape(10.dp)
    Surface(
        onClick = onClick,
        modifier = modifier
            .tapToClick(onClick = onClick)
            .fillMaxWidth()
            .height(if (short) 42.dp else 48.dp)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .then(
                when {
                    focused -> Modifier.glass(itemShape, GlassStyle.Bright)
                    selected -> Modifier.listRowFocus(true, itemShape, showDivider = false)
                    else -> Modifier
                },
            ),
        shape = ClickableSurfaceDefaults.shape(itemShape),
        colors = clearSurfaceColors(content = titleColor, focusedContent = GlassDarkInk),
        border = clearSurfaceBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .99f),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StageIcon(glyph, Modifier.size(16.dp), titleColor)
            Text(
                title,
                Modifier.weight(1f),
                color = titleColor,
                fontSize = if (short) 15.sp else 16.sp,
                fontWeight = if (focused || selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (alertDot) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(if (focused) GlassDarkInk else FocusAmber))
            }
            Text(
                value,
                color = valueColor,
                fontSize = if (short) 13.sp else 14.sp,
                fontWeight = if (alertDot || focused) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PaneTitle(title: String, note: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(title, color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        if (note.isNotBlank()) {
            Text(
                note,
                color = Muted,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 12.dp, bottom = 2.dp),
            )
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String, valueColor: Color = Ink, mono: Boolean = false, divider: Boolean = true) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = Muted, fontSize = 15.sp, maxLines = 1)
            Spacer(Modifier.width(16.dp))
            Text(
                value,
                color = valueColor,
                fontSize = 15.sp,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(RowDivider))
    }
}

@Composable
private fun OptionRow(
    label: String,
    desc: String,
    chosen: Boolean,
    short: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Surface(
        onClick = onClick,
        modifier = modifier
            .tapToClick(onClick = onClick)
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .then(
                when {
                    focused -> Modifier.listRowFocus(true, shape, showDivider = false)
                    chosen -> Modifier.glass(shape, GlassStyle.Selected)
                    else -> Modifier.listRowFocus(false, shape, showDivider = true)
                },
            ),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = clearSurfaceColors(),
        border = clearSurfaceBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .99f),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = if (short) 9.dp else 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    label,
                    color = if (chosen || focused) Ink else Ink.copy(alpha = .90f),
                    fontSize = 16.sp,
                    fontWeight = if (chosen || focused) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                )
                if (desc.isNotBlank()) {
                    Text(
                        desc,
                        color = if (focused) Ink.copy(alpha = .78f) else Muted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (chosen) {
                Text(
                    "正在使用 ✓",
                    color = if (focused) Ink else Accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

/* ==================== 1. 曲库连接 ==================== */

@Composable
private fun ServerPane(link: TvLink, both: Boolean, short: Boolean, focus: FocusRequester, openConnection: () -> Unit) {
    val homeServer = when {
        !link.server.web -> link.server
        link.alternate != null && !link.alternate.web -> link.alternate
        else -> null
    }
    val awayServer = when {
        link.server.web -> link.server
        link.alternate != null && link.alternate.web -> link.alternate
        else -> null
    }
    PaneTitle(link.server.name, if (both) "双线路已就绪" else "已保存一条线路")
    Column(Modifier.fillMaxWidth()) {
        InfoRow(
            label = "当前线路",
            value = if (link.server.web) "在外连接" else "在家直连",
            valueColor = if (link.server.web) Accent else OnlineGreen,
        )
        InfoRow(
            label = "在家地址",
            value = homeServer?.address?.host ?: "未配置",
            mono = homeServer != null,
        )
        InfoRow(
            label = "在外地址",
            value = awayServer?.address?.host ?: "尚未添加",
            valueColor = if (awayServer != null) Ink else Muted,
            mono = awayServer != null,
        )
        InfoRow(
            label = "本线路音质",
            value = qualityName(link.activeKbps),
            divider = false,
        )
    }
    Spacer(Modifier.height(if (short) 2.dp else 6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        TvButton("打开连接设置", Modifier.focusRequester(focus), primary = true, onClick = openConnection)
    }
}

/* ==================== 2. 音效 ==================== */

private val EQ_FREQ_LABELS = listOf("60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz")

@Composable
private fun SoundPane(sound: String, short: Boolean, focus: FocusRequester, onChoose: (String) -> Unit) {
    var previewName by remember { mutableStateOf<String?>(null) }
    val activePreset = eqPreset(previewName ?: sound)
    val preamp = eqPreamp(activePreset)
    val note = buildString {
        append(if (previewName != null && previewName != sound) "预览：${activePreset.label}" else "当前：${activePreset.label}")
        if (activePreset.width > 1f) append(" · 宽声场 ×${activePreset.width}")
        if (preamp != 0f) append(" · ${"%.1f".format(preamp)} dB")
    }
    PaneTitle("音效", note)

    // 无框单线 EQ 曲线，移动焦点即时预览
    val animated = List(5) { idx ->
        animateFloatAsState(
            targetValue = activePreset.gains.getOrElse(idx) { 0f },
            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
            label = "eq band $idx",
        ).value
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(Modifier.fillMaxWidth().height(if (short) 88.dp else 108.dp)) {
            val w = size.width
            val h = size.height
            val padX = 14.dp.toPx()
            val padTop = 8.dp.toPx()
            val padBottom = 10.dp.toPx()
            val usableH = h - padTop - padBottom
            fun gainToY(db: Float): Float {
                val frac = ((db + 4f) / 11f).coerceIn(0f, 1f)
                return padTop + usableH * (1f - frac)
            }
            val zeroY = gainToY(0f)
            drawLine(
                color = Color.White.copy(alpha = .16f),
                start = Offset(padX, zeroY),
                end = Offset(w - padX, zeroY),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx())),
            )
            val pts = List(5) { i -> Offset(padX + (w - padX * 2) * (i / 4f), gainToY(animated[i])) }
            val line = Path().apply {
                moveTo(pts.first().x, pts.first().y)
                for (i in 0 until pts.lastIndex) {
                    val a = pts[i]
                    val b = pts[i + 1]
                    val midX = (a.x + b.x) / 2f
                    cubicTo(midX, a.y, midX, b.y, b.x, b.y)
                }
            }
            val fill = Path().apply {
                addPath(line)
                lineTo(pts.last().x, h - padBottom)
                lineTo(pts.first().x, h - padBottom)
                close()
            }
            drawPath(
                fill,
                Brush.verticalGradient(listOf(FishLow.copy(alpha = .24f), Color.Transparent), startY = padTop, endY = h - padBottom),
            )
            drawPath(
                line,
                Brush.horizontalGradient(listOf(FishLow, Teal, Accent)),
                style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            pts.forEachIndexed { i, p ->
                drawCircle((if (i >= 3) Accent else FishLow).copy(alpha = .28f), 6.5.dp.toPx(), p)
                drawCircle(Ink, 3.dp.toPx(), p)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            EQ_FREQ_LABELS.forEach { freq ->
                Text(freq, color = Muted.copy(alpha = .75f), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }

    // 4 列 × 2 行紧凑胶囊
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        EQ_PRESETS.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { preset ->
                    val chosen = preset.name == sound
                    EqPresetCapsule(
                        label = preset.label,
                        chosen = chosen,
                        height = if (short) 40.dp else 44.dp,
                        modifier = (if (chosen) Modifier.focusRequester(focus) else Modifier).weight(1f),
                        onFocused = { isFocused ->
                            if (isFocused) previewName = preset.name
                            else if (previewName == preset.name) previewName = null
                        },
                        onClick = { onChoose(preset.name) },
                    )
                }
            }
        }
    }
}

/* ==================== 3. 在家 / 在外音质 ==================== */

@Composable
private fun QualityPane(title: String, away: Boolean, chosen: Int, short: Boolean, focus: FocusRequester, onChoose: (Int) -> Unit) {
    PaneTitle(title, if (away) "在外网络 · 下一首生效" else "局域网 · 下一首生效")
    Column(verticalArrangement = Arrangement.spacedBy(if (short) 4.dp else 6.dp)) {
        QUALITIES.forEach { (kbps, name) ->
            val isChosen = kbps == chosen
            OptionRow(
                label = name,
                desc = qualityDesc(kbps),
                chosen = isChosen,
                short = short,
                modifier = if (isChosen) Modifier.focusRequester(focus) else Modifier,
                onClick = { onChoose(kbps) },
            )
        }
    }
}

/* ==================== 4. 屏保 ==================== */

@Composable
private fun ScreenPane(awake: Boolean, short: Boolean, focus: FocusRequester, onChoose: (Boolean) -> Unit) {
    PaneTitle("屏保", "暂停后始终按系统时间进入屏保")
    Column(verticalArrangement = Arrangement.spacedBy(if (short) 6.dp else 8.dp)) {
        OptionRow(
            label = "播放时不进屏保",
            desc = "听歌期间保持封面、光影与歌词常亮展示",
            chosen = awake,
            short = short,
            modifier = if (awake) Modifier.focusRequester(focus) else Modifier,
            onClick = { onChoose(true) },
        )
        OptionRow(
            label = "按系统设置",
            desc = "交给电视系统自动决定何时进入屏保或息屏",
            chosen = !awake,
            short = short,
            modifier = if (!awake) Modifier.focusRequester(focus) else Modifier,
            onClick = { onChoose(false) },
        )
    }
}

/* ==================== 5. 应用更新 ==================== */

@Composable
private fun UpdatePane(nas: NasConnection, version: String, short: Boolean, focus: FocusRequester) {
    val context = LocalContext.current
    val step by TvUpdate.step.collectAsState()
    val targetVersion = when (val s = step) {
        is TvUpdate.Step.Available -> s.version
        is TvUpdate.Step.Preparing -> s.version
        is TvUpdate.Step.Downloading -> s.version
        is TvUpdate.Step.Installing -> s.version
        is TvUpdate.Step.Permission -> s.version
        is TvUpdate.Step.Failed -> s.version
        else -> ""
    }
    val inProgress = step is TvUpdate.Step.Idle || step is TvUpdate.Step.Checking ||
        step is TvUpdate.Step.Preparing || step is TvUpdate.Step.Downloading || step is TvUpdate.Step.Installing
    val statusLine = when (val s = step) {
        TvUpdate.Step.Idle, TvUpdate.Step.Checking -> "正在向家庭服务器查询最新版本…"
        is TvUpdate.Step.Current -> if (s.version == version) "当前已是最新版本，无需更新" else "当前已是最新版本（服务器 ${s.version}）"
        is TvUpdate.Step.Available -> "发现新版本 ${s.version}${if (s.size > 0) "（约 ${s.size / 1_048_576 + 1} MB）" else ""}，按确认开始升级"
        is TvUpdate.Step.Preparing -> "服务器正在拉取 ${s.version.ifBlank { "新版" }} 并校验签名${formatUpdatePct(s.done, s.total)}"
        is TvUpdate.Step.Downloading -> "正在下载 ${s.version} 到这台电视${formatUpdatePct(s.done, s.total)}"
        is TvUpdate.Step.Installing -> "安装包已校验完成，请在系统弹窗确认安装"
        is TvUpdate.Step.Permission -> "请先在电视系统里允许 TrackFerry 安装应用，授权后会自动继续"
        is TvUpdate.Step.Failed -> s.message
    }
    val fraction: Float? = when (val s = step) {
        is TvUpdate.Step.Preparing -> s.total.takeIf { it > 0 }?.let { s.done.toFloat() / it }
        is TvUpdate.Step.Downloading -> s.total.takeIf { it > 0 }?.let { s.done.toFloat() / it }
        is TvUpdate.Step.Installing -> 1f
        else -> null
    }
    val pulsing = when (val s = step) {
        TvUpdate.Step.Idle, TvUpdate.Step.Checking -> true
        is TvUpdate.Step.Preparing -> s.total <= 0
        is TvUpdate.Step.Downloading -> s.total <= 0
        else -> false
    }

    PaneTitle("应用更新", "Ed25519 签名校验 · ${TvUpdate.abi}")
    Column(Modifier.fillMaxWidth()) {
        InfoRow("当前版本", "v$version", mono = true)
        InfoRow(
            "最新版本",
            when {
                targetVersion.isNotBlank() -> "v$targetVersion"
                step is TvUpdate.Step.Current -> "v$version"
                step is TvUpdate.Step.Failed -> "未查到"
                else -> "检查中"
            },
            valueColor = if (targetVersion.isNotBlank() && targetVersion != version) Accent else Ink,
            mono = targetVersion.isNotBlank() || step is TvUpdate.Step.Current,
            divider = false,
        )
    }

    Text(
        statusLine,
        color = if (step is TvUpdate.Step.Failed) Accent else Ink.copy(alpha = .88f),
        fontSize = 14.5.sp,
        lineHeight = 21.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )

    // 单根细进度线
    ThinProgressLine(fraction = fraction, pulsing = pulsing)

    val actionLabel = when (val s = step) {
        is TvUpdate.Step.Available -> "立即更新到 ${s.version}"
        is TvUpdate.Step.Permission -> "去允许安装应用"
        is TvUpdate.Step.Failed -> "重新尝试"
        is TvUpdate.Step.Current -> "再检查一次"
        TvUpdate.Step.Idle, TvUpdate.Step.Checking -> "正在检查新版本…"
        is TvUpdate.Step.Preparing -> "服务器准备中${formatUpdatePct(s.done, s.total)}…"
        is TvUpdate.Step.Downloading -> "正在下载${formatUpdatePct(s.done, s.total)}…"
        is TvUpdate.Step.Installing -> "等待系统安装确认…"
    }
    val isPrimary = step is TvUpdate.Step.Available || step is TvUpdate.Step.Permission || step is TvUpdate.Step.Failed

    Spacer(Modifier.height(if (short) 2.dp else 4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        // 常驻焦点锚点，更新进行中也不销毁或置灰，防止焦点弹回顶部
        TvButton(
            label = actionLabel,
            modifier = Modifier.focusRequester(focus),
            primary = isPrimary,
        ) {
            if (inProgress) return@TvButton
            when (val s = step) {
                is TvUpdate.Step.Available -> TvUpdate.launch { TvUpdate.install(context, nas) }
                is TvUpdate.Step.Permission -> if (!TvUpdate.askPermission(context)) {
                    Toast.makeText(context, "请在系统设置的“安装未知应用”里允许 TrackFerry", Toast.LENGTH_LONG).show()
                }
                is TvUpdate.Step.Failed -> TvUpdate.launch {
                    if (s.version.isNotEmpty()) TvUpdate.install(context, nas) else TvUpdate.check(context, nas)
                }
                is TvUpdate.Step.Current -> TvUpdate.launch { TvUpdate.check(context, nas) }
                else -> Unit
            }
        }
        if (inProgress) {
            Text("更新会在后台继续，按左键可先逛别的设置", color = Muted, fontSize = 12.5.sp, maxLines = 1)
        }
    }
}

private fun formatUpdatePct(done: Long, total: Long): String =
    if (total > 0) " ${(done * 100 / total).coerceIn(0, 100)}%" else ""

@Composable
private fun ThinProgressLine(fraction: Float?, pulsing: Boolean) {
    val t = rememberClock(pulsing)
    val calm by Motion.calm.collectAsState()
    Canvas(Modifier.fillMaxWidth().height(4.dp)) {
        val h = size.height
        val r = CornerRadius(h / 2f)
        drawRoundRect(Color.White.copy(alpha = .14f), Offset.Zero, Size(size.width, h), r)
        when {
            fraction != null -> {
                val f = fraction.coerceIn(0f, 1f)
                if (f > 0f) {
                    drawRoundRect(
                        Brush.horizontalGradient(listOf(FishLow, Accent)),
                        Offset.Zero,
                        Size(size.width * f, h),
                        r,
                    )
                }
            }
            pulsing -> {
                val segW = size.width * .32f
                val phase = if (calm) .35f else ((t.floatValue * .55f) % 1f)
                val sx = phase * (size.width + segW) - segW
                val left = sx.coerceAtLeast(0f)
                val right = (sx + segW).coerceAtMost(size.width)
                if (right > left) {
                    drawRoundRect(
                        Brush.horizontalGradient(listOf(Color.Transparent, FishLow, Accent, Color.Transparent), startX = sx, endX = sx + segW),
                        Offset(left, 0f),
                        Size(right - left, h),
                        r,
                    )
                }
            }
        }
    }
}

/* ==================== 6. 关于 ==================== */

@Composable
private fun AboutPane(serverName: String, version: String, short: Boolean) {
    PaneTitle("关于", "TrackFerry TV")
    // 关于页没有可聚焦控件，短屏上必须在首屏内完整显示信息。
    if (!short) Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(R.drawable.fish_mark), contentDescription = null, modifier = Modifier.size(52.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("TrackFerry", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text("把家里的音乐，送到每一处", color = Muted, fontSize = 13.5.sp)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        InfoRow("应用版本", "v$version (${TvUpdate.abi})", mono = true)
        InfoRow("已连服务器", serverName)
        if (short) Text("github.com/madrays/trackferry", color = Teal, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
        else InfoRow("项目地址", "github.com/madrays/trackferry", valueColor = Teal, mono = true, divider = false)
    }
}

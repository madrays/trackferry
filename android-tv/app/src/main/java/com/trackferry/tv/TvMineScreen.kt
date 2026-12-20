package com.trackferry.tv

import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.graphics.graphicsLayer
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
internal fun StagePanel(modifier: Modifier = Modifier, padding: Dp = 14.dp, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(19.dp)
    Box(modifier.clip(shape).background(Brush.verticalGradient(listOf(Color(0x29E3F5FA), Color(0x25233642), Color(0x45283949))))
        .border(1.dp, Brush.verticalGradient(listOf(Color(0x60BDEDF4), Color(0x247CACC3), Color(0x37DDA18D))), shape)
        .padding(padding), content = content)
}

private enum class Item { Server, Favorites, Sound, HomeQuality, AwayQuality, Screen, Update, About }

private val CabinSurfaceTop = Color(0xCC132029)
private val CabinSurfaceBottom = Color(0xDC0B141B)
private val CabinRim = Brush.verticalGradient(listOf(Color.White.copy(alpha = .16f), Color.White.copy(alpha = .04f)))
private val CabinInnerBg = Color(0xFF15232D).copy(alpha = .72f)
private val CabinFocusBg = Color(0xFF203442)
private val CabinActiveBg = Color(0xFF162834).copy(alpha = .85f)
private val RoseTint = Color(0xFFF39AA8)
private val OnlineGreen = Color(0xFF6FE0B8)

/**
 * 设置页：左侧为带品牌铭牌的精工导航坞，右侧为每项专属的沉浸控制台。
 * 遥控器按右直达当前生效项或主按钮，按左平滑回到导航列表。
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
    val context = LocalContext.current
    val favorites = shelf?.collections?.firstOrNull { it.source == "favorites" }
    val link = nas.link
    val version = remember(context) { TvUpdate.installed(context) }
    val sound by SoundSettings.preset.collectAsState()
    val awake by ScreenSettings.awake.collectAsState()
    val step by TvUpdate.step.collectAsState()
    var shown by remember { mutableStateOf(Item.Server) }
    val railRequesters = remember { Item.entries.associateWith { FocusRequester() } }
    val current = remember { FocusRequester() }

    LaunchedEffect(Unit) { withFrameNanos {}; runCatching { railRequesters.getValue(shown).requestFocus() } }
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

    val both = link.hasBothRoutes
    val items = buildList {
        add(Item.Server)
        add(Item.Favorites)
        add(Item.Sound)
        add(Item.HomeQuality)
        if (both) add(Item.AwayQuality)
        add(Item.Screen)
        add(Item.Update)
        add(Item.About)
    }

    fun value(item: Item): String = when (item) {
        Item.Server -> if (link.server.web) "在外" else "在家直连"
        Item.Favorites -> favorites?.let { "${it.count} 首" } ?: if (busy) "读取中" else "—"
        Item.Sound -> eqPreset(sound).label
        Item.HomeQuality -> qualityName(if (both) link.homeKbps else link.activeKbps)
        Item.AwayQuality -> qualityName(link.awayKbps)
        Item.Screen -> if (awake) "播放常亮" else "跟随系统"
        Item.Update -> when (val s = step) {
            is TvUpdate.Step.Available -> "新版 ${s.version}"
            is TvUpdate.Step.Current -> "已是最新"
            is TvUpdate.Step.Failed -> "未检查成"
            TvUpdate.Step.Idle, TvUpdate.Step.Checking -> "检查中"
            else -> "更新中"
        }
        Item.About -> "v$version"
    }

    fun title(item: Item): String = when (item) {
        Item.Server -> link.server.name
        Item.Favorites -> "我喜欢的音乐"
        Item.Sound -> "音效"
        Item.HomeQuality -> if (both) "音质 · 在家" else "音质"
        Item.AwayQuality -> "音质 · 在外"
        Item.Screen -> "屏保"
        Item.Update -> "应用更新"
        Item.About -> "关于 TrackFerry"
    }

    fun glyph(item: Item): TvGlyph = when (item) {
        Item.Server -> TvGlyph.Home
        Item.Favorites -> TvGlyph.Favorite
        Item.Sound -> TvGlyph.Volume
        Item.HomeQuality, Item.AwayQuality -> TvGlyph.Discover
        Item.Screen -> TvGlyph.Screen
        Item.Update -> TvGlyph.Download
        Item.About -> TvGlyph.About
    }

    val group = mapOf(Item.Server to "曲库与收藏", Item.Sound to "听感与显示", Item.Update to "本机与品牌")
    val hasUpdate = step is TvUpdate.Step.Available

    val cabinGlow by animateColorAsState(
        targetValue = when (shown) {
            Item.Favorites -> RoseTint
            Item.Sound -> Accent
            Item.Screen -> Color(0xFFC8E0F0)
            Item.Update -> if (hasUpdate) Accent else FishLow
            Item.About -> FishLow
            else -> Teal
        },
        animationSpec = tween(420),
        label = "cabin glow",
    )

    val hasRightTarget = when (shown) {
        Item.Server, Item.Sound, Item.HomeQuality, Item.AwayQuality, Item.Screen, Item.Update -> true
        Item.Favorites -> favorites != null
        Item.About -> false
    }

    Row(
        Modifier.fillMaxSize().padding(horizontal = gutter, vertical = if (short) 4.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(if (short) 22.dp else 34.dp),
    ) {
        // 左栏：品牌铭牌头 + 精工设置导航坞
        Column(
            Modifier.weight(.84f).fillMaxHeight().focusGroup().verticalScroll(rememberScrollState()).padding(bottom = 28.dp),
        ) {
            BrandRailHeader(
                serverName = link.server.name,
                web = link.server.web,
                short = short,
            )
            Spacer(Modifier.height(if (short) 8.dp else 14.dp))
            items.forEach { item ->
                group[item]?.let { label ->
                    RailGroupLabel(label, topPadding = if (item == Item.Server) 0.dp else if (short) 10.dp else 14.dp)
                }
                SettingNavRow(
                    title = title(item),
                    value = value(item),
                    glyph = glyph(item),
                    shown = shown == item,
                    highlightDot = item == Item.Update && hasUpdate,
                    short = short,
                    modifier = Modifier.focusRequester(railRequesters.getValue(item)),
                    onFocus = { shown = item },
                ) {
                    when (item) {
                        Item.Server -> settings()
                        Item.Favorites -> favorites?.let(open)
                        else -> if (hasRightTarget) runCatching { current.requestFocus() }
                    }
                }
                Spacer(Modifier.height(if (short) 4.dp else 5.dp))
            }
        }

        // 右栏：专属品牌控制台主舱
        CabinStage(
            glow = cabinGlow,
            short = short,
            modifier = Modifier
                .weight(1.16f)
                .fillMaxHeight()
                .padding(bottom = if (short) 10.dp else 18.dp)
                .focusProperties {
                    enter = { if (hasRightTarget) current else FocusRequester.Default }
                    exit = { dir ->
                        if (dir == FocusDirection.Left) railRequesters[shown] ?: FocusRequester.Default
                        else FocusRequester.Default
                    }
                }
                .focusGroup(),
        ) {
            Crossfade(
                targetState = shown,
                animationSpec = tween(220),
                label = "settings cabin",
                modifier = Modifier.fillMaxSize(),
            ) { active ->
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(if (short) 12.dp else 16.dp),
                ) {
                    when (active) {
                        Item.Server -> ServerCabin(link, both, short, current, settings)
                        Item.Favorites -> FavoritesCabin(favorites, busy, short, current, open)
                        Item.Sound -> SoundCabin(sound, short, current) { SoundSettings.choose(context, it) }
                        Item.HomeQuality, Item.AwayQuality -> {
                            val away = active == Item.AwayQuality || (!both && link.server.web)
                            val chosen = if (away) link.awayKbps else link.homeKbps
                            QualityCabin(title(active), away, chosen, short, current) { kbps ->
                                chooseQuality(context, nas, away, kbps)
                            }
                        }
                        Item.Screen -> ScreenCabin(awake, short, current) { ScreenSettings.choose(context, it) }
                        Item.Update -> UpdateCabin(nas, version, short, current)
                        Item.About -> AboutCabin(version, short)
                    }
                }
            }
        }
    }
}

private val QUALITIES = listOf(0 to "原文件", 320 to "320k", 192 to "192k", 128 to "128k")
private fun qualityName(kbps: Int) = QUALITIES.firstOrNull { it.first == kbps }?.second ?: "${kbps}k"

private fun qualityDetail(kbps: Int): Pair<String, Int> = when (kbps) {
    0 -> "保留无损与母带细节，局域网推荐" to 4
    320 -> "高品 MP3，音质饱满兼顾带宽" to 3
    192 -> "标准清晰，普通网络稳定流畅" to 2
    else -> "轻量省流，弱网环境优先不卡顿" to 1
}

private fun chooseQuality(context: android.content.Context, nas: NasConnection, away: Boolean, kbps: Int) {
    val now = NasPlayback.connection?.takeIf { it.link.token == nas.link.token } ?: return
    val next = NasConnection(if (away) now.link.copy(awayKbps = kbps) else now.link.copy(homeKbps = kbps))
    if (next.link == now.link) return
    NasPlayback.connection = next
    NasPlayback.relocated.value = next
    CoroutineScope(Dispatchers.IO).launch { runCatching { TvCredentials(context).save(next.link) } }
}

/* ==================== 左侧导航坞 ==================== */

@Composable
private fun BrandRailHeader(serverName: String, web: Boolean, short: Boolean) {
    val t = rememberClock(true)
    val calm by Motion.calm.collectAsState()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(if (short) 32.dp else 38.dp)
                    .clip(CircleShape)
                    .background(Brush.radialGradient(listOf(FishLow.copy(alpha = .24f), Color(0xFF12202A))))
                    .border(1.dp, Color.White.copy(alpha = .14f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painterResource(R.drawable.fish_mark),
                    contentDescription = null,
                    modifier = Modifier.size(if (short) 20.dp else 24.dp).graphicsLayer {
                        if (!calm) {
                            val s = t.floatValue
                            translationY = sin(s * 2f * PI.toFloat() / 4.2f) * 1.2.dp.toPx()
                            rotationZ = cos(s * 2f * PI.toFloat() / 4.2f) * 3.5f
                        }
                    },
                )
            }
            Column {
                Text(
                    "设置",
                    color = Ink,
                    fontFamily = FontFamily.SansSerif,
                    fontSize = if (short) 22.sp else 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-.4).sp,
                )
                if (!short) {
                    Text(serverName, color = Muted.copy(alpha = .75f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        StatusPill(
            text = if (web) "在外" else "在家直连",
            dotColor = if (web) Accent else OnlineGreen,
        )
    }
}

@Composable
private fun StatusPill(text: String, dotColor: Color, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(99.dp)
    Row(
        modifier
            .clip(shape)
            .background(Color.White.copy(alpha = .07f))
            .border(1.dp, Color.White.copy(alpha = .11f), shape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        Text(text, color = Ink.copy(alpha = .88f), fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun RailGroupLabel(label: String, topPadding: Dp) {
    Row(
        Modifier.fillMaxWidth().padding(start = 10.dp, end = 8.dp, top = topPadding, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, color = Muted.copy(alpha = .72f), fontSize = 11.5.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp)
        Box(Modifier.weight(1f).height(1.dp).background(Color.White.copy(alpha = .07f)))
    }
}

@Composable
private fun SettingNavRow(
    title: String,
    value: String,
    glyph: TvGlyph,
    shown: Boolean,
    highlightDot: Boolean,
    short: Boolean,
    modifier: Modifier,
    onFocus: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(13.dp)
    val borderBrush = when {
        focused -> Brush.verticalGradient(listOf(Accent.copy(alpha = .72f), FishLow.copy(alpha = .36f)))
        shown -> Brush.verticalGradient(listOf(FishLow.copy(alpha = .30f), Color.White.copy(alpha = .06f)))
        else -> null
    }
    Surface(
        onClick = onClick,
        modifier = modifier
            .tapToClick(onClick = onClick)
            .fillMaxWidth()
            .height(if (short) 48.dp else 54.dp)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocus()
            }
            .clip(shape)
            .then(if (borderBrush != null) Modifier.border(if (focused) 1.3.dp else 1.dp, borderBrush, shape) else Modifier)
            .sheen(focused),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (shown) CabinActiveBg else Color.White.copy(alpha = .03f),
            focusedContainerColor = CabinFocusBg,
            contentColor = Ink,
            focusedContentColor = Ink,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .99f),
    ) {
        Row(
            Modifier.fillMaxSize().padding(start = 8.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(if (focused || shown) 20.dp else 0.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (focused) Accent else FishLow.copy(alpha = .85f)),
            )
            Box(
                Modifier
                    .size(if (short) 28.dp else 32.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(
                        when {
                            focused -> Accent.copy(alpha = .20f)
                            shown -> FishLow.copy(alpha = .16f)
                            else -> Color.White.copy(alpha = .06f)
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                StageIcon(
                    glyph = glyph,
                    modifier = Modifier.size(if (short) 15.dp else 17.dp),
                    color = when {
                        focused -> Accent
                        shown -> Teal
                        else -> Muted
                    },
                )
            }
            FitText(
                title,
                Modifier.weight(1f),
                color = if (focused || shown) Ink else Ink.copy(alpha = .86f),
                fontSize = if (short) 16.sp else 17.5.sp,
                fontWeight = if (focused || shown) FontWeight.SemiBold else FontWeight.Medium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (highlightDot) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(Accent))
                }
                if (value.isNotBlank()) {
                    Text(
                        value,
                        color = when {
                            highlightDot -> Accent
                            focused -> Ink.copy(alpha = .90f)
                            shown -> Teal.copy(alpha = .90f)
                            else -> Muted.copy(alpha = .85f)
                        },
                        fontSize = if (short) 13.sp else 14.sp,
                        fontWeight = if (highlightDot || focused) FontWeight.Medium else FontWeight.Normal,
                        maxLines = 1,
                    )
                }
                if (shown && !focused) {
                    Text("›", color = Teal.copy(alpha = .7f), fontSize = 18.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

/* ==================== 右侧主控制台容器 ==================== */

@Composable
private fun CabinStage(glow: Color, short: Boolean, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier
            .clip(shape)
            .background(Brush.verticalGradient(listOf(CabinSurfaceTop, CabinSurfaceBottom)))
            .border(1.dp, CabinRim, shape),
    ) {
        // 品牌深海潮汐微光 + 极淡底部水波纹，克制有辨识度。
        Canvas(Modifier.fillMaxSize()) {
            drawRect(
                Brush.radialGradient(
                    colors = listOf(glow.copy(alpha = .16f), glow.copy(alpha = .04f), Color.Transparent),
                    center = Offset(size.width * .88f, size.height * .12f),
                    radius = size.width * .72f,
                ),
            )
            val baseY = size.height * .91f
            for (i in 0..2) {
                val y = baseY + i * 11.dp.toPx()
                val amp = (5f + i * 2f).dp.toPx()
                val wave = Path().apply {
                    moveTo(0f, y)
                    cubicTo(size.width * .32f, y - amp, size.width * .68f, y + amp, size.width, y - amp * .35f)
                }
                drawPath(wave, Color.White.copy(alpha = .035f - i * .008f), style = Stroke(1.dp.toPx()))
            }
        }
        Box(
            Modifier.fillMaxSize().padding(horizontal = if (short) 20.dp else 28.dp, vertical = if (short) 16.dp else 24.dp),
            content = content,
        )
    }
}

@Composable
private fun CabinHeader(eyebrow: String, title: String, subtitle: String, badge: (@Composable () -> Unit)? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(eyebrow, color = Teal.copy(alpha = .82f), fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.2.sp)
            badge?.invoke()
        }
        Text(title, color = Ink, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.4).sp)
        if (subtitle.isNotBlank()) {
            Text(subtitle, color = Muted, fontSize = 14.5.sp, lineHeight = 20.sp)
        }
    }
}

/* ==================== 1. 曲库连接航路卡 ==================== */

@Composable
private fun ServerCabin(link: TvLink, both: Boolean, short: Boolean, focus: FocusRequester, settings: () -> Unit) {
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
    CabinHeader(
        eyebrow = "曲库连接",
        title = link.server.name,
        subtitle = if (both) "在家与在外双线路均已就绪，离开局域网后会自动切至在外地址。" else "当前已保存一条连接线路；补充在外地址后，出门也能随身续听。",
        badge = { StatusPill(if (link.server.web) "在外连接" else "在家直连", if (link.server.web) Accent else OnlineGreen) },
    )

    // TrackFerry 专属「小鱼航路图」
    FerryRouteBanner(
        host = link.server.address.host,
        web = link.server.web,
        short = short,
    )

    // 双轨线路卡
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RouteMetricCard(
            label = "在家直连",
            host = homeServer?.address?.host ?: "未配置",
            quality = if (homeServer != null) qualityName(link.homeKbps) else "—",
            active = !link.server.web,
            accent = OnlineGreen,
            modifier = Modifier.weight(1f),
        )
        RouteMetricCard(
            label = "在外线路",
            host = awayServer?.address?.host ?: "尚未添加",
            quality = if (awayServer != null) qualityName(link.awayKbps) else "可在连接设置添加",
            active = link.server.web,
            accent = Accent,
            modifier = Modifier.weight(1f),
        )
    }

    Spacer(Modifier.height(2.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        TvButton("打开连接设置", Modifier.focusRequester(focus), primary = true, onClick = settings)
    }
}

@Composable
private fun FerryRouteBanner(host: String, web: Boolean, short: Boolean) {
    val t = rememberClock(true)
    val calm by Motion.calm.collectAsState()
    val shape = RoundedCornerShape(16.dp)
    val accent = if (web) Accent else Teal
    Box(
        Modifier
            .fillMaxWidth()
            .height(if (short) 86.dp else 104.dp)
            .clip(shape)
            .background(Color(0xFF0E1A22).copy(alpha = .78f))
            .border(1.dp, Color.White.copy(alpha = .09f), shape)
            .padding(horizontal = 20.dp),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cy = size.height * .46f
            val leftX = size.width * .18f
            val rightX = size.width * .82f
            drawLine(
                brush = Brush.horizontalGradient(listOf(FishLow.copy(alpha = .45f), accent.copy(alpha = .85f), FishHigh.copy(alpha = .45f)), leftX, rightX),
                start = Offset(leftX, cy),
                end = Offset(rightX, cy),
                strokeWidth = 2.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()), if (calm) 0f else -(t.floatValue * 24.dp.toPx()) % 14.dp.toPx()),
            )
            // 两侧微光节点
            drawCircle(FishLow.copy(alpha = .20f), 16.dp.toPx(), Offset(leftX, cy))
            drawCircle(FishLow, 4.5.dp.toPx(), Offset(leftX, cy))
            drawCircle(accent.copy(alpha = .22f), 16.dp.toPx(), Offset(rightX, cy))
            drawCircle(accent, 4.5.dp.toPx(), Offset(rightX, cy))
        }
        // 中央游动小鱼徽章
        Image(
            painterResource(R.drawable.fish_mark),
            contentDescription = null,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 12.dp)
                .size(if (short) 30.dp else 36.dp)
                .graphicsLayer {
                    if (!calm) {
                        val s = t.floatValue
                        translationY = sin(s * 2f * PI.toFloat() / 3.4f) * 2.2.dp.toPx()
                        translationX = sin(s * 2f * PI.toFloat() / 6.8f) * 3.dp.toPx()
                        rotationZ = cos(s * 2f * PI.toFloat() / 3.4f) * 4.5f
                    }
                },
        )
        // 底部两端标签
        Row(
            Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(bottom = if (short) 8.dp else 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(host, color = Ink.copy(alpha = .86f), fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("客厅电视", color = accent.copy(alpha = .92f), fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun RouteMetricCard(
    label: String,
    host: String,
    quality: String,
    active: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier
            .clip(shape)
            .background(if (active) accent.copy(alpha = .09f) else Color.White.copy(alpha = .035f))
            .border(1.dp, if (active) accent.copy(alpha = .36f) else Color.White.copy(alpha = .08f), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = if (active) Ink else Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            if (active) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(accent))
                    Text("生效中", color = accent, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
        Text(host, color = Ink.copy(alpha = if (active) .94f else .70f), fontSize = 14.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("音质 $quality", color = Muted.copy(alpha = .85f), fontSize = 12.5.sp, maxLines = 1)
    }
}

/* ==================== 2. 我喜欢的音乐 ==================== */

@Composable
private fun FavoritesCabin(favorites: Collection?, busy: Boolean, short: Boolean, focus: FocusRequester, open: (Collection) -> Unit) {
    CabinHeader(
        eyebrow = "我的收藏",
        title = "我喜欢的音乐",
        subtitle = "点亮的每一首心动曲目都会同步汇集于此，随时在客厅大屏一键畅听。",
    )
    val shape = RoundedCornerShape(18.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(if (short) 136.dp else 168.dp)
            .clip(shape)
            .border(1.dp, Color.White.copy(alpha = .16f), shape),
    ) {
        FavoriteBackdrop(Modifier.matchParentSize())
        Row(
            Modifier.fillMaxSize().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            FavoriteHeart(Modifier.size(if (short) 64.dp else 80.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = when {
                        favorites != null -> "${favorites.count}"
                        busy -> "…"
                        else -> "0"
                    },
                    color = Ink,
                    fontSize = if (short) 36.sp else 44.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-1).sp,
                )
                Text(
                    text = when {
                        favorites != null -> "首已收藏曲目"
                        busy -> "正在读取收藏列表"
                        else -> "还没有收藏曲目"
                    },
                    color = Ink.copy(alpha = .86f),
                    fontSize = 15.sp,
                )
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        TvButton(
            label = if (favorites != null) "进入我喜欢的音乐" else "暂无收藏",
            modifier = Modifier.focusRequester(focus),
            enabled = favorites != null,
            primary = true,
        ) { favorites?.let(open) }
    }
}

/* ==================== 3. 声学 EQ 控制台 ==================== */

@Composable
private fun SoundCabin(sound: String, short: Boolean, focus: FocusRequester, onChoose: (String) -> Unit) {
    var previewName by remember { mutableStateOf<String?>(null) }
    val activePreset = eqPreset(previewName ?: sound)

    CabinHeader(
        eyebrow = "声学调校",
        title = "音效",
        subtitle = "五段参量均衡器实时作用于这台电视；移动焦点即可预览曲线，按确认立即生效。",
        badge = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (activePreset.width > 1f) {
                    StatusPill("宽声场 ×${activePreset.width}", Accent)
                }
                StatusPill(eqPreset(sound).label, Teal)
            }
        },
    )

    // 实时 5 段 EQ 频响曲线画布
    EqCurveStage(preset = activePreset, isPreview = previewName != null && previewName != sound, short = short)

    // 2 列 × 4 行精致声学预设网格
    Column(verticalArrangement = Arrangement.spacedBy(if (short) 7.dp else 9.dp)) {
        EQ_PRESETS.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                pair.forEach { preset ->
                    val chosen = preset.name == sound
                    EqPresetCard(
                        preset = preset,
                        chosen = chosen,
                        short = short,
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

private val EQ_FREQ_LABELS = listOf("60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz")

@Composable
private fun EqCurveStage(preset: EqPreset, isPreview: Boolean, short: Boolean) {
    val animated = List(5) { idx ->
        animateFloatAsState(
            targetValue = preset.gains.getOrElse(idx) { 0f },
            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
            label = "eq band $idx",
        ).value
    }
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xFF0E1A22).copy(alpha = .82f))
            .border(1.dp, Color.White.copy(alpha = .09f), shape)
            .padding(horizontal = 18.dp, vertical = if (short) 10.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(preset.label, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(if (isPreview) "预览中" else "当前生效", color = if (isPreview) Accent else Teal, fontSize = 12.sp)
            }
            val preamp = eqPreamp(preset)
            Text(
                if (preamp == 0f) "0 dB 直通" else "防削波 ${"%.1f".format(preamp)} dB",
                color = Muted.copy(alpha = .8f),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        Canvas(Modifier.fillMaxWidth().height(if (short) 64.dp else 82.dp)) {
            val w = size.width
            val h = size.height
            val padX = 14.dp.toPx()
            val padTop = 8.dp.toPx()
            val padBottom = 10.dp.toPx()
            val usableH = h - padTop - padBottom
            // 增益范围 -4 dB 到 +7 dB
            fun gainToY(db: Float): Float {
                val frac = ((db + 4f) / 11f).coerceIn(0f, 1f)
                return padTop + usableH * (1f - frac)
            }

            val zeroY = gainToY(0f)
            // 0 dB 基准虚线
            drawLine(
                color = Color.White.copy(alpha = .16f),
                start = Offset(padX, zeroY),
                end = Offset(w - padX, zeroY),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx())),
            )

            val pts = List(5) { i ->
                val x = padX + (w - padX * 2) * (i / 4f)
                Offset(x, gainToY(animated[i]))
            }

            // 垂直频点微柱
            pts.forEach { p ->
                drawLine(Color.White.copy(alpha = .08f), Offset(p.x, padTop), Offset(p.x, h - padBottom), 1.dp.toPx())
            }

            // 平滑三次贝塞尔声学曲线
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
                Brush.verticalGradient(
                    colors = listOf(FishLow.copy(alpha = .28f), Accent.copy(alpha = .08f), Color.Transparent),
                    startY = padTop,
                    endY = h - padBottom,
                ),
            )
            drawPath(
                line,
                Brush.horizontalGradient(listOf(FishLow, Teal, Accent)),
                style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            pts.forEachIndexed { i, p ->
                val dotColor = if (i >= 3) Accent else FishLow
                drawCircle(dotColor.copy(alpha = .28f), 7.dp.toPx(), p)
                drawCircle(Ink, 3.2.dp.toPx(), p)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            EQ_FREQ_LABELS.forEach { freq ->
                Text(freq, color = Muted.copy(alpha = .72f), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun EqPresetCard(
    preset: EqPreset,
    chosen: Boolean,
    short: Boolean,
    modifier: Modifier,
    onFocused: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(13.dp)
    val rim = when {
        focused -> Brush.verticalGradient(listOf(Accent.copy(alpha = .78f), FishLow.copy(alpha = .35f)))
        chosen -> Brush.verticalGradient(listOf(FishLow.copy(alpha = .50f), Teal.copy(alpha = .18f)))
        else -> Brush.verticalGradient(listOf(Color.White.copy(alpha = .09f), Color.White.copy(alpha = .03f)))
    }
    Surface(
        onClick = onClick,
        modifier = modifier
            .tapToClick(onClick = onClick)
            .height(if (short) 48.dp else 54.dp)
            .onFocusChanged {
                focused = it.isFocused
                onFocused(it.isFocused)
            }
            .clip(shape)
            .border(if (focused) 1.4.dp else 1.dp, rim, shape)
            .sheen(focused),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (chosen) FishLow.copy(alpha = .14f) else CabinInnerBg,
            focusedContainerColor = CabinFocusBg,
            contentColor = Ink,
            focusedContentColor = Ink,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .98f),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                preset.label,
                Modifier.weight(1f),
                color = if (chosen || focused) Ink else Ink.copy(alpha = .82f),
                fontSize = if (short) 15.5.sp else 17.sp,
                fontWeight = if (chosen || focused) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
            )
            // 迷你 5 柱频谱缩影
            Canvas(Modifier.size(width = 26.dp, height = 16.dp)) {
                val barW = 3.dp.toPx()
                val gap = (size.width - barW * 5) / 4f
                for (i in 0..4) {
                    val norm = ((preset.gains.getOrElse(i) { 0f } + 3f) / 9.5f).coerceIn(.18f, 1f)
                    val bh = size.height * norm
                    val color = when {
                        focused -> Accent
                        chosen -> Teal
                        else -> Muted.copy(alpha = .55f)
                    }
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(i * (barW + gap), size.height - bh),
                        size = Size(barW, bh),
                        cornerRadius = CornerRadius(barW / 2),
                    )
                }
            }
            if (chosen) {
                Tick(if (focused) Accent else Teal)
            }
        }
    }
}

/* ==================== 4. 音质传输规格台 ==================== */

@Composable
private fun QualityCabin(title: String, away: Boolean, chosen: Int, short: Boolean, focus: FocusRequester, onChoose: (Int) -> Unit) {
    CabinHeader(
        eyebrow = if (away) "在外网络传输" else "局域网传输",
        title = title,
        subtitle = "曲库里的歌曲按选定档位传输到这台电视，从下一首开始生效。",
        badge = { StatusPill(qualityName(chosen), if (chosen == 0) OnlineGreen else Teal) },
    )
    Column(verticalArrangement = Arrangement.spacedBy(if (short) 8.dp else 10.dp)) {
        QUALITIES.forEach { (kbps, name) ->
            val (desc, bars) = qualityDetail(kbps)
            val isChosen = kbps == chosen
            RichOptionCard(
                label = name,
                desc = desc,
                chosen = isChosen,
                short = short,
                modifier = if (isChosen) Modifier.focusRequester(focus) else Modifier,
                trailing = { focused -> QualityBars(level = bars, active = isChosen, focused = focused) },
                onClick = { onChoose(kbps) },
            )
        }
    }
}

@Composable
private fun QualityBars(level: Int, active: Boolean, focused: Boolean) {
    Canvas(Modifier.size(width = 24.dp, height = 16.dp)) {
        val barW = 3.6.dp.toPx()
        val gap = (size.width - barW * 4) / 3f
        for (i in 0..3) {
            val h = size.height * (.34f + i * .22f)
            val lit = i < level
            val color = when {
                !lit -> Color.White.copy(alpha = .14f)
                focused -> Accent
                active -> if (level == 4) OnlineGreen else Teal
                else -> Muted.copy(alpha = .75f)
            }
            drawRoundRect(
                color = color,
                topLeft = Offset(i * (barW + gap), size.height - h),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2),
            )
        }
    }
}

/* ==================== 5. 屏保客厅意境卡 ==================== */

@Composable
private fun ScreenCabin(awake: Boolean, short: Boolean, focus: FocusRequester, onChoose: (Boolean) -> Unit) {
    CabinHeader(
        eyebrow = "大屏显示",
        title = "屏保",
        subtitle = "暂停播放后，始终会按电视系统设定的时间进入屏保。",
        badge = { StatusPill(if (awake) "播放常亮" else "跟随系统", if (awake) Teal else Muted) },
    )
    ScreenPreviewStage(awake = awake, short = short)
    Column(verticalArrangement = Arrangement.spacedBy(if (short) 8.dp else 10.dp)) {
        RichOptionCard(
            label = "播放时不进屏保",
            desc = "听歌期间保持封面、光影与歌词常亮展示",
            chosen = awake,
            short = short,
            modifier = if (awake) Modifier.focusRequester(focus) else Modifier,
            onClick = { onChoose(true) },
        )
        RichOptionCard(
            label = "按系统设置",
            desc = "交给电视系统自动决定何时进入屏保或息屏",
            chosen = !awake,
            short = short,
            modifier = if (!awake) Modifier.focusRequester(focus) else Modifier,
            onClick = { onChoose(false) },
        )
    }
}

@Composable
private fun ScreenPreviewStage(awake: Boolean, short: Boolean) {
    val lit by animateFloatAsState(if (awake) 1f else 0f, tween(380), label = "screen preview")
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xFF0E1A22).copy(alpha = .82f))
            .border(1.dp, Color.White.copy(alpha = .09f), shape)
            .padding(horizontal = 18.dp, vertical = if (short) 10.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // 电视画框意境缩影
        Canvas(Modifier.size(width = if (short) 104.dp else 124.dp, height = if (short) 64.dp else 76.dp)) {
            val frameH = size.height * .82f
            val r = 8.dp.toPx()
            drawRoundRect(
                brush = Brush.verticalGradient(
                    listOf(
                        Color(0xFF1A3240).copy(alpha = .35f + .65f * lit),
                        Color(0xFF0A1218),
                    ),
                ),
                topLeft = Offset.Zero,
                size = Size(size.width, frameH),
                cornerRadius = CornerRadius(r),
            )
            drawRoundRect(
                color = if (lit > .5f) Teal.copy(alpha = .45f) else Color.White.copy(alpha = .18f),
                topLeft = Offset.Zero,
                size = Size(size.width, frameH),
                cornerRadius = CornerRadius(r),
                style = Stroke(1.3.dp.toPx()),
            )
            // 支架
            val standY = frameH + 5.dp.toPx()
            drawLine(Color.White.copy(alpha = .24f), Offset(size.width * .34f, standY), Offset(size.width * .66f, standY), 2.dp.toPx(), StrokeCap.Round)

            if (lit > .05f) {
                // 常亮意境：柔和唱片光盘 + 歌词韵律线
                drawCircle(FishLow.copy(alpha = .30f * lit), 14.dp.toPx(), Offset(size.width * .28f, frameH * .5f))
                drawCircle(Accent.copy(alpha = .85f * lit), 5.dp.toPx(), Offset(size.width * .28f, frameH * .5f))
                for (i in 0..2) {
                    val ly = frameH * (.32f + i * .18f)
                    val lw = size.width * (if (i == 1) .36f else .26f)
                    drawLine(
                        Ink.copy(alpha = (.45f + if (i == 1) .4f else 0f) * lit),
                        Offset(size.width * .50f, ly),
                        Offset(size.width * .50f + lw, ly),
                        2.2.dp.toPx(),
                        StrokeCap.Round,
                    )
                }
            }
            if (1f - lit > .05f) {
                // 休眠意境：静谧月牙与微星
                val alpha = 1f - lit
                val moonCenter = Offset(size.width * .5f, frameH * .48f)
                drawCircle(Accent.copy(alpha = .75f * alpha), 10.dp.toPx(), moonCenter)
                drawCircle(Color(0xFF0E1A22).copy(alpha = alpha), 8.5.dp.toPx(), Offset(moonCenter.x + 4.dp.toPx(), moonCenter.y - 2.dp.toPx()))
                drawCircle(Ink.copy(alpha = .45f * alpha), 1.4.dp.toPx(), Offset(size.width * .26f, frameH * .30f))
                drawCircle(Ink.copy(alpha = .35f * alpha), 1.2.dp.toPx(), Offset(size.width * .74f, frameH * .64f))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                if (awake) "沉浸常亮模式" else "系统自动屏保",
                color = Ink,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                if (awake) "歌曲播放时维持屏幕常亮，客厅随时可见歌词与封面光影。" else "电视将按系统屏保时间自动息屏或进入屏保，适合熄屏听歌。",
                color = Muted,
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
            )
        }
    }
}

/* ==================== 6. 小鱼渡河升级舱 ==================== */

@Composable
private fun UpdateCabin(nas: NasConnection, version: String, short: Boolean, focus: FocusRequester) {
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

    CabinHeader(
        eyebrow = "版本与安全",
        title = "应用更新",
        subtitle = "安装包经由家庭服务器校验签名后才交付安装，确保来源可信。",
        badge = { StatusPill("Ed25519 签名校验", Teal) },
    )

    // 当前版本铭牌卡
    val cardShape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Color(0xFF0E1A22).copy(alpha = .82f))
            .border(1.dp, Color.White.copy(alpha = .09f), cardShape)
            .padding(horizontal = 18.dp, vertical = if (short) 11.dp else 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(if (short) 42.dp else 46.dp)
                .clip(CircleShape)
                .background(Brush.radialGradient(listOf(FishLow.copy(alpha = .24f), Color(0xFF13222C))))
                .border(1.dp, Color.White.copy(alpha = .14f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.fish_mark), contentDescription = null, modifier = Modifier.size(if (short) 24.dp else 28.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("TrackFerry TV", color = Muted, fontSize = 12.5.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("v$version", color = Ink, fontSize = if (short) 20.sp else 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.4).sp)
                if (targetVersion.isNotBlank() && targetVersion != version) {
                    Text("→", color = Muted.copy(alpha = .7f), fontSize = 16.sp)
                    Text("v$targetVersion", color = Accent, fontSize = if (short) 18.sp else 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.3).sp)
                }
            }
        }
        StatusPill(TvUpdate.abi, FishLow)
    }

    // 固定高度的渡河升级状态台，避免阶段切换撑高或塌陷导致焦点与视口跳动
    UpdateJourneyPanel(step = step, installedVersion = version, short = short)

    // 常驻焦点操作锚点：任何更新阶段都不从组合树销毁、也不设 enabled = false，杜绝按更新后焦点弹回顶部
    val action = resolveUpdateAction(step)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        UpdateActionPill(
            label = action.label,
            primary = action.primary,
            busy = inProgress,
            modifier = Modifier.focusRequester(focus),
        ) {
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
        Text(
            text = if (inProgress) "更新会在后台持续进行，按遥控器左键可先返回浏览其他设置。" else "按遥控器左键返回设置目录。",
            color = Muted.copy(alpha = .74f),
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class UpdateActionSpec(val label: String, val primary: Boolean)

private fun resolveUpdateAction(step: TvUpdate.Step): UpdateActionSpec = when (step) {
    is TvUpdate.Step.Available -> UpdateActionSpec("立即更新到 ${step.version}", primary = true)
    is TvUpdate.Step.Permission -> UpdateActionSpec("去允许安装应用", primary = true)
    is TvUpdate.Step.Failed -> UpdateActionSpec("重新尝试", primary = true)
    is TvUpdate.Step.Current -> UpdateActionSpec("再检查一次", primary = false)
    TvUpdate.Step.Idle, TvUpdate.Step.Checking -> UpdateActionSpec("正在检查新版本…", primary = false)
    is TvUpdate.Step.Preparing -> UpdateActionSpec("服务器准备中${formatUpdatePct(step.done, step.total)}…", primary = false)
    is TvUpdate.Step.Downloading -> UpdateActionSpec("正在下载${formatUpdatePct(step.done, step.total)}…", primary = false)
    is TvUpdate.Step.Installing -> UpdateActionSpec("等待系统安装确认…", primary = false)
}

private fun formatUpdatePct(done: Long, total: Long): String =
    if (total > 0) " ${(done * 100 / total).coerceIn(0, 100)}%" else ""

private fun formatUpdateBytes(done: Long, total: Long): String {
    if (total <= 0) return ""
    val mb = 1_048_576f
    return "${"%.1f".format(done / mb)} / ${"%.1f".format(total / mb)} MB"
}

@Composable
private fun UpdateJourneyPanel(step: TvUpdate.Step, installedVersion: String, short: Boolean) {
    val shape = RoundedCornerShape(16.dp)
    val stage = when (step) {
        is TvUpdate.Step.Preparing -> 0
        is TvUpdate.Step.Downloading -> 1
        is TvUpdate.Step.Permission, is TvUpdate.Step.Installing -> 2
        else -> -1
    }
    val line = when (val s = step) {
        TvUpdate.Step.Idle, TvUpdate.Step.Checking -> "正在向家庭服务器查询最新版本…"
        is TvUpdate.Step.Current -> if (s.version == installedVersion) "当前已是最新版本，无需更新" else "当前已是最新版本（服务器 ${s.version}）"
        is TvUpdate.Step.Available -> "发现新版本 ${s.version}${if (s.size > 0) "（约 ${s.size / 1_048_576 + 1} MB）" else ""}，按确认即可开始升级"
        is TvUpdate.Step.Preparing -> "服务器正在拉取 ${s.version.ifBlank { "新版" }} 并校验签名${formatUpdatePct(s.done, s.total)}"
        is TvUpdate.Step.Downloading -> "正在传输 ${s.version} 到这台电视${formatUpdatePct(s.done, s.total)}"
        is TvUpdate.Step.Installing -> "安装包已校验完成，请在系统弹窗中确认安装"
        is TvUpdate.Step.Permission -> "请先在电视系统里允许 TrackFerry 安装应用，授权后会自动继续"
        is TvUpdate.Step.Failed -> s.message
    }
    val metric = when (val s = step) {
        is TvUpdate.Step.Preparing -> formatUpdateBytes(s.done, s.total)
        is TvUpdate.Step.Downloading -> formatUpdateBytes(s.done, s.total)
        is TvUpdate.Step.Available -> if (s.size > 0) "约 ${s.size / 1_048_576 + 1} MB" else ""
        is TvUpdate.Step.Installing -> "100%"
        else -> ""
    }
    val fraction: Float? = when (val s = step) {
        is TvUpdate.Step.Preparing -> s.total.takeIf { it > 0 }?.let { s.done.toFloat() / it }
        is TvUpdate.Step.Downloading -> s.total.takeIf { it > 0 }?.let { s.done.toFloat() / it }
        is TvUpdate.Step.Installing -> 1f
        else -> null
    }
    val pulsing = step is TvUpdate.Step.Idle || step is TvUpdate.Step.Checking ||
        (step is TvUpdate.Step.Preparing && step.total <= 0) ||
        (step is TvUpdate.Step.Downloading && step.total <= 0)

    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xFF0E1A22).copy(alpha = .78f))
            .border(1.dp, Color.White.copy(alpha = .09f), shape)
            .padding(horizontal = 18.dp, vertical = if (short) 12.dp else 15.dp),
        verticalArrangement = Arrangement.spacedBy(if (short) 9.dp else 12.dp),
    ) {
        // 三阶段航程步进条
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val steps = listOf("1. 服务器校验", "2. 下载到电视", "3. 系统安装")
            steps.forEachIndexed { idx, name ->
                val done = stage > idx || step is TvUpdate.Step.Current
                val active = stage == idx
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    done -> OnlineGreen
                                    active -> Accent
                                    else -> Color.White.copy(alpha = .18f)
                                },
                            ),
                    )
                    Text(
                        name,
                        color = when {
                            active -> Ink
                            done -> Teal.copy(alpha = .92f)
                            else -> Muted.copy(alpha = .66f)
                        },
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
                if (idx < steps.lastIndex) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(1.dp)
                            .background(if (stage > idx) Teal.copy(alpha = .45f) else Color.White.copy(alpha = .09f)),
                    )
                }
            }
        }

        // 状态说明与实时读数
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                line,
                Modifier.weight(1f),
                color = if (step is TvUpdate.Step.Failed) Accent else Ink.copy(alpha = .92f),
                fontSize = if (short) 14.5.sp else 15.5.sp,
                lineHeight = 20.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (metric.isNotBlank()) {
                Spacer(Modifier.width(12.dp))
                Text(
                    metric,
                    color = Teal.copy(alpha = .90f),
                    fontSize = 12.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }

        // 固定高度进度轨区域：有进度显示小鱼渡河，无确切字节显示流动光波，其余状态保持静谧水线
        Box(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.Center) {
            when {
                fraction != null -> {
                    val shown = remember { mutableLongStateOf(0) }
                    shown.longValue = (fraction.coerceIn(0f, 1f) * 1000).toLong()
                    FishTrack(shown, 1000, Modifier.fillMaxWidth(), fish = 22.dp)
                }
                pulsing -> IndeterminateWaterTrack(Modifier.fillMaxWidth())
                else -> {
                    val tone = when (step) {
                        is TvUpdate.Step.Available -> Accent.copy(alpha = .35f)
                        is TvUpdate.Step.Current -> OnlineGreen.copy(alpha = .32f)
                        is TvUpdate.Step.Failed -> Accent.copy(alpha = .28f)
                        else -> Color.White.copy(alpha = .12f)
                    }
                    Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(tone))
                }
            }
        }
    }
}

@Composable
private fun IndeterminateWaterTrack(modifier: Modifier = Modifier) {
    val t = rememberClock(true)
    val calm by Motion.calm.collectAsState()
    Canvas(modifier.height(22.dp)) {
        val y = size.height / 2f
        val h = 3.dp.toPx()
        drawRoundRect(Color.White.copy(alpha = .14f), Offset(0f, y - h / 2f), Size(size.width, h), CornerRadius(h))
        val segW = size.width * .34f
        val travel = size.width + segW
        val phase = if (calm) .35f else ((t.floatValue * .55f) % 1f)
        val startX = phase * travel - segW
        drawRoundRect(
            brush = Brush.horizontalGradient(
                listOf(Color.Transparent, FishLow.copy(alpha = .85f), Accent.copy(alpha = .9f), Color.Transparent),
                startX = startX,
                endX = startX + segW,
            ),
            topLeft = Offset(startX.coerceAtLeast(0f), y - h / 2f),
            size = Size((startX + segW).coerceAtMost(size.width) - startX.coerceAtLeast(0f), h),
            cornerRadius = CornerRadius(h),
        )
    }
}

@Composable
private fun UpdateActionPill(
    label: String,
    primary: Boolean,
    busy: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val t = rememberClock(busy)
    val calm by Motion.calm.collectAsState()
    val shape = RoundedCornerShape(14.dp)
    val borderBrush = when {
        focused && busy -> Brush.verticalGradient(listOf(FishLow.copy(alpha = .82f), Teal.copy(alpha = .45f)))
        focused -> Brush.verticalGradient(listOf(Ink.copy(alpha = .90f), Accent.copy(alpha = .60f)))
        primary -> Brush.verticalGradient(listOf(Accent.copy(alpha = .65f), FishLow.copy(alpha = .28f)))
        else -> Brush.verticalGradient(listOf(Color.White.copy(alpha = .16f), Color.White.copy(alpha = .06f)))
    }
    val container = when {
        busy -> Color(0xFF142430)
        primary -> Ink
        else -> CabinInnerBg
    }
    val focusedContainer = when {
        busy -> Color(0xFF1A303F)
        else -> Accent
    }
    val content = when {
        busy -> Ink.copy(alpha = .90f)
        primary -> Backdrop
        else -> Ink
    }
    val focusedContent = if (busy) Ink else Backdrop

    Surface(
        onClick = onClick,
        modifier = modifier
            .tapToClick(onClick = onClick)
            .height(48.dp)
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .border(if (focused) 1.4.dp else 1.dp, borderBrush, shape),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = container,
            focusedContainerColor = focusedContainer,
            contentColor = content,
            focusedContentColor = focusedContent,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = if (busy) 1f else 1.03f, pressedScale = if (busy) 1f else .98f),
    ) {
        Row(
            Modifier.padding(horizontal = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (busy) {
                val pulse = if (calm) .85f else (.45f + .55f * ((sin(t.floatValue * 4.2f) + 1f) / 2f))
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(FishLow.copy(alpha = pulse)),
                )
            }
            Text(
                label,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

/* ==================== 7. TrackFerry 品牌荣誉展台 ==================== */

@Composable
private fun AboutCabin(version: String, short: Boolean) {
    val t = rememberClock(true)
    val calm by Motion.calm.collectAsState()
    val heroShape = RoundedCornerShape(18.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .height(if (short) 168.dp else 210.dp)
            .clip(heroShape)
            .background(Brush.verticalGradient(listOf(Color(0xFF152936), Color(0xFF0D171F))))
            .border(1.dp, Color.White.copy(alpha = .11f), heroShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cx = size.width * .5f
            val cy = size.height * .40f
            drawRect(Brush.radialGradient(listOf(FishLow.copy(alpha = .24f), Color.Transparent), Offset(cx - 32.dp.toPx(), cy), size.width * .45f))
            drawRect(Brush.radialGradient(listOf(Accent.copy(alpha = .16f), Color.Transparent), Offset(cx + 36.dp.toPx(), cy + 12.dp.toPx()), size.width * .38f))
            // 致敬开屏 Intro 的潮汐微弧
            for (i in 0..1) {
                val y = size.height * (.80f + i * .09f)
                val amp = (6f + i * 3f).dp.toPx()
                val p = Path().apply {
                    moveTo(0f, y)
                    cubicTo(size.width * .35f, y - amp, size.width * .65f, y + amp, size.width, y - amp * .3f)
                }
                drawPath(p, FishLow.copy(alpha = .11f - i * .04f), style = Stroke(1.dp.toPx()))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(if (short) 6.dp else 9.dp)) {
            Image(
                painterResource(R.drawable.fish_mark),
                contentDescription = null,
                modifier = Modifier.size(if (short) 52.dp else 66.dp).graphicsLayer {
                    if (!calm) {
                        val s = t.floatValue
                        translationY = sin(s * 2f * PI.toFloat() / 3.8f) * 2.4.dp.toPx()
                        rotationZ = cos(s * 2f * PI.toFloat() / 3.8f) * 4f
                    }
                },
            )
            Text("TrackFerry", color = Ink, fontSize = if (short) 24.sp else 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = .8.sp)
            Canvas(Modifier.width(if (short) 180.dp else 230.dp).height(1.5.dp)) {
                drawRect(
                    Brush.horizontalGradient(listOf(Color.Transparent, Teal.copy(alpha = .85f), Accent, Teal.copy(alpha = .85f), Color.Transparent)),
                )
            }
            Text("把家里的音乐，送到每一处", color = Ink.copy(alpha = .74f), fontSize = if (short) 13.sp else 14.sp, letterSpacing = 2.2.sp)
        }
    }

    // 3 格规格铭牌
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SpecTile("应用版本", "v$version", Modifier.weight(1f))
        SpecTile("运行架构", TvUpdate.abi, Modifier.weight(1f))
        SpecTile("开源许可", "MIT", Modifier.weight(1f))
    }

    // 署名与仓库地址
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("作者 madrays · 为客厅与家而做", color = Muted, fontSize = 13.5.sp)
        Text("github.com/madrays/trackferry", color = Teal, fontSize = 13.5.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun SpecTile(label: String, value: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(13.dp)
    Column(
        modifier
            .clip(shape)
            .background(Color.White.copy(alpha = .04f))
            .border(1.dp, Color.White.copy(alpha = .08f), shape)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(label, color = Muted.copy(alpha = .78f), fontSize = 12.sp)
        Text(value, color = Ink, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/* ==================== 通用精工选项卡 ==================== */

@Composable
private fun RichOptionCard(
    label: String,
    desc: String,
    chosen: Boolean,
    short: Boolean,
    modifier: Modifier = Modifier,
    trailing: (@Composable (focused: Boolean) -> Unit)? = null,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    val rim = when {
        focused -> Brush.verticalGradient(listOf(Accent.copy(alpha = .78f), FishLow.copy(alpha = .35f)))
        chosen -> Brush.verticalGradient(listOf(FishLow.copy(alpha = .48f), Teal.copy(alpha = .16f)))
        else -> Brush.verticalGradient(listOf(Color.White.copy(alpha = .09f), Color.White.copy(alpha = .03f)))
    }
    Surface(
        onClick = onClick,
        modifier = modifier
            .tapToClick(onClick = onClick)
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .border(if (focused) 1.4.dp else 1.dp, rim, shape)
            .sheen(focused),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (chosen) FishLow.copy(alpha = .13f) else CabinInnerBg,
            focusedContainerColor = CabinFocusBg,
            contentColor = Ink,
            focusedContentColor = Ink,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .99f),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (short) 10.dp else 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    label,
                    color = if (chosen || focused) Ink else Ink.copy(alpha = .86f),
                    fontSize = if (short) 16.sp else 17.5.sp,
                    fontWeight = if (chosen || focused) FontWeight.SemiBold else FontWeight.Medium,
                )
                if (desc.isNotBlank()) {
                    Text(
                        desc,
                        color = if (focused) Ink.copy(alpha = .76f) else Muted.copy(alpha = .82f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            trailing?.invoke(focused)
            if (chosen) {
                Tick(if (focused) Accent else Teal)
            }
        }
    }
}

/* ==================== 播放页共用音效浮层（保持原签名） ==================== */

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
                    row.forEach { p -> PresetChip(p.label, p.name == chosen, Modifier.weight(1f)) { SoundSettings.choose(context, p.name) } }
                }
            }
            if (!short) Text("小爱音箱自己解码播放，收不到这里的音效。", color = Muted, fontSize = 12.sp)
        }
    }
}

/** One preset: the one in use is lit teal with a dot, plain to see from the sofa; focus is the warm fill. */
@Composable
private fun PresetChip(label: String, chosen: Boolean, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(22.dp)
    Surface(
        onClick = onClick,
        modifier = modifier.tapToClick(onClick = onClick).height(44.dp).onFocusChanged { focused = it.isFocused }
            .then(if (chosen && !focused) Modifier.border(1.5.dp, FishLow, shape) else Modifier),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (chosen) FishLow.copy(alpha = .26f) else Glass,
            contentColor = if (chosen) Color(0xFFD9F3FA) else Ink,
            focusedContainerColor = Accent,
            focusedContentColor = Backdrop,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f, pressedScale = .98f),
    ) {
        Row(
            Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (chosen) Box(Modifier.size(7.dp).clip(CircleShape).background(if (focused) Backdrop else FishLow))
            Text(label, fontSize = 15.sp, fontWeight = if (chosen) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
        }
    }
}

package com.trackferry.tv

import android.os.SystemClock
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.tv.material3.Text
import kotlinx.coroutines.delay

/** 按钮多久没人动就淡出。 */
private const val REST_MS = 4_000L

@Composable
internal fun hasMv(track: Long): Boolean {
    val all by MvIndex.tracks.collectAsState()
    return track > 0 && track in all
}

/** 有 MV 的歌才有的小标，只看不按；没有就什么都不画。 */
@Composable
internal fun MvTag(track: Long) {
    if (!hasMv(track)) return
    val shape = RoundedCornerShape(5.dp)
    Text("MV", Modifier.border(1.dp, Ink.copy(alpha = .24f), shape).padding(horizontal = 5.dp, vertical = 1.dp).semantics { contentDescription = "有 MV" },
        color = Muted, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
}

/** 全屏看 MV。单独一层窗口：底下那页的焦点原样留着，关掉就回到原处。 */
@Composable
internal fun TvMvScreen(show: MvShow, nas: NasConnection?) {
    var picking by remember { mutableStateOf(false) }
    var buttons by remember { mutableStateOf(false) }
    val mode = mvMode(show.phase, show.seen, buttons, picking)
    val stage = remember { FocusRequester() }
    val firstButton = remember { FocusRequester() }
    val picked = remember { FocusRequester() }
    val swap = remember { FocusRequester() }
    var chose by remember { mutableStateOf(false) } // 刚从「换一个」回来，焦点还给它
    fun go(to: MvMode) {
        chose = picking && to == MvMode.Buttons
        picking = to == MvMode.Pick
        buttons = to == MvMode.Buttons
        if (to == MvMode.Stage) stage.take() // 按钮马上就没了，先把焦点接过来
    }
    // 正在挑另一个时停了下来：收起挑选，说原因，焦点落到那里的按钮上
    LaunchedEffect(show.phase) { if (show.out) picking = false }
    fun back() { mvBack(mode, show.seen)?.let(::go) ?: show.close() }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // 画面后面不要系统再压一层灰
        (LocalView.current.parent as? DialogWindowProvider)?.window?.let { window -> LaunchedEffect(window) { window.setDimAmount(0f) } }
        BackHandler { back() }
        val video = show.video as? ExoVideo
        val position = remember { mutableLongStateOf(0L) }
        var aim by remember(video) { mutableStateOf<Long?>(null) }
        val jump = remember { MvJump() }
        var touched by remember { mutableIntStateOf(0) }
        var awake by remember { mutableStateOf(true) }
        val rests = mvRests(show.on, show.seen, mode)
        LaunchedEffect(touched, rests) {
            awake = true
            if (!rests) return@LaunchedEffect
            delay(REST_MS)
            awake = false
            if (buttons) go(MvMode.Stage)
        }
        LaunchedEffect(video, awake, show.on) {
            while (video != null && awake) { position.longValue = aim ?: video.position; delay(250) }
        }
        fun land() { aim?.let { show.seek(it); position.longValue = it }; aim = null }
        // 按住时只动进度，松手才真的跳；有的遥控器不报松手，停一会儿也算
        LaunchedEffect(aim) { if (aim != null) { delay(700); land() } }
        // 说原因时「放不了」和「断了」的主按钮不是同一个，换了要重新落焦点；别的时候不抢用户挪过的
        LaunchedEffect(mode, if (mode == MvMode.Notice) show.phase else null) {
            withFrameNanos {}
            when (mode) {
                MvMode.Stage -> stage.take()
                MvMode.Pick -> focusFirst(picked, stage)
                else -> if (!chose || !swap.take()) focusFirst(firstButton, stage)
            }
        }
        fun move(by: Long) {
            if (by == 0L || video == null) return
            val to = show.clampTo((aim ?: video.position) + by)
            aim = to
            position.longValue = to
        }
        CompositionLocalProvider(LocalInOverlay provides true) {
            BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { e ->
                val key = e.nativeKeyEvent
                val down = key.action == android.view.KeyEvent.ACTION_DOWN
                val act = mvKey(key.keyCode, if (show.out) MvMode.Notice else mode, down, key.repeatCount)
                touched++
                if (!down && act == MvDo.None) land()
                when (act) {
                    MvDo.Pass -> return@onPreviewKeyEvent false
                    MvDo.None -> Unit
                    MvDo.Toggle -> show.toggle()
                    MvDo.Play -> show.hold(true)
                    MvDo.Pause -> show.hold(false)
                    MvDo.Rewind -> move(-jump.step(key.repeatCount, SystemClock.uptimeMillis()))
                    MvDo.Forward -> move(jump.step(key.repeatCount, SystemClock.uptimeMillis()))
                    MvDo.Restart -> show.seek(0)
                    MvDo.Show -> go(MvMode.Buttons)
                    MvDo.Hide -> go(MvMode.Stage)
                    MvDo.Next -> show.next()
                    MvDo.Close -> show.close()
                    MvDo.SongToggle -> show.songHold(null)
                    MvDo.SongPlay -> show.songHold(true)
                    MvDo.SongPause -> show.songHold(false)
                }
                true
            }) {
                val short = maxHeight < 450.dp
                val calm by Motion.calm.collectAsState()
                val art = rememberSongArt(nas, show.song.cover, show.song.title, show.song.artist, show.song.album, large = true, quick = false)
                    ?: nas?.peekSongArt(show.song.cover, show.song.title, show.song.artist, show.song.album, large = false, quick = true)
                val seed = show.song.album.ifBlank { show.song.title }
                // 铺满全屏又看不见：有按钮时不许它拿焦点，否则按左键会跑到它上面
                Box(Modifier.matchParentSize().focusRequester(stage)
                    .focusProperties { canFocus = mvMode(show.phase, show.seen, buttons, picking) == MvMode.Stage }.focusable())
                if (video != null) key(video) {
                    val item = show.item
                    val ratio = if (show.ratio > 0) show.ratio else if (item != null && item.width > 0 && item.height > 0) item.width.toFloat() / item.height else 16f / 9
                    AndroidView({ SurfaceView(it).apply { keepScreenOn = true; video.attach(this) } },
                        Modifier.align(Alignment.Center).aspectRatio(ratio, matchHeightConstraintsFirst = ratio < maxWidth / maxHeight),
                        onRelease = { video.detach(it) }, update = { it.keepScreenOn = show.on })
                }
                // 出画面前、说原因时盖着封面，不露黑框
                val cover by animateFloatAsState(if (show.seen && mode != MvMode.Notice) 0f else 1f, if (calm) snap() else tween(260), label = "mv cover")
                if (cover > 0f) Box(Modifier.matchParentSize().graphicsLayer { alpha = cover }, contentAlignment = Alignment.Center) {
                    val tone = remember(art, seed) { coverTone(art, seed) }
                    TideBackdrop(tone)
                    if (mode != MvMode.Notice) GlowCover(seed, art, tone, Modifier.padding(bottom = if (short) 60.dp else 90.dp).size(this@BoxWithConstraints.maxHeight * .42f), radius = 20)
                }
                val said = when {
                    show.phase == MvPhase.Opening -> "正在打开 MV…"
                    show.phase == MvPhase.On && show.waiting && show.on -> if (show.seen) "正在缓冲…" else "正在加载 MV…"
                    else -> ""
                }
                if (said.isNotEmpty()) Text(said, Modifier.align(Alignment.TopCenter).padding(top = 26.dp).glass(RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 7.dp),
                    color = Ink, fontSize = 13.5.sp)
                if (show.phase == MvPhase.On && show.seen && !show.on && !picking) Box(Modifier.align(Alignment.Center).size(76.dp).background(Color(0xA80B1218), CircleShape)
                    .border(1.dp, Color.White.copy(alpha = .2f), CircleShape).semantics { contentDescription = "已暂停" }, contentAlignment = Alignment.Center) {
                    StageIcon(TvGlyph.Play, Modifier.size(32.dp))
                }
                val deck by animateFloatAsState(if (awake || !show.seen) 1f else 0f, if (calm) snap() else tween(260), label = "mv deck")
                if (deck > 0f && mode != MvMode.Notice) MvBar(show, position.longValue, position, mode, firstButton, swap, short,
                    Modifier.align(Alignment.BottomCenter).graphicsLayer { alpha = deck }, pick = { go(MvMode.Pick) }, restart = { show.seek(0); position.longValue = 0; show.hold(true) })
                if (mode == MvMode.Notice) MvNotice(show, firstButton) { go(MvMode.Pick) }
                if (picking) MvPick(show, picked) { show.swap(it); go(MvMode.Stage) }
            }
        }
    }
}

/** 底下那一条：歌名、进度、按钮。没打开按钮时同一行写着怎么用，打开时不跳动。 */
@Composable
private fun MvBar(show: MvShow, at: Long, position: androidx.compose.runtime.LongState, mode: MvMode, first: FocusRequester, swap: FocusRequester, short: Boolean,
                  modifier: Modifier, pick: () -> Unit, restart: () -> Unit) {
    Column(modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, StageVoid.copy(alpha = .62f), StageVoid.copy(alpha = .88f))))
        .padding(start = 56.dp, end = 56.dp, top = 54.dp, bottom = if (short) 16.dp else 28.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Bottom) {
            FitText(show.song.title, Modifier.weight(1f, fill = false), color = Ink, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
            val item = show.item
            FitText(listOf(show.song.artist, ("MV " + (item?.let { mvSharpness(it.width, it.height) } ?: "")).trim()).filter { it.isNotBlank() }.joinToString(" · "),
                Modifier.weight(1f, fill = false).padding(bottom = 3.dp), color = Ink.copy(alpha = .7f), fontSize = 15.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            FishTrack(position, show.duration, Modifier.weight(1f), playing = show.on && !show.waiting)
            Text("${clock(at)} / ${if (show.duration > 0) clock(show.duration) else "–:––"}", color = Ink.copy(alpha = .8f), fontSize = 14.sp)
        }
        Row(Modifier.height(40.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (mode == MvMode.Buttons) {
                TvButton(if (show.on) "暂停" else "播放", Modifier.focusRequester(first), glyph = if (show.on) TvGlyph.Pause else TvGlyph.Play) { show.toggle() }
                TvButton("从头放", glyph = TvGlyph.Previous, onClick = restart)
                if (show.items.size > 1) TvButton("换一个", Modifier.focusRequester(swap), glyph = TvGlyph.Film, onClick = pick)
                TvButton("回到歌曲", glyph = TvGlyph.Back) { show.close() }
            } else if (mode == MvMode.Stage) Text("左右键跳 10 秒，上下键打开按钮", color = Muted, fontSize = 13.sp)
        }
    }
}

/** 放不了或断了：说原因，给出路。 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.MvNotice(show: MvShow, first: FocusRequester, pick: () -> Unit) {
    val blocked = show.phase == MvPhase.Blocked
    Column(Modifier.align(Alignment.Center).widthIn(max = 560.dp).glass(RoundedCornerShape(24.dp), GlassStyle.Dense).padding(horizontal = 30.dp, vertical = 26.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (blocked) "这里放不了这个 MV" else if (show.started) "MV 停下了" else "MV 没能打开", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Text(show.why.trimEnd('。') + "。" + if ((blocked || !show.started) && show.songOn) "歌接着放，不受影响。" else "", color = Muted, fontSize = 16.sp, lineHeight = 24.sp)
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!blocked) TvButton("重试", Modifier.focusRequester(first), primary = true) { show.retry() }
            TvButton("回到歌曲", if (blocked) Modifier.focusRequester(first) else Modifier, primary = blocked) { show.close() }
            if (blocked && show.items.any(show::playable)) TvButton("换一个", glyph = TvGlyph.Film, onClick = pick)
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.MvPick(show: MvShow, first: FocusRequester, choose: (MvItem) -> Unit) {
    Column(Modifier.align(Alignment.Center).widthIn(max = 620.dp).fillMaxWidth(.6f).heightIn(max = 430.dp).glass(RoundedCornerShape(24.dp), GlassStyle.Dense)
        .padding(horizontal = 26.dp, vertical = 22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("换一个 MV", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        val now = show.items.indexOfFirst { it.id == show.item?.id }.coerceAtLeast(0)
        LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
            keyedItemsIndexed(show.items, key = { _, v -> v.id }) { i, v ->
                val can = show.playable(v)
                FerryTile(Modifier.fillMaxWidth().then(if (i == now) Modifier.focusRequester(first) else Modifier), onClick = { if (can) choose(v) }) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            FitText(v.name, color = if (can) Ink else Ink.copy(alpha = .5f), fontSize = 17.sp)
                            FitText(listOf(mvFacts(v), if (can) "" else "这台电视放不了").filter { it.isNotBlank() }.joinToString(" · "), color = Muted, fontSize = 13.sp)
                        }
                        if (i == now) Text("在放", color = CurrentTrackInk, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

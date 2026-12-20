package com.trackferry.tv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun TvFolderGlyph(
    tint: Color,
    size: Dp = 32.dp,
    open: Boolean = true,
) {
    Canvas(modifier = Modifier.size(size)) {
        val s = this.size.minDimension / 20f
        val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val p = Path().apply {
            if (open) {
                moveTo(2.5f * s, 6f * s)
                lineTo(4f * s, 4.5f * s)
                lineTo(7.8f * s, 4.5f * s)
                lineTo(9.5f * s, 6.3f * s)
                lineTo(16.5f * s, 6.3f * s)
                lineTo(16.5f * s, 9f * s)
                moveTo(4.6f * s, 9f * s)
                lineTo(17.8f * s, 9f * s)
                lineTo(16f * s, 15.8f * s)
                lineTo(3.2f * s, 15.8f * s)
                close()
            } else {
                moveTo(2.5f * s, 5.5f * s)
                lineTo(4f * s, 4f * s)
                lineTo(7.8f * s, 4f * s)
                lineTo(9.6f * s, 6f * s)
                lineTo(16.2f * s, 6f * s)
                lineTo(17.5f * s, 7.3f * s)
                lineTo(17.5f * s, 15f * s)
                lineTo(16.2f * s, 16.3f * s)
                lineTo(3.8f * s, 16.3f * s)
                lineTo(2.5f * s, 15f * s)
                close()
            }
        }
        drawPath(p, color = tint, style = stroke)
    }
}

@Composable
private fun TvFolderSleeve(
    nas: NasConnection,
    node: TvFolderNode,
    focused: Boolean,
    pocketRadius: Dp,
    large: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val previews = remember(node.previewCovers) { node.previewCovers.filter { it.isNotBlank() } }
    val isStack = previews.size >= 2
    val showCollage = node.directTracks == 0 && previews.size >= 2
    val hasSingleVinyl = !isStack && node.cover.isNotBlank()

    val lift by animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 360f),
        label = "tvSleeveLift",
    )

    BoxWithConstraints(modifier = modifier.aspectRatio(100f / 110f)) {
        val w = maxWidth
        val h = maxHeight

        if (isStack) {
            val b1 = rememberArtwork(nas, previews[1], large = false)
            val b2 = rememberArtwork(nas, previews[2 % previews.size], large = false)
            val layer2W = w * 0.76f
            val layer1W = w * 0.88f

            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = (-6f * lift).dp)
                    .rotate(2.0f * lift)
                    .size(layer2W)
                    .clip(RoundedCornerShape((pocketRadius - 3.dp).coerceAtLeast(6.dp)))
                    .alpha(0.68f + 0.14f * lift),
            ) {
                TvTileImg(b2, node.name, Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.28f)))
            }

            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = h * 0.045f)
                    .offset(y = (-3.5f * lift).dp)
                    .rotate(-1.8f * lift)
                    .size(layer1W)
                    .clip(RoundedCornerShape((pocketRadius - 1.dp).coerceAtLeast(8.dp)))
                    .border(
                        width = 0.75.dp,
                        color = Color.White.copy(alpha = if (focused) 0.36f else 0.18f),
                        shape = RoundedCornerShape((pocketRadius - 1.dp).coerceAtLeast(8.dp)),
                    ),
            ) {
                TvTileImg(b1, node.name, Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.14f)))
            }
        } else if (hasSingleVinyl) {
            val discSize = w * 0.82f
            Canvas(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = h * 0.015f)
                    .offset(y = (-7f * lift).dp)
                    .rotate(24f * lift)
                    .size(discSize),
            ) {
                val r = size.minDimension / 2f
                val center = Offset(size.width / 2f, size.height / 2f)
                drawCircle(
                    brush = Brush.sweepGradient(
                        0.00f to Color(0xFF141518),
                        0.10f to Color(0xFF2E313A),
                        0.22f to Color(0xFF101114),
                        0.38f to Color(0xFF1E2026),
                        0.52f to Color(0xFF363A45),
                        0.66f to Color(0xFF111215),
                        0.84f to Color(0xFF252830),
                        1.00f to Color(0xFF141518),
                        center = center,
                    ),
                    radius = r,
                    center = center,
                )
                for (step in 1..6) {
                    drawCircle(
                        color = Color.White.copy(alpha = 0.06f),
                        radius = r * (0.44f + step * 0.085f),
                        center = center,
                        style = Stroke(width = 0.8.dp.toPx()),
                    )
                }
                drawCircle(color = Accent.copy(alpha = 0.82f), radius = r * 0.34f, center = center)
                drawCircle(color = Color(0xFF101114), radius = r * 0.09f, center = center)
                drawCircle(
                    color = Color.White.copy(alpha = if (focused) 0.32f else 0.18f),
                    radius = r - 0.5.dp.toPx(),
                    center = center,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
        }

        val pocketShape = RoundedCornerShape(pocketRadius)
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(pocketShape)
                .background(Color(0xFF14181E))
                .border(
                    width = if (focused) 1.8.dp else 0.75.dp,
                    color = if (focused) Accent.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.16f),
                    shape = pocketShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (showCollage) {
                val tiles = List(4) { idx -> previews[idx % previews.size] }
                val b0 = rememberArtwork(nas, tiles[0], large = false)
                val b1 = rememberArtwork(nas, tiles[1], large = false)
                val b2 = rememberArtwork(nas, tiles[2], large = false)
                val b3 = rememberArtwork(nas, tiles[3], large = false)
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TvTileImg(b0, node.name, Modifier.weight(1f).fillMaxSize())
                        TvTileImg(b1, node.name, Modifier.weight(1f).fillMaxSize())
                    }
                    Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TvTileImg(b2, node.name, Modifier.weight(1f).fillMaxSize())
                        TvTileImg(b3, node.name, Modifier.weight(1f).fillMaxSize())
                    }
                }
            } else {
                val bmp = rememberArtwork(nas, node.cover, large = large)
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = node.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    TvFolderGlyph(tint = Ink.copy(alpha = 0.72f), size = if (large) 38.dp else 32.dp, open = true)
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.White.copy(alpha = 0.16f),
                            0.18f to Color.White.copy(alpha = 0.02f),
                            0.42f to Color.Transparent,
                        ),
                    ),
            )
        }
    }
}

@Composable
private fun TvTileImg(bmp: android.graphics.Bitmap?, desc: String, modifier: Modifier) {
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = desc,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(modifier = modifier.background(Color.White.copy(alpha = 0.07f)))
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun TvFoldersScreen(
    nas: NasConnection,
    gutter: Dp,
    short: Boolean,
    revoked: () -> Unit,
    onPlayFolderQueue: (ListeningQueue, Int, Long) -> Unit,
    onExitToHome: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var activeId by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<TvFolderDetail?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    val crumbListState = rememberLazyListState()
    val listState = rememberLazyListState()

    var playbackJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // 放不了和读不出目录分开说：放不了的「重试」要按原样再放一次，不是重读目录。
    var playError by remember { mutableStateOf("") }
    var lastPlay by remember { mutableStateOf<(() -> Unit)?>(null) }
    // 遥控器焦点：换目录时旧卡片随旧目录一起离开，读完新目录要主动落到一个按钮上。
    // 记住每个目录里上次点进去的子文件夹，返回时回到那张卡片。
    val focusedChild = remember { mutableMapOf<String, String>() }
    val heroFocus = remember { FocusRequester() }
    val firstChildFocus = remember { FocusRequester() }
    val returnChildFocus = remember { FocusRequester() }
    val lastRowLastChildFocus = remember { FocusRequester() }
    val firstTrackFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    var firstChildReady by remember(detail?.folder?.id) { mutableStateOf(false) }
    var lastRowLastChildReady by remember(detail?.folder?.id) { mutableStateOf(false) }
    var firstTrackReady by remember(detail?.folder?.id) { mutableStateOf(false) }
    var gridColumns by remember { mutableIntStateOf(if (short) 4 else 5) }
    val parentId = detail?.folder?.parentId.orEmpty()
    BackHandler {
        if (parentId.isNotBlank()) {
            activeId = parentId
        } else {
            onExitToHome()
        }
    }

    LaunchedEffect(activeId, reload) {
        playbackJob?.cancel()
        detail = null
        loading = true
        error = ""
        playError = ""
        try {
            detail = withContext(Dispatchers.IO) { nas.folderDetail(activeId) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: TvHttpError) {
            if (e.status == 401) {
                revoked()
                return@LaunchedEffect
            }
            error = e.message ?: "读取文件夹失败"
        } catch (e: Exception) {
            error = e.message ?: "读取文件夹失败"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(detail?.folder?.id, error) {
        val d = detail
        withFrameNanos {}
        if (d == null) {
            if (error.isNotBlank()) runCatching { retryFocus.requestFocus() }
            return@LaunchedEffect
        }
        val cols = gridColumns.coerceAtLeast(1)
        val backIdx = focusedChild[d.folder.id]?.let { id -> d.children.indexOfFirst { it.id == id } } ?: -1
        if (backIdx >= 0) {
            // LazyColumn 中：0=Hero, 1=子文件夹标题, 2+row=子文件夹网格行
            val targetItem = 2 + backIdx / cols
            listState.scrollToItem(targetItem)
            withFrameNanos {}
            if (runCatching { returnChildFocus.requestFocus() }.isSuccess) return@LaunchedEffect
        }
        listState.scrollToItem(0)
        withFrameNanos {}
        if (runCatching { heroFocus.requestFocus() }.isSuccess) return@LaunchedEffect
        if (d.children.isNotEmpty() && runCatching { firstChildFocus.requestFocus() }.isSuccess) return@LaunchedEffect
        if (d.tracks.isNotEmpty()) runCatching { firstTrackFocus.requestFocus() }
    }

    LaunchedEffect(detail?.breadcrumbs?.size, detail?.folder?.id) {
        val last = (detail?.breadcrumbs?.size ?: 0) - 1
        if (last >= 0) crumbListState.animateScrollToItem(last)
    }

    fun launchFolderPlayback(folderId: String, folderName: String, only: String, trackId: Long = 0L, positionMs: Long = 0L, restart: Boolean = false) {
        playbackJob?.cancel()
        playError = ""
        lastPlay = { launchFolderPlayback(folderId, folderName, only, trackId, positionMs, restart) }
        playbackJob = scope.launch {
            try {
                val q = withContext(Dispatchers.IO) {
                    nas.listeningQueue(Collection(folderName, "folder", id = folderId), only = only)
                }
                if (q.tracks.isNotEmpty()) {
                    if (restart) {
                        onPlayFolderQueue(q.copy(ordered = true, shuffled = false), 0, 0L)
                        return@launch
                    }
                    val startIdx = if (trackId > 0) q.tracks.indexOfFirst { it.id == trackId } else q.resumeIndex.coerceAtLeast(0)
                    if (startIdx !in q.tracks.indices) {
                        playError = "这首歌已经不在这个文件夹里了"
                        lastPlay = { reload++ }
                        return@launch
                    }
                    val startPos = if (trackId > 0) positionMs else if (q.resumeIndex >= 0) q.resumePosition else 0L
                    onPlayFolderQueue(q, startIdx, startPos)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: TvHttpError) {
                if (e.status == 401) revoked() else playError = e.message ?: "播放失败"
            } catch (e: Exception) {
                playError = e.message ?: "播放失败"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = gutter),
        verticalArrangement = Arrangement.spacedBy(if (short) 6.dp else 8.dp),
    ) {
        val crumbs = detail?.breadcrumbs.orEmpty()
        // 根目录仅一层时与 Hero 标题重复，隐藏面包屑把宝贵的垂直空间让给子文件夹完整展示。
        if (crumbs.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                LazyRow(
                    state = crumbListState,
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    keyedItemsIndexed(crumbs, key = { _, b -> b.id }) { idx, crumb ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (idx > 0) Text("›", color = Muted, fontSize = 14.sp)
                            val isLast = idx == crumbs.lastIndex
                            var focused by remember { mutableStateOf(false) }
                            val shape = RoundedCornerShape(14.dp)
                            Surface(
                                onClick = { if (!isLast) activeId = crumb.id },
                                enabled = !isLast,
                                modifier = Modifier.onFocusChanged { focused = it.isFocused },
                                shape = ClickableSurfaceDefaults.shape(shape),
                                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f, pressedScale = 0.98f),
                                border = ClickableSurfaceDefaults.border(
                                    focusedBorder = Border(BorderStroke(1.5.dp, Accent), shape = shape),
                                ),
                                colors = ClickableSurfaceDefaults.colors(
                                    containerColor = if (isLast) Color.White.copy(alpha = 0.10f) else Color.Transparent,
                                    focusedContainerColor = Color.White.copy(alpha = 0.18f),
                                ),
                            ) {
                                Text(
                                    text = crumb.name,
                                    color = if (isLast || focused) Ink else Muted,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
                Text("按返回键回到上一级", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 12.dp))
            }
        }

        if (error.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(error, color = Accent, fontSize = 15.sp)
                TvButton("回到根目录") { activeId = "" }
                TvButton("重试", Modifier.focusRequester(retryFocus)) { reload++ }
            }
        }
        if (playError.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(playError, color = Accent, fontSize = 15.sp)
                lastPlay?.let { again -> TvButton(if (playError.startsWith("这首歌已经不在")) "刷新文件夹" else "再放一次") { again() } }
            }
        }

        val d = detail
        if (loading && d == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("正在读取文件夹…", color = Muted, fontSize = 16.sp)
            }
            return
        }
        if (d == null) return

        val folder = d.folder
        val isPureCategory = folder.directTracks == 0 && folder.totalTracks > 0
        val isMixed = folder.directTracks > 0 && folder.childCount > 0

        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val cols = when {
                short -> if (maxWidth >= 700.dp) 5 else 4
                maxWidth >= 820.dp -> 5
                else -> 4
            }
            if (gridColumns != cols) gridColumns = cols
            val cardGap = if (short) 14.dp else 18.dp
            val rowHPad = 8.dp
            val rawSide = (maxWidth - rowHPad * 2 - cardGap * (cols - 1)) / cols
            val cardSide = rawSide.coerceAtMost(if (short) 128.dp else 150.dp)
            val childRows = remember(d.children, cols) { d.children.chunked(cols) }
            val backTo = focusedChild[folder.id]

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().focusRestorer(),
                contentPadding = PaddingValues(top = 4.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(if (short) 10.dp else 12.dp),
            ) {
                // Hero 纳入 LazyColumn 随内容向上滚出，首屏就能完整看到一整行子文件夹，不再被底部裁切。
                item(key = "tv_folder_hero") {
                    val heroShape = RoundedCornerShape(18.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(heroShape)
                            .background(Glass)
                            .border(1.dp, Color.White.copy(alpha = 0.10f), heroShape)
                            .padding(horizontal = 18.dp, vertical = if (short) 10.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        TvFolderSleeve(
                            nas = nas,
                            node = folder,
                            focused = false,
                            pocketRadius = 11.dp,
                            large = true,
                            modifier = Modifier.width(if (short) 64.dp else 76.dp),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = folder.name,
                                color = Ink,
                                fontSize = if (short) 20.sp else 24.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val meta = buildList {
                                if (folder.sourceName.isNotBlank() && folder.sourceName != folder.name) add(folder.sourceName)
                                if (folder.childCount > 0) add("${folder.childCount} 个子目录")
                                if (folder.directTracks > 0) add("${folder.directTracks} 首本层歌曲")
                                if (folder.totalTracks > folder.directTracks) add("共 ${folder.totalTracks} 首")
                                if (d.randomExcluded) add("不参与随机")
                                else if (d.inheritedFromName.isNotBlank()) add("继承排除：${d.inheritedFromName}")
                                if (d.ordered) add("顺序播一次")
                            }.joinToString(" · ")
                            Text(meta, color = Muted, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)

                            Spacer(Modifier.height(2.dp))
                            // 显式指定向下焦点落到第一行子文件夹或第一首歌（仅在目标已挂载时绑定），避免按「下」穿透到底部播放控制栏。
                            val downTarget = when {
                                d.children.isNotEmpty() && firstChildReady -> firstChildFocus
                                d.tracks.isNotEmpty() && firstTrackReady -> firstTrackFocus
                                else -> FocusRequester.Default
                            }
                            var claimed = false
                            val heroBtnModifier = {
                                val base = Modifier.focusProperties { down = downTarget }
                                if (claimed) base else base.focusRequester(heroFocus).also { claimed = true }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (d.remember && d.resumeIndex >= 0 && folder.totalTracks > 0) {
                                    TvButton("继续上次（第 ${d.resumeIndex + 1} 首）", heroBtnModifier(), primary = true) {
                                        launchFolderPlayback(
                                            folder.id,
                                            folder.name,
                                            if (isPureCategory || d.resumeRecursive) "recursive" else "direct",
                                            d.resumeTrackId,
                                            d.resumePositionMs,
                                        )
                                    }
                                }
                                if (d.remember && d.resumeIndex >= 0) {
                                    TvButton("从头放", heroBtnModifier()) {
                                        launchFolderPlayback(folder.id, folder.name, if (isPureCategory || d.resumeRecursive) "recursive" else "direct", restart = true)
                                    }
                                }
                                if (isPureCategory) {
                                    TvButton("播放全部（${folder.totalTracks} 首）", heroBtnModifier(), primary = !(d.remember && d.resumeIndex >= 0)) {
                                        launchFolderPlayback(folder.id, folder.name, "recursive")
                                    }
                                } else if (folder.directTracks > 0) {
                                    TvButton(
                                        if (isMixed) "播放当前（${folder.directTracks} 首）" else "播放文件夹",
                                        heroBtnModifier(),
                                        primary = !(d.remember && d.resumeIndex >= 0),
                                    ) {
                                        launchFolderPlayback(folder.id, folder.name, "direct")
                                    }
                                    if (isMixed) {
                                        TvButton("含子目录（${folder.totalTracks} 首）", heroBtnModifier()) {
                                            launchFolderPlayback(folder.id, folder.name, "recursive")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (childRows.isNotEmpty()) {
                    item(key = "tv_subfolders_head") {
                        Text(
                            "子文件夹（${d.children.size}）",
                            color = Ink,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = rowHPad, top = 2.dp),
                        )
                    }
                    keyedItemsIndexed(childRows, key = { idx, row -> "tv_subrow_${idx}_${row.first().id}" }) { rowIdx, row ->
                        val isLastChildRow = rowIdx == childRows.lastIndex
                        val isPenultimateRow = rowIdx == childRows.lastIndex - 1
                        val lastRowSize = childRows.last().size
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = rowHPad, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(cardGap),
                            verticalAlignment = Alignment.Top,
                        ) {
                            row.forEachIndexed { colIdx, child ->
                                val isFirstChild = rowIdx == 0 && colIdx == 0
                                val isReturnChild = child.id == backTo
                                val isLastChildInLastRow = isLastChildRow && colIdx == row.lastIndex
                                if (isFirstChild) {
                                    DisposableEffect(folder.id, child.id) {
                                        firstChildReady = true
                                        onDispose { firstChildReady = false }
                                    }
                                }
                                if (isLastChildInLastRow) {
                                    DisposableEffect(folder.id, child.id) {
                                        lastRowLastChildReady = true
                                        onDispose { lastRowLastChildReady = false }
                                    }
                                }
                                // 倒数第二行超出最后一行列数时，把向下焦点引导到最后一行末尾卡片，防止从空洞穿透到底部播放栏。
                                val cardModifier = Modifier
                                    .then(if (isFirstChild) Modifier.focusRequester(firstChildFocus) else Modifier)
                                    .then(if (isReturnChild) Modifier.focusRequester(returnChildFocus) else Modifier)
                                    .then(if (isLastChildInLastRow) Modifier.focusRequester(lastRowLastChildFocus) else Modifier)
                                    .then(
                                        when {
                                            isPenultimateRow && colIdx >= lastRowSize && lastRowLastChildReady ->
                                                Modifier.focusProperties { down = lastRowLastChildFocus }
                                            isLastChildRow && d.tracks.isNotEmpty() && firstTrackReady ->
                                                Modifier.focusProperties { down = firstTrackFocus }
                                            else -> Modifier
                                        },
                                    )
                                TvFolderCard(
                                    nas = nas,
                                    node = child,
                                    side = cardSide,
                                    modifier = cardModifier,
                                    onClick = { focusedChild[folder.id] = child.id; activeId = child.id },
                                )
                            }
                        }
                    }
                }

                if (d.tracks.isNotEmpty()) {
                    item(key = "tv_tracks_head") {
                        Text(
                            "本层歌曲（${d.tracks.size}）",
                            color = Ink,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = 6.dp, top = if (childRows.isNotEmpty()) 4.dp else 0.dp),
                        )
                    }
                    keyedItemsIndexed(d.tracks, key = { _, t -> "tv_tr_${t.id}" }) { idx, track ->
                        if (idx == 0) {
                            DisposableEffect(folder.id, track.id) {
                                firstTrackReady = true
                                onDispose { firstTrackReady = false }
                            }
                        }
                        val bitmap = rememberSongArt(nas, track.cover, track.title, track.artist, track.album)
                        FerryTile(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                                .then(if (idx == 0) Modifier.focusRequester(firstTrackFocus) else Modifier),
                            onClick = { launchFolderPlayback(folder.id, folder.name, "direct", track.id, 0L) },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = (idx + 1).toString().padStart(2, '0'),
                                    color = Muted,
                                    fontSize = 14.sp,
                                    modifier = Modifier.width(26.dp),
                                )
                                FerryCover(track.title, bitmap, Modifier.size(38.dp), radius = 7)
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = track.title,
                                        color = Ink,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val sub = listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ")
                                    if (sub.isNotBlank()) {
                                        Text(sub, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                if (track.duration > 0) {
                                    val secs = track.duration / 1000
                                    Text(
                                        text = "%d:%02d".format(secs / 60, secs % 60),
                                        color = Muted,
                                        fontSize = 13.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvFolderCard(
    nas: NasConnection,
    node: TvFolderNode,
    side: Dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)

    Column(
        modifier = Modifier.width(side),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Surface(
            onClick = onClick,
            modifier = modifier
                .width(side)
                .onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(shape),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f, pressedScale = 0.98f),
        ) {
            TvFolderSleeve(
                nas = nas,
                node = node,
                focused = focused,
                pocketRadius = 12.dp,
                large = false,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Column(
            modifier = Modifier.padding(horizontal = 2.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = node.name,
                color = if (focused) Ink else Ink.copy(alpha = 0.88f),
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = buildString {
                if (node.childCount > 0) append("${node.childCount} 个目录 · ")
                append("${node.totalTracks} 首")
                if (node.randomExcluded || node.inheritedExcluded) append(" · 排除随机")
            }
            Text(
                text = sub,
                color = if (focused) Ink.copy(alpha = 0.78f) else Muted,
                fontSize = 12.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

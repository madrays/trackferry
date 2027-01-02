package com.trackferry.tv

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.Context
import androidx.compose.foundation.Image
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.SolidColor
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class TvSearchSource(val label: String) { Library("曲库"), Online("在线音源") }
internal data class TvSearchRequest(val text: String, val source: TvSearchSource)

/** 在线搜索是否显示会员歌曲：默认关，只保存在本机，并按配对的服务器分开。 */
internal object SearchSettings {
    private fun store(context: Context) = context.getSharedPreferences("search", Context.MODE_PRIVATE)
    private fun key(scope: String) = "show_member:$scope"
    fun showMembers(context: Context, scope: String): Boolean = store(context).getBoolean(key(scope), false)
    fun setShowMembers(context: Context, scope: String, on: Boolean) {
        store(context).edit().putBoolean(key(scope), on).apply()
    }
}

internal fun searchVisibleTracks(result: SearchResults, source: TvSearchSource, showMembers: Boolean): List<NasTrack> =
    if (source != TvSearchSource.Online || showMembers) result.tracks else result.tracks.filterNot { it.memberOnly }

internal fun searchHiddenMembers(result: SearchResults, source: TvSearchSource, showMembers: Boolean): Int =
    if (source != TvSearchSource.Online || showMembers) 0 else result.tracks.count { it.memberOnly }

internal fun searchHasNoResults(result: SearchResults, source: TvSearchSource, showShelves: Boolean): Boolean =
    result.tracks.isEmpty() && !(source == TvSearchSource.Online && result.more) && !showShelves

internal class TvSearchState {
    var query by mutableStateOf("")
    var source by mutableStateOf(TvSearchSource.Library)
    var request by mutableStateOf<TvSearchRequest?>(null)
    var loaded: TvSearchRequest? = null
    var results by mutableStateOf(SearchResults(emptyList()))
    var recent by mutableStateOf(emptyList<TvSearchRequest>())
    // -1 是新搜索，先看歌手、专辑。第 0 首也是从播放页回来的有效落点。
    var focused by mutableIntStateOf(-1)
    var paging by mutableStateOf(false)
    var pageError by mutableStateOf("")
    var generation by mutableIntStateOf(0)
        private set
    /** 在线搜到的歌手、专辑：和网页一样直接问平台要，一页 20 个往后翻，不再从搜到的歌里凑。 */
    val artistsOnline = OnlineShelves("artist")
    val albumsOnline = OnlineShelves("album")

    fun nextGeneration() {
        generation++
        paging = false
        pageError = ""
    }

    /** 输入只改草稿。确认时只拦住正在搜的同一组词和音源。 */
    fun submit(text: String, source: TvSearchSource, busy: Boolean): Boolean {
        val next = TvSearchRequest(text.trim(), source)
        if (next.text.isEmpty() || busy && next == request) return false
        query = next.text
        this.source = source
        focused = -1
        loaded = null
        nextGeneration()
        request = next
        return true
    }

    fun isCurrent(request: TvSearchRequest?, generation: Int) =
        this.generation == generation && this.request == request

    /** 下一帧重画前，旧的「加载更多」回调也可能再次收到确认。 */
    fun beginPage(current: SearchResults): Int? {
        if (request?.source != TvSearchSource.Online || loaded != request || paging ||
            current !== results || !onlineSearchHasMore(current.page, current.more)) return null
        paging = true
        pageError = ""
        return current.page + 1
    }

    /** 从别处（榜单上放不了的歌）带着歌名过来，直接到在线音源里找。 */
    fun lookOnline(text: String) {
        submit(text.trim().take(100), TvSearchSource.Online, busy = false)
    }
}

/** 在线搜到的歌手或专辑，一页页往后加；同一张（同名同主唱）只留先到的那份，和网页一样。 */
internal class OnlineShelves(val kind: String) {
    var items by mutableStateOf(emptyList<OnlineShelf>())
    var total by mutableStateOf(0)
    var more by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var page = 0

    fun reset() { items = emptyList(); total = 0; more = false; busy = false; page = 0 }

    fun add(p: OnlinePage) {
        fun key(x: OnlineShelf) = "${x.name}\u0000${singers(x.artist).firstOrNull().orEmpty()}".lowercase().filterNot(Char::isWhitespace)
        val seen = items.flatMap { listOf(it.list, key(it)) }.toHashSet()
        items = items + p.items.filter { it.list !in seen && key(it) !in seen }
        if (p.page <= 1) total = p.total
        page = p.page
        more = p.more
    }
}

@Composable
internal fun TvSearchScreen(nas: NasConnection, state: TvSearchState, gutter: Dp, short: Boolean,
                            revoked: () -> Unit, open: (Collection) -> Unit, playOne: (NasTrack) -> Unit,
                            playInOrder: (List<NasTrack>, Int) -> Unit, changed: () -> Unit = {}, shuffle: () -> Boolean = { false }) {
    val context = LocalContext.current
    val serverScope = nas.link.server.pin
    var showMembers by remember(serverScope) { mutableStateOf(SearchSettings.showMembers(context, serverScope)) }
    var busy by remember { mutableStateOf(state.request != null && state.loaded != state.request) }
    var error by remember { mutableStateOf("") }
    val resultFocus = remember { FocusRequester() }
    val scopeFocus = remember { FocusRequester() } // 当前选中的那个音源
    val listFocus = remember { FocusRequester() } // 整片结果，落到最上面那一项
    val nextFocus = remember { FocusRequester() } // 没搜到或出错时的下一步按钮
    val toggleFocus = remember { FocusRequester() } // 在线会员歌曲开关
    val inputFocus = remember { FocusRequester() }
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val request = state.request
    val generation = state.generation
    fun isCurrent() = state.isCurrent(request, generation)
    suspend fun focusAfterFrame(target: FocusRequester) {
        withFrameNanos {}
        if (isCurrent()) target.take()
    }
    val result = state.results.takeIf { state.loaded == request && request != null }
    val onlineRequest = request?.source == TvSearchSource.Online
    val rawTracks = result?.tracks.orEmpty()
    val visibleTracks = when {
        result == null || request == null -> emptyList()
        else -> searchVisibleTracks(result, request.source, showMembers)
    }
    val hiddenMembers = when {
        result == null || request == null -> 0
        else -> searchHiddenMembers(result, request.source, showMembers)
    }
    val rowKeys = remember(visibleTracks) {
        val seen = HashMap<String, Int>()
        visibleTracks.map { track ->
            val base = searchSongKey(track)
            val n = (seen[base] ?: 0) + 1
            seen[base] = n
            if (n == 1) base else "$base#$n"
        }
    }
    // 长按一首：收藏、加入歌单、转存到曲库
    var acting by remember(generation) { mutableStateOf<NasTrack?>(null) }
    var songsMoreFocused by remember(generation) { mutableStateOf(false) }
    var songFresh by remember(generation) { mutableStateOf<String?>(null) }
    val songFreshFocus = remember { FocusRequester() }
    fun submit(text: String = state.query, source: TvSearchSource = state.source) {
        if (!state.submit(text, source, busy)) return
        busy = true
        error = ""
    }
    fun clear() {
        state.query = ""
        state.request = null
        state.loaded = null
        state.focused = -1
        error = ""
        busy = false
        state.nextGeneration()
    }
    fun chooseMembers(on: Boolean) {
        if (showMembers != on) {
            showMembers = on
            SearchSettings.setShowMembers(context, serverScope, on)
            if (!on) {
                val current = acting
                if (current != null && current.memberOnly) acting = null
            }
        }
        scope.launch { focusAfterFrame(toggleFocus) }
    }
    fun loadMoreSongs() {
        val r = request ?: return
        val current = result ?: return
        if (!isCurrent()) return
        val page = state.beginPage(current) ?: return
        scope.launch {
            try {
                val next = withContext(Dispatchers.IO) { nas.search(r.text, online = true, page = page) }
                if (!isCurrent() || state.loaded != r) return@launch
                val merged = mergeOnlineSearch(current, next)
                val oldKeys = searchVisibleTracks(current, TvSearchSource.Online, showMembers).mapTo(HashSet(), ::searchSongKey)
                val firstNew = searchVisibleTracks(merged, TvSearchSource.Online, showMembers).firstOrNull { searchSongKey(it) !in oldKeys }
                val stillMore = merged.more
                state.results = merged
                if (songsMoreFocused) {
                    if (firstNew != null) songFresh = searchSongKey(firstNew)
                    else if (!stillMore) focusAfterFrame(toggleFocus)
                }
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!isCurrent() || state.loaded != r) return@launch
                if (!e.handedOver(revoked)) state.pageError = e.tvMessage("暂时无法加载更多")
            }
            finally {
                if (isCurrent()) state.paging = false
            }
        }
    }
    // 每次提交（包括同词重试）只等这一轮。用户离开音源后，迟到的结果不能抢焦点。
    var waiting by remember(generation) { mutableStateOf(request != null) }
    var scopeFocused by remember { mutableStateOf(false) }
    LaunchedEffect(generation) {
        if (request == null) focusAfterFrame(inputFocus)
        else if (state.loaded != request) focusAfterFrame(scopeFocus)
    }
    LaunchedEffect(nas, generation) {
        if (request == null || request == state.loaded || !isCurrent()) return@LaunchedEffect
        busy = true
        error = ""
        state.paging = false
        state.pageError = ""
        try {
            val online = request.source == TvSearchSource.Online
            state.artistsOnline.reset()
            state.albumsOnline.reset()
            val (matches, artists, albums) = withContext(Dispatchers.IO) {
                coroutineScope {
                    // 歌、歌手、专辑一起问；歌手、专辑没回应只是少了那一排，不算搜失败
                    fun shelf(kind: String) = async { if (online) try { nas.onlineShelves(kind, request.text) } catch (e: CancellationException) { throw e } catch (e: Exception) { null } else null }
                    val artists = shelf("artist")
                    val albums = shelf("album")
                    val songs = nas.search(request.text, online)
                    Triple(songs, artists.await(), albums.await())
                }
            }
            if (!isCurrent()) return@LaunchedEffect
            // 回到主线程再改界面状态
            artists?.let(state.artistsOnline::add)
            albums?.let(state.albumsOnline::add)
            state.results = matches
            state.loaded = request
            state.recent = (listOf(request) + state.recent.filterNot { it == request }).take(6)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (!isCurrent()) return@LaunchedEffect
            if (!e.handedOver(revoked)) error = e.tvMessage(if (request.source == TvSearchSource.Online) "暂时无法搜索在线音源" else "暂时无法搜索曲库")
        } finally { if (isCurrent()) busy = false }
    }
    val collections = remember(request, rawTracks) {
        if (request?.source != TvSearchSource.Library) emptyList() else searchCollections(request.text, rawTracks)
    }
    val artists = collections.filter { it.source == "artist" }
    val albums = collections.filter { it.source == "album" }
    // 在线那边也先列歌手和专辑，点开和曲库的一样是一张歌单
    val singersOnline = state.artistsOnline.items.takeIf { request?.source == TvSearchSource.Online }.orEmpty()
    val albumsOnline = state.albumsOnline.items.takeIf { request?.source == TvSearchSource.Online }.orEmpty()
    var moreFocused by remember(generation) { mutableStateOf("") }
    var fresh by remember(generation) { mutableStateOf<Pair<String, Int>?>(null) }
    val freshFocus = remember { FocusRequester() }
    LaunchedEffect(fresh) { if (fresh != null) focusAfterFrame(freshFocus) }
    fun more(shelves: OnlineShelves) {
        val r = request ?: return
        if (!isCurrent() || shelves.busy || !shelves.more) return
        shelves.busy = true
        scope.launch {
            try {
                val page = withContext(Dispatchers.IO) { nas.onlineShelves(shelves.kind, r.text, shelves.page + 1) }
                if (!isCurrent()) return@launch
                val at = shelves.items.size
                val waitingHere = moreFocused == shelves.kind
                shelves.add(page)
                // 还停在「加载更多」上，就落到新来的第一张；没有新的，这张卡片又要没了，就落到最后一张
                if (waitingHere) fresh = shelves.kind to (if (shelves.items.size > at) at else at - 1)
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!isCurrent()) return@launch
                if (e is TvHttpError && e.pairingRejected) revoked() else shelves.more = false
            }
            finally { if (isCurrent()) shelves.busy = false }
        }
    }
    // Songs come after the full-width rows (a heading and a row for each kind, and the songs heading).
    val lead = (if (artists.isNotEmpty() || singersOnline.isNotEmpty()) 2 else 0) + (if (albums.isNotEmpty() || albumsOnline.isNotEmpty()) 2 else 0) + 1
    val shelvesPresent = singersOnline.isNotEmpty() || albumsOnline.isNotEmpty()
    val landing = remember(generation, visibleTracks) { state.focused.coerceIn(-1, visibleTracks.lastIndex) }
    val nothing = result != null && request != null && searchHasNoResults(result, request.source, shelvesPresent)
    val hasNext = error.isNotEmpty() || nothing && !onlineRequest
    val hasGrid = result != null && !busy && !nothing && error.isEmpty()
    // 方向键只指向这一帧确实显示的入口。最近搜索仍由系统按位置选择。
    val below = when {
        request == null -> FocusRequester.Default
        hasNext -> nextFocus
        hasGrid -> listFocus
        else -> FocusRequester.Cancel
    }
    LaunchedEffect(showMembers, visibleTracks.size) {
        if (state.focused >= visibleTracks.size) state.focused = visibleTracks.lastIndex
    }
    LaunchedEffect(generation, result, error, busy) {
        if (busy || !waiting || !isCurrent()) return@LaunchedEffect
        val target = when {
            hasNext -> nextFocus
            !hasGrid -> scopeFocus // 在线也没搜到，下面只有说明
            onlineRequest && visibleTracks.isEmpty() && (hiddenMembers > 0 || result.more) -> toggleFocus
            else -> {
                grid.scrollToItem(if (landing < 0) 0 else lead + landing)
                listFocus
            }
        }
        withFrameNanos {}
        if (!waiting || !isCurrent()) return@LaunchedEffect
        // 懒列表的行要滚到视口、完成布局才能请求。请求返回 false 也得保留能继续按下的落点。
        val onScreen = target == listFocus && landing >= 0 &&
            grid.layoutInfo.visibleItemsInfo.any { it.key == rowKeys[landing] }
        if ((onScreen && resultFocus.take()) || focusFirst(target, scopeFocus)) waiting = false
    }
    LaunchedEffect(songFresh) {
        val index = songFresh?.let(rowKeys::indexOf) ?: return@LaunchedEffect
        if (index < 0 || !hasGrid) return@LaunchedEffect
        grid.scrollToItem(lead + index)
        withFrameNanos {}
        if (isCurrent()) focusFirst(songFreshFocus, listFocus, scopeFocus)
    }
    val gap = if (short) 8.dp else 12.dp
    val canScrollTop by remember { derivedStateOf { grid.firstVisibleItemIndex >= 3 } }
    BackHandler(canScrollTop) {
        scope.launch {
            grid.smoothScrollToTop()
            focusAfterFrame(inputFocus)
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = gutter), verticalArrangement = Arrangement.spacedBy(gap)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                TvInput(state.query, { state.query = it.take(100) }, "歌名、歌手、专辑",
                    Modifier.focusRequester(inputFocus).focusProperties { down = scopeFocus },
                    glyph = TvGlyph.Search, ime = ImeAction.Search) { submit() }
            }
            if (state.query.isNotEmpty()) GlyphButton("清空搜索", TvGlyph.Close, Modifier.focusProperties { down = scopeFocus }, size = TouchMin, icon = 18.dp) { clear() }
        }
        // 在哪里找：单独一行放在搜索框下面，从搜索框往下、从结果往上都先到这里
        Row(Modifier.hang().focusBleed().horizontalScroll(rememberScrollState()).padding(horizontal = FocusBleed),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.onFocusChanged { if (scopeFocused && !it.hasFocus) waiting = false; scopeFocused = it.hasFocus }.focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TvSearchSource.entries.forEach { source ->
                    TvButton(
                        source.label,
                        Modifier
                            .then(if (source == state.source) Modifier.focusRequester(scopeFocus) else Modifier)
                            .focusProperties { up = inputFocus; down = below },
                        selected = source == state.source,
                        glyph = if (source == TvSearchSource.Library) TvGlyph.Library else TvGlyph.Globe,
                    ) {
                        // 有字就直接去搜，没按输入法上的搜索也一样
                        if (state.query.isBlank()) state.source = source
                        else submit(source = source)
                    }
                }
            }
            if (state.source == TvSearchSource.Online || onlineRequest) {
                TvButton(
                    "显示会员歌曲",
                    Modifier
                        .focusRequester(toggleFocus)
                        .focusProperties { up = inputFocus; down = below }
                        .semantics { stateDescription = if (showMembers) "已打开" else "已关闭" },
                    selected = showMembers,
                    glyph = TvGlyph.Filter,
                ) { chooseMembers(!showMembers) }
            }
            val typed = state.query.trim()
            if (typed.isNotEmpty() && typed != request?.text) FitText(handText("选一个，按确认搜「$typed」", "点一个，搜「$typed」"), color = Muted, fontSize = 14.sp)
        }
        // 在线歌行尾的下载键：能下时才出现，按下后键上写这首到了哪一步
        var acquire by remember { mutableStateOf<TvAcquire?>(null) }
        var acquirePoll by remember { mutableStateOf(0) }
        val missed = remember { mutableStateMapOf<String, Boolean>() } // 没加进队列的，键上写「重试」
        val hasOnline = visibleTracks.any { it.id <= 0 } || shelvesPresent
        LaunchedEffect(nas, hasOnline, acquirePoll) {
            if (!hasOnline) return@LaunchedEffect
            var retries = 0
            while (true) {
                try {
                    acquire = withContext(Dispatchers.IO) { nas.acquire() }
                    retries = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (acquire == null && retries < 2) {
                        retries++
                        delay(2_000)
                        continue
                    }
                    return@LaunchedEffect
                }
                if (acquire?.tasks?.any { it.active } != true) return@LaunchedEffect
                delay(3_000)
            }
        }
        fun taskOf(t: NasTrack): TvAcquireTask? = acquire?.tasks?.let { tasks ->
            tasks.firstOrNull { t.online.isNotBlank() && it.key == t.online }
                ?: tasks.firstOrNull { it.title.equals(t.title, true) && it.artist.equals(t.artist, true) }
        }
        fun download(t: NasTrack) {
            val task = taskOf(t)
            if (task != null && task.status != "failed") return
            missed.remove(t.online)
            scope.launch {
                try {
                    val (_, a) = withContext(Dispatchers.IO) { nas.enqueueAcquire(t) }
                    acquire = a
                    acquirePoll++
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (e is TvHttpError && e.pairingRejected) revoked() else missed[t.online] = true }
            }
        }
        // 长按一首：收藏、加入歌单、转存到曲库；被会员开关隐藏后菜单也跟着收起
        LaunchedEffect(request, visibleTracks) {
            val current = acting
            if (current != null && request?.source == TvSearchSource.Online &&
                visibleTracks.none { searchSongKey(it) == searchSongKey(current) }) acting = null
        }
        acting?.let { t -> TvSongActions(nas, t, onDismiss = { acting = null }, changed = changed) }
        // 长按在线歌手/专辑卡片：打开、直接播放全部、或全部转存到曲库（与单曲行为对齐）
        var actingShelf by remember(generation) { mutableStateOf<OnlineShelf?>(null) }
        actingShelf?.let { shelf ->
            TvOnlineShelfActions(
                nas = nas,
                shelf = shelf,
                canAcquire = acquire?.let { it.on && it.ready } == true,
                onOpen = { actingShelf = null; open(shelf.collection) },
                shuffle = shuffle,
                onPlay = { queue ->
                    actingShelf = null
                    if (isCurrent()) {
                        playInOrder(queue.tracks, queue.startIndex)
                        context.showQueueSize(queue.total, queue.tracks.size)
                    }
                },
                onAcquired = { a -> acquire = a; acquirePoll++ },
                onDismiss = { actingShelf = null },
            )
        }
        val padPx = with(androidx.compose.ui.platform.LocalDensity.current) { 8.dp.toPx() }
        when {
            request == null -> SearchLanding(state.recent) { submit(it.text, it.source) }
            error.isNotEmpty() -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(error, color = Accent, fontSize = 16.sp)
                TvButton("再搜一次", Modifier.hang().focusRequester(nextFocus), primary = true) { submit(request.text, request.source) }
            }
            busy || result == null -> Text("正在${if (request.source == TvSearchSource.Online) "在线音源" else "曲库"}里找「${request.text}」…", color = Muted, fontSize = 16.sp)
            nothing -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (request.source == TvSearchSource.Library) "曲库里没有找到「${request.text}」" else "在线音源也没有找到「${request.text}」", color = Ink, fontSize = 20.sp)
                if (request.source == TvSearchSource.Library) TvButton("去在线音源找", Modifier.hang().focusRequester(nextFocus), primary = true) { submit(request.text, TvSearchSource.Online) }
            }
            // 从最上面一排往上，不管在左列还是右列都回到音源那一行；在线时右上就是会员开关
            else -> Box(Modifier.focusProperties {
                onExit = {
                    if (requestedFocusDirection == FocusDirection.Up && isCurrent()) {
                        (if (onlineRequest) toggleFocus else scopeFocus).take()
                    }
                }
            }.focusGroup()) {
            TvAnchorScrolling(keepInViewOnly = true, paddingPx = padPx) {
            val hint = handText("点开看歌曲与下载 · 菜单键快捷播放或全部转存", "点开看歌曲与下载 · 长按快捷播放或全部转存")
            LazyVerticalGrid(GridCells.Fixed(if (LocalCarFrame.current?.slim == true) 1 else 2), Modifier.fillMaxSize().focusRequester(listFocus).focusRestorer(), state = grid,
                contentPadding = PaddingValues(vertical = 4.dp, horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (shelves in listOf(state.artistsOnline, state.albumsOnline)) {
                    val shown = if (shelves.kind == "artist") singersOnline else albumsOnline
                    if (shown.isEmpty()) continue
                    item(span = { GridItemSpan(maxLineSpan) }, contentType = "head") {
                        SearchHeading(
                            if (shelves.kind == "artist") "歌手" else "专辑",
                            listOfNotNull(
                                if (shelves.total > 0) "共 ${shelves.total} ${if (shelves.kind == "artist") "位" else "张"}" else null,
                                hint,
                            ).joinToString(" · "),
                        )
                    }
                    item(span = { GridItemSpan(maxLineSpan) }, contentType = "shelf_row") {
                        TvAnchorScrolling(keepInViewOnly = true, paddingPx = padPx) {
                            LazyRow(Modifier.focusBleed(), horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(vertical = 9.dp, horizontal = FocusBleed)) {
                                keyedItemsIndexed(shown, key = { _, it -> "o/${it.list}" }) { i, it ->
                                    OnlineShelfCard(nas, it, short, if (fresh == shelves.kind to i) Modifier.focusRequester(freshFocus) else Modifier, hold = { actingShelf = it }) { open(it.collection) }
                                }
                                if (shelves.more) item(key = "o/${shelves.kind}/more") { MoreCard(short, shelves.busy, { on -> if (on) moreFocused = shelves.kind else if (moreFocused == shelves.kind) moreFocused = "" }) { more(shelves) } }
                            }
                        }
                    }
                }
                if (artists.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }, contentType = "head") { SearchHeading("歌手") }
                    item(span = { GridItemSpan(maxLineSpan) }, contentType = "shelf_row") {
                        TvAnchorScrolling(keepInViewOnly = true, paddingPx = padPx) {
                            LazyRow(Modifier.focusBleed(), horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(vertical = 9.dp, horizontal = FocusBleed)) {
                                keyedItems(artists, key = { "a/${it.name}" }) { SearchCollection(nas, it, round = true, short = short) { open(it) } }
                            }
                        }
                    }
                }
                if (albums.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }, contentType = "head") { SearchHeading("专辑") }
                    item(span = { GridItemSpan(maxLineSpan) }, contentType = "shelf_row") {
                        TvAnchorScrolling(keepInViewOnly = true, paddingPx = padPx) {
                            LazyRow(Modifier.focusBleed(), horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(vertical = 9.dp, horizontal = FocusBleed)) {
                                keyedItems(albums, key = { "b/${it.id}" }) { SearchCollection(nas, it, round = false, short = short) { open(it) } }
                            }
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }, contentType = "head") {
                    val count = if (request.source == TvSearchSource.Library) {
                        if (rawTracks.size == 50) "50+" else rawTracks.size.toString()
                    } else {
                        "${visibleTracks.size}${if (result.more) "+" else ""}"
                    }
                    val notes = buildList {
                        if (hiddenMembers > 0) add("已隐藏 $hiddenMembers 首会员歌曲")
                        if (result.unavailable.isNotEmpty()) add("${result.unavailable.joinToString("、", transform = { tvSourceName(it) })}这次没有回应")
                    }
                    SearchHeading("歌曲  $count", notes.joinToString(" · "))
                }
                if (onlineRequest && visibleTracks.isEmpty() && hiddenMembers > 0) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "songs_hidden_members", contentType = "hidden_members") {
                        HiddenMembersRow(hiddenMembers) { chooseMembers(true) }
                    }
                }
                keyedItemsIndexed(
                    visibleTracks,
                    key = { index, _ -> rowKeys[index] },
                    contentType = { _, _ -> "search_hit" },
                ) { index, track ->
                    val canGet = track.id <= 0 && acquire?.let { it.on && it.ready } == true
                    val task = if (track.id <= 0) taskOf(track) else null
                    val key = when {
                        missed[track.online] == true -> AcquireHint.Retry
                        task != null -> task.hint
                        canGet -> AcquireHint.Available
                        else -> null
                    }
                    SearchHit(nas, track, Modifier
                        .then(if (index == landing) Modifier.focusRequester(resultFocus) else Modifier)
                        .then(if (songFresh == rowKeys[index]) Modifier.focusRequester(songFreshFocus) else Modifier)
                        .onFocusChanged { if (it.isFocused && isCurrent()) state.focused = index }, hold = { acting = track },
                        download = key, onDownload = { download(track) }) {
                        if (isCurrent() && !track.restricted) { state.focused = index; playOne(track) }
                    }
                }
                if (onlineRequest && result.more) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "songs_more", contentType = "songs_more") {
                        SearchMoreRow(
                            busy = state.paging,
                            note = state.pageError,
                            modifier = Modifier.onFocusChanged { songsMoreFocused = it.isFocused },
                        ) { loadMoreSongs() }
                    }
                }
            }
            }
            }
        }
    }
}

@Composable
private fun SearchHeading(title: String, note: String = "") {
    Row(Modifier.padding(top = 6.dp, bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        if (note.isNotEmpty()) Text(note, color = Muted, fontSize = 12.sp)
    }
}

/** 在线结果全是会员歌被隐藏时：说明还在，且这里本身也能打开开关，不误报无结果。 */
@Composable
private fun HiddenMembersRow(hidden: Int, onShow: () -> Unit) {
    FerryTile(Modifier.fillMaxWidth(), onClick = onShow) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            StageIcon(TvGlyph.Lock, Modifier.size(18.dp), Accent)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FitText("已隐藏 $hidden 首会员歌曲", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                FitText("按确认打开「显示会员歌曲」；会员歌曲仍不能直接播放", color = Muted, fontSize = 12.sp)
            }
            StageIcon(TvGlyph.ChevronRight, Modifier.size(14.dp), Muted)
        }
    }
}

/** 在线歌曲列表末尾的「加载更多」，按原始分页游标继续；下一页全是隐藏会员歌也可以继续翻。 */
@Composable
private fun SearchMoreRow(busy: Boolean, note: String, modifier: Modifier = Modifier, load: () -> Unit) {
    FerryTile(modifier.fillMaxWidth(), onClick = load, enabled = !busy) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            StageIcon(TvGlyph.ChevronRight, Modifier.size(16.dp), if (busy) Muted else Ink)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FitText(if (busy) "正在加载…" else "加载更多", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                if (!busy) {
                    if (note.isNotBlank()) FitText("$note · 按确认重试", color = Accent, fontSize = 12.sp)
                    else FitText("继续看后面的在线结果", color = Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun SearchLanding(recent: List<TvSearchRequest>, again: (TvSearchRequest) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("先在曲库里找，没有的再选「在线音源」", color = Muted, fontSize = 15.sp)
        if (recent.isNotEmpty()) {
            Text("最近搜过", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            LazyRow(Modifier.hang().focusBleed(), horizontalArrangement = Arrangement.spacedBy(9.dp), contentPadding = PaddingValues(horizontal = FocusBleed)) {
                keyedItems(recent, key = { "${it.source}/${it.text}" }) { entry ->
                    TvButton(
                        label = "${entry.text.take(16)}${if (entry.source == TvSearchSource.Online) " · 在线" else ""}",
                        glyph = TvGlyph.Search,
                    ) { again(entry) }
                }
            }
        }
    }
}

@Composable
private fun SearchCollection(nas: NasConnection, item: Collection, round: Boolean, short: Boolean, open: () -> Unit) {
    val bitmap = rememberArtwork(nas, item.cover)
    val (focused, light) = rememberFocusLight()
    val side = if (short) 84.dp else 112.dp
    val artShape = if (round) CircleShape else RoundedCornerShape(10.dp)
    Surface(onClick = open, modifier = Modifier.tapToClick(onClick = open).width(side + 12.dp).onFocusChanged { light(it.isFocused) },
        shape = ClickableSurfaceDefaults.shape(OpenShape),
        colors = clearSurfaceColors(),
        border = clearSurfaceBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .99f)) {
        Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(side).coverFocus(focused, artShape).clip(artShape)) {
                FerryCover(item.title, bitmap, Modifier.fillMaxSize(), radius = 0)
            }
            FitText(item.title, color = if (focused) Ink else Ink.copy(alpha = .90f), fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (!round && item.artist.isNotBlank()) FitText(item.artist, color = Muted, fontSize = 11.sp)
        }
    }
}

private fun searchCollections(query: String, tracks: List<NasTrack>): List<Collection> {
    fun String.normalized() = lowercase().filterNot(Char::isWhitespace)
    val term = query.normalized()
    val artists = tracks.flatMap { t -> singers(t.artist)
        .filter { it.normalized().contains(term) }.map { Collection(it, "artist", name = it, cover = t.cover) } }
        .distinctBy { it.title.normalized() }.take(3)
    val albums = tracks.filter { it.albumId.isNotBlank() && it.album.normalized().contains(term) }
        .distinctBy { it.albumId }.take(4).map { Collection(it.album, "album", it.albumId, artist = it.artist, cover = it.cover) }
    return artists + albums
}

/** 自己加的音乐服务器的名字，最近一次从 NAS 读到的；读到新的，用到它的地方跟着重画。 */
internal var tvLabels: Map<String, String> by mutableStateOf(emptyMap())

/** 搜到的歌都画封面；出自哪家在右侧用来源图标加名字标出。 */
@Composable
private fun ResultArtwork(nas: NasConnection, track: NasTrack, modifier: Modifier) {
    FerryCover(track.title, rememberSongArt(nas, track.cover, track.title, track.artist, track.album), modifier, radius = 8)
}

@Composable
private fun SearchHit(nas: NasConnection, track: NasTrack, modifier: Modifier, hold: () -> Unit,
                      download: AcquireHint? = null, onDownload: () -> Unit = {}, open: () -> Unit) {
    val narrow = LocalCarFrame.current?.narrow == true
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            FerryTile(modifier.weight(1f), quiet = true, onLongClick = hold, onClick = open) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    ResultArtwork(nas, track, Modifier.size(36.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        FitText(track.title + if (track.also.isBlank()) "" else "（${track.also}）", color = Ink.copy(alpha = if (track.restricted) .68f else 1f), fontSize = 16.sp, fontWeight = FontWeight.Medium)
                        FitText(listOf(track.artist.ifBlank { "没有歌手信息" }, track.album, if (track.dead.isNotEmpty()) "放不了" else if (track.memberOnly) "要会员" else track.note)
                            .filter { it.isNotBlank() }.joinToString(" · "), color = Muted, fontSize = 12.sp)
                    }
                    MvTag(track.id)
                    // 曲库和在线分开搜：曲库结果不用再标，在线歌写出自哪家
                    TrackOrigin(track, Modifier.widthIn(max = if (narrow) 76.dp else 150.dp), mixed = false)
                    if (!narrow && track.duration > 0) Text(clock(track.duration), color = Muted, fontSize = 12.sp)
                    StageIcon(if (track.restricted) TvGlyph.Lock else TvGlyph.Play, Modifier.size(14.dp), if (track.restricted) Accent else Teal)
                }
            }
            // 转存到曲库 + 更多操作（遥控器往右一按直达，或直接按菜单键）
            if (download != null) AcquireRowAction(download, onDownload)
            RowActionIcon(
                label = "更多操作",
                glyph = TvGlyph.More,
                tint = Ink.copy(alpha = 0.72f),
                onClick = hold,
            )
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(0.75.dp).background(Color.White.copy(alpha = .07f)))
    }
}

/** 在线搜到的歌手、专辑卡片：点开进列表，长按可直接播放或整张转存到曲库。 */
@Composable
private fun OnlineShelfCard(nas: NasConnection, shelf: OnlineShelf, short: Boolean, modifier: Modifier = Modifier, hold: () -> Unit, open: () -> Unit) {
    val bitmap = rememberArtwork(nas, shelf.cover)
    val (focused, light) = rememberFocusLight()
    val side = if (short) 84.dp else 112.dp
    val artist = shelf.kind == "artist"
    val artShape = if (artist) CircleShape else RoundedCornerShape(10.dp)
    Surface(onClick = open, onLongClick = hold, modifier = modifier.tapToClick(onLongClick = hold, onClick = open).onMenuKey(hold).width(side + 12.dp).onFocusChanged { light(it.isFocused) },
        shape = ClickableSurfaceDefaults.shape(OpenShape),
        colors = clearSurfaceColors(),
        border = clearSurfaceBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .99f)) {
        Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(side).coverFocus(focused, artShape).clip(artShape)) {
                FerryCover(shelf.name, bitmap, Modifier.fillMaxSize(), radius = 0)
            }
            FitText(shelf.name, color = if (focused) Ink else Ink.copy(alpha = .90f), fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (!artist && shelf.artist.isNotBlank()) FitText(shelf.artist, color = Muted, fontSize = 11.sp)
            val year = if (shelf.released > 0) java.util.Calendar.getInstance().apply { timeInMillis = shelf.released }.get(java.util.Calendar.YEAR).toString() else ""
            SourceTag(shelf.source, shelf.origin, size = 13.dp, text = 11.sp)
            val facts = listOf(if (shelf.songs > 0) "${shelf.songs} 首" else "", if (artist) "" else year).filter { it.isNotBlank() }.joinToString("  ")
            if (facts.isNotEmpty()) FitText(facts, color = Muted, fontSize = 11.sp)
        }
    }
}

/** 长按在线歌手/专辑卡片弹出的快捷操作：打开列表、直接播放全部、整张转存到曲库。 */
@Composable
private fun TvOnlineShelfActions(
    nas: NasConnection,
    shelf: OnlineShelf,
    canAcquire: Boolean,
    onOpen: () -> Unit,
    shuffle: () -> Boolean,
    onPlay: (ListeningQueue) -> Unit,
    onAcquired: (TvAcquire) -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) { CarScaled {
        val first = remember { FocusRequester() }
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var said by remember { mutableStateOf("") }
        LaunchedEffect(Unit) { withFrameNanos {}; runCatching { first.requestFocus() } }
        GlassScrim(onDismiss) {
            val shape = RoundedCornerShape(24.dp)
            Column(
                Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth(panelPart(.50f))
                    .glass(shape).carPanel()
                    .padding(horizontal = 26.dp, vertical = 22.dp).carScroll(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    FitText(shelf.name, color = Ink, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                    FitText(
                        listOf(
                            if (shelf.kind == "artist") "在线歌手" else "在线专辑",
                            shelf.artist.takeIf { shelf.kind != "artist" }.orEmpty(),
                            tvSourceName(shelf.source, shelf.origin),
                            if (shelf.songs > 0) "${shelf.songs} 首" else "",
                        ).filter { it.isNotBlank() }.joinToString(" · "),
                        color = Muted,
                        fontSize = 13.5.sp,
                    )
                }
                FerryTile(Modifier.fillMaxWidth().focusRequester(first), enabled = !busy, onClick = onOpen) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 11.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        StageIcon(TvGlyph.Queue, Modifier.size(18.dp), Ink)
                        FitText("打开歌曲列表", Modifier.weight(1f), color = Ink, fontSize = 17.sp)
                    }
                }
                FerryTile(Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                    busy = true; said = ""
                    scope.launch {
                        try {
                            val queue = nas.listeningQueue(shelf.collection, selection = TvSelection(shuffle = shuffle(), restart = true))
                            if (queue.tracks.isEmpty()) said = "里面没有可播放的歌曲" else onPlay(queue)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { said = e.tvMessage("暂时取不到歌曲") }
                        finally { busy = false }
                    }
                }) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 11.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        StageIcon(TvGlyph.Play, Modifier.size(18.dp), Ink)
                        FitText("直接播放全部", Modifier.weight(1f), color = Ink, fontSize = 17.sp)
                    }
                }
                if (canAcquire) {
                    FerryTile(Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                        busy = true; said = ""
                        scope.launch {
                            try {
                                val tracks = withContext(Dispatchers.IO) { nas.listeningQueue(shelf.collection).tracks }
                                val online = tracks.filter { it.id <= 0 }
                                if (online.isEmpty()) {
                                    said = "里面没有可转存的在线歌曲"
                                } else {
                                    val result = runInterruptible(Dispatchers.IO) { nas.enqueueAcquireBatch(online) }
                                    onAcquired(result.overview)
                                    said = result.message
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { said = e.tvMessage("暂时无法转存") }
                            finally { busy = false }
                        }
                    }) {
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 11.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            StageIcon(TvGlyph.Download, Modifier.size(18.dp), Teal)
                            FitText("全部转存到曲库", Modifier.weight(1f), color = Ink, fontSize = 17.sp)
                        }
                    }
                }
                FerryTile(Modifier.fillMaxWidth(), onClick = onDismiss) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 11.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        StageIcon(TvGlyph.Close, Modifier.size(18.dp), Ink)
                        FitText("关闭", Modifier.weight(1f), color = Ink, fontSize = 17.sp)
                    }
                }
                if (said.isNotBlank() || busy) Text(if (busy) "正在处理…" else said, color = if (busy) Muted else Ink, fontSize = 14.sp)
            }
        }
    } }
}

/** 一排最后的「加载更多」：按下接着要下一页，和网页的加载更多一样。 */
@Composable
private fun MoreCard(short: Boolean, busy: Boolean, onFocus: (Boolean) -> Unit, load: () -> Unit) {
    val side = if (short) 84.dp else 112.dp
    val (focused, light) = rememberFocusLight()
    Surface(onClick = load, modifier = Modifier.tapToClick(onClick = load).width(side + 12.dp).onFocusChanged { light(it.isFocused); onFocus(it.isFocused) },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = clearSurfaceColors(),
        border = clearSurfaceBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = .99f)) {
        Box(Modifier.padding(6.dp).height(side), contentAlignment = Alignment.Center) {
            Box(Modifier.height(36.dp).lightMark(focused).padding(horizontal = 11.dp), contentAlignment = Alignment.Center) {
                Text(if (busy) "正在加载…" else "加载更多", color = if (focused) Ink else Ink.copy(alpha = .74f), fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
            }
        }
    }
}

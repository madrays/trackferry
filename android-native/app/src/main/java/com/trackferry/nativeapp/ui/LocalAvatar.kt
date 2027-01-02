package com.trackferry.nativeapp.ui

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.core.BrandCatalog
import com.trackferry.nativeapp.data.LocalAvatar
import com.trackferry.nativeapp.data.localOwner
import com.trackferry.nativeapp.design.*
import com.trackferry.nativeapp.model.ClientMeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun AccountAvatar(app: TrackFerryApp, me: ClientMeInfo, content: @Composable () -> Unit) {
    val owner = me.localOwner()
    if (owner == null) { content(); return }
    key(owner) {
        val revision by app.avatars.revision.collectAsState()
        val avatar by produceState<LocalAvatar?>(null, revision) {
            value = withContext(Dispatchers.IO) { app.avatars.read(owner) }
        }
        var editing by remember { mutableStateOf(false) }
        val layout = DesignTokens.Layout
        Row(Modifier.fillMaxWidth().spec("account.avatar").clickable { editing = true },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(layout.spaceLgDp)) {
            Box(Modifier.size(layout.trackCoverSizeDp).clip(CircleShape).glass(LocalPalette.current, GlassLayer.Control),
                contentAlignment = Alignment.Center) {
                val photo = avatar?.picture
                val preset = avatar?.preset
                when {
                    photo != null -> Image(photo.asImageBitmap(), null, Modifier.fillMaxSize())
                    preset != null -> Image(painterResource(BrandCatalog.specOf(preset).markRes), null, Modifier.fillMaxSize().padding(layout.spaceXsDp))
                    else -> Text(me.displayName.ifBlank { "我" }.let { it.substring(0, it.offsetByCodePoints(0, 1)) },
                        color = LocalPalette.current.stone, fontSize = DesignTokens.TypeSize.sheetTitle, fontWeight = FontWeight.SemiBold)
                }
            }
            Box(Modifier.weight(1f)) { content() }
            Text("本机头像", color = LocalPalette.current.stone, fontSize = DesignTokens.TypeSize.caption,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (editing) AvatarPicker(app, owner, avatar) { editing = false }
    }
}

@Composable
private fun AvatarPicker(app: TrackFerryApp, owner: String, avatar: LocalAvatar?, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val session = remember { app.networkRepository.ListSession() }
    var source by remember { mutableStateOf<Bitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            playbackResult { block() }.onFailure { error = "头像处理失败，请重试" }
            busy = false
        }
    }
    fun save(next: () -> LocalAvatar?) = run {
        withContext(Dispatchers.IO) {
            app.avatars.save(owner, next()) { session.current() && app.currentMe.value.localOwner() == owner }
        }
        close()
    }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) run {
            val request = ImageRequest.Builder(app).data(uri).size(1024).scale(Scale.FIT).allowHardware(false)
                .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()
            source = (app.imageLoader.execute(request) as? SuccessResult)?.drawable?.toBitmap() ?: error("无法读图")
        }
    }
    val layout = DesignTokens.Layout
    val palette = LocalPalette.current
    val photo = source
    UpdateDialog(if (photo == null) "本机头像" else "裁剪头像", { if (!busy) close() }) {
        if (photo == null) {
            Column(Modifier.fillMaxWidth().spec("account.choices"), verticalArrangement = Arrangement.spacedBy(layout.spaceMdDp)) {
                BrandCatalog.presets.chunked(4).forEach { items ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        items.forEach { item ->
                            val selected = item.id == avatar?.preset
                            Image(painterResource(item.markRes), item.name,
                                Modifier.size(layout.trackCoverSizeDp).clip(CircleShape)
                                    .glass(palette, if (selected) GlassLayer.Selected else GlassLayer.Control)
                                    .border(DesignTokens.Glass.borderWidth, if (selected) palette.stone else palette.line, CircleShape)
                                    .clickable(enabled = !busy) { save { LocalAvatar(preset = item.id) } }
                                    .padding(layout.spaceXsDp))
                        }
                    }
                }
            }
            ListenOption("从相册选取", enabled = !busy) { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
            if (avatar != null) ListenOption("恢复默认头像", enabled = !busy) { save { null } }
        } else {
            var crop by remember(photo) { mutableStateOf(AvatarCrop(photo.width, photo.height)) }
            val bitmap = remember(photo) { photo.asImageBitmap() }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(layout.listCoverDp).clip(CircleShape).spec("account.crop").pointerInput(photo, busy) {
                    if (!busy) detectTransformGestures { _, pan, zoom, _ -> crop = crop.move(pan, size.width, zoom) }
                }) {
                    val rect = crop.rect()
                    drawImage(bitmap, IntOffset(rect.left, rect.top), IntSize(rect.width(), rect.height()),
                        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
                }
            }
            TfSlider(crop.zoom, { crop = crop.move(Offset.Zero, 1, it / crop.zoom) }, valueRange = 1f..4f, label = "头像缩放", enabled = !busy)
            ListenOption("使用这张头像", enabled = !busy) { save { LocalAvatar(picture = crop.render(photo)) } }
            ListenOption("重新选择", enabled = !busy) { source = null }
        }
        if (busy) PlaybackSpinner()
        error?.let { QueueNote(it, true) }
    }
}

internal data class AvatarCrop(val width: Int, val height: Int, val zoom: Float = 1f,
    val x: Float = width / 2f, val y: Float = height / 2f) {
    private val side get() = (minOf(width, height) / zoom).roundToInt().coerceAtLeast(1)
    fun move(pan: Offset, view: Int, scale: Float): AvatarCrop {
        val next = copy(zoom = (zoom * scale).coerceIn(1f, 4f))
        val half = next.side / 2f
        return next.copy(x = (x - pan.x * side / view).coerceIn(half, width - half),
            y = (y - pan.y * side / view).coerceIn(half, height - half))
    }
    fun rect(): Rect {
        val left = (x - side / 2f).roundToInt()
        val top = (y - side / 2f).roundToInt()
        return Rect(left, top, left + side, top + side)
    }
    fun render(photo: Bitmap): Bitmap {
        val region = rect()
        val piece = Bitmap.createBitmap(photo, region.left, region.top, side, side)
        return Bitmap.createScaledBitmap(piece, 256, 256, true)
    }
}

@file:Suppress("DEPRECATION")

package com.trackferry.nativeapp.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.HandlerThread
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.DiscoveredServer
import com.trackferry.nativeapp.network.ServerAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 配对码只用于在本轮发现列表里查地址。绝不把其中的令牌或另附的地址交给登录页。 */
internal fun scannedAddress(raw: String, found: List<DiscoveredServer>): String? {
    val text = raw.trim()
    if (text.startsWith("trackferry://pair?", true)) {
        val pair = ("https://pair?" + text.substringAfter('?')).toHttpUrlOrNull() ?: return null
        val id = pair.queryParameterValues("server_id").singleOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return found.singleOrNull { it.serverId == id }?.baseUrl
    }
    val address = text.substringBefore('#').substringBefore('?').trimEnd('/')
    if (address.isBlank() || address.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
    if (!address.contains("://") && !address.substringBefore('/').any { it == '.' || it == ':' }) return null
    val url = ServerAddress.candidates(address).firstOrNull()?.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    return address
}

internal fun decodeAddressQr(frame: ByteArray, width: Int, height: Int): String? {
    val side = minOf(width, height)
    val source = PlanarYUVLuminanceSource(frame, width, height, (width - side) / 2, (height - side) / 2, side, side, false)
    return try { QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text }
    catch (_: ReaderException) { null }
}

@Composable
internal fun ScanAddress(found: List<DiscoveredServer>, enabled: Boolean, fill: (String) -> Unit, error: (String) -> Unit) {
    val context = LocalContext.current
    var scanning by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) scanning = true else error("相机未授权，可手动填写地址")
    }
    Box(Modifier.spec("connect.scan")) {
        QueueTool("扫码填入", enabled = enabled) {
            if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scanning = true
            else permission.launch(Manifest.permission.CAMERA)
        }
    }
    if (!scanning || !enabled) return
    val resumed by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val receive by rememberUpdatedState<(String?) -> Unit> { raw ->
        if (scanning) {
            scanning = false
            val address = raw?.let { scannedAddress(it, found) }
            when {
                raw == null -> error("相机不可用，请手动填写地址")
                address != null -> fill(address)
                raw.startsWith("trackferry://pair?") -> error("未在附近找到这台服务端")
                else -> error("未识别到服务端地址")
            }
        }
    }
    UpdateDialog("扫码填入地址", { scanning = false }) {
        if (resumed.isAtLeast(Lifecycle.State.RESUMED)) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(DesignTokens.Layout.chipRadiusDp)),
                factory = { QrPreview(it) { raw -> receive(raw) } },
                onRelease = { it.close() },
            )
        }
        ListenOption("取消") { scanning = false }
    }
}

// 相机回调和识别在同一工作线程，每次只取一帧，退出时释放相机，不落盘。
private class QrPreview(context: android.content.Context, val result: (String?) -> Unit) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private val worker = HandlerThread("QrPreview").apply { start() }
    private val cameraThread = Handler(worker.looper)
    private var camera: Camera? = null
    @Volatile private var closed = false
    init { surfaceTextureListener = this }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        val rotation = (display?.rotation ?: 0) * 90
        cameraThread.post {
            if (closed) return@post
            try {
                val info = Camera.CameraInfo()
                val id = (0 until Camera.getNumberOfCameras()).firstOrNull {
                    Camera.getCameraInfo(it, info)
                    info.facing == Camera.CameraInfo.CAMERA_FACING_BACK
                } ?: 0
                Camera.getCameraInfo(id, info)
                val device = Camera.open(id)
                camera = device
                val angle = if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK)
                    (info.orientation - rotation + 360) % 360 else (360 - (info.orientation + rotation) % 360) % 360
                device.setDisplayOrientation(angle)
                val params = device.parameters
                val size = params.supportedPreviewSizes.minBy { kotlin.math.abs(maxOf(it.width, it.height) - 1280) }
                params.setPreviewSize(size.width, size.height)
                params.previewFormat = android.graphics.ImageFormat.NV21
                if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in params.supportedFocusModes)
                    params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                device.parameters = params
                val ratio = if (angle % 180 == 0) size.width.toFloat() / size.height else size.height.toFloat() / size.width
                post { setTransform(Matrix().apply { setScale(maxOf(1f, ratio), maxOf(1f, 1f / ratio), width / 2f, height / 2f) }) }
                device.setPreviewTexture(surface)
                device.startPreview()
                device.setOneShotPreviewCallback(object : Camera.PreviewCallback {
                    override fun onPreviewFrame(data: ByteArray?, source: Camera) {
                        if (closed) return
                        val raw = data?.let { decodeAddressQr(it, size.width, size.height) }
                        if (raw != null) finish(raw)
                        else cameraThread.postDelayed({ if (!closed) try { source.setOneShotPreviewCallback(this) } catch (_: RuntimeException) { finish(null) } }, 100L)
                    }
                })
                device.setErrorCallback { _, _ -> finish(null) }
            } catch (_: Exception) { finish(null) }
        }
    }

    private fun finish(raw: String?) { post { if (!closed) result(raw) } }
    fun close() {
        if (closed) return
        closed = true
        cameraThread.post {
            camera?.release()
            camera = null
            worker.quitSafely()
        }
    }
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { close(); return true }
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
}

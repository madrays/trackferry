package com.trackferry.nativeapp.stage

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.player.PlaybackStore
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.design.LocalPalette

@Composable
internal fun PlayerSpectrum(store: PlaybackStore, track: Track, modifier: Modifier) {
    LaunchedEffect(store, track.id) { store.watchSpectrum() }
    val frame = store.spectrum.collectAsState()
    SpectrumOverlay({ frame.value }, track.artwork.accent, modifier)
}

@Composable
internal fun SpectrumOverlay(frame: () -> FloatArray, accent: Color, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(DesignTokens.Layout.space4xlDp).spec("home.spectrum"),
    ) {
        val bands = frame()
        if (bands.isEmpty()) return@Canvas
        val count = bands.size
        val gap = minOf(DesignTokens.Layout.space2xsDp.toPx(), size.width / (2 * count))
        val barWidth = (size.width - gap * (count - 1)) / count
        val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
        val brush = Brush.verticalGradient(
            colors = listOf(lerp(palette.stone, accent, 0.45f).copy(alpha = 0.78f), palette.ink2.copy(alpha = 0.38f)),
        )
        for (i in 0 until count) {
            val v = bands[i].coerceIn(0f, 1f)
            if (v <= 0.05f) continue
            val h = size.height * v
            val x = i * (barWidth + gap)
            drawRoundRect(
                brush = brush,
                topLeft = Offset(x, size.height - h),
                size = Size(barWidth, h),
                cornerRadius = radius,
            )
        }
    }
}

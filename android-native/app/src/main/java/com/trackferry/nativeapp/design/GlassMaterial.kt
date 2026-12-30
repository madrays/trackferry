package com.trackferry.nativeapp.design

import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.lerp

/** 窗口和原图自己铺底。页面内只着色，只有浮在其他内容上的面需要判断背后能否读到字。 */
internal enum class GlassLayer {
    Card, Inset, Field, Track, Thumb,
    Control, Selected, Primary, Inverse, Danger, Warning, Disabled, Quiet,
    Floating, Sheet, Notice, Error,
}

@Immutable
internal data class GlassColors(val top: Color, val bottom: Color)

internal fun TrackFerryPalette.actionInk(): Color = if (isDark) stone else stoneDeep
internal fun TrackFerryPalette.errorInk(): Color = lerp(bad, ink, if (isDark) 0.33f else 0.57f)

/**
 * 两端色都来自当前主题。嵌套时避免再压一层整张卡片的白或黑。
 * 浅色主题的主按钮从较深的强调色取色，给浅色字留出反差。
 */
internal fun TrackFerryPalette.glassColors(layer: GlassLayer, blurred: Boolean = false): GlassColors {
    fun stops(a: Color, b: Color, top: Float, bottom: Float) =
        GlassColors(a.copy(alpha = top), b.copy(alpha = bottom))
    return when (layer) {
        GlassLayer.Card -> if (isDark) stops(elevated2, panel, 0.48f, 0.28f)
            else stops(elevated, elevated2, 0.55f, 0.29f)
        GlassLayer.Inset -> if (isDark) stops(ink, ink, 0.068f, 0.037f)
            else stops(ink, ink, 0.052f, 0.028f)
        GlassLayer.Field -> if (isDark) stops(bg, glassFill, 0.39f, 0.23f)
            else stops(elevated, elevated, 0.51f, 0.32f)
        GlassLayer.Track -> if (isDark) stops(bg, bg, 0.37f, 0.22f)
            else stops(ink, ink, 0.10f, 0.068f)
        GlassLayer.Thumb -> if (isDark) stops(glassTopHighlight, ink, 0.21f, 0.125f)
            else stops(glassTopHighlight, elevated, 0.79f, 0.53f)
        GlassLayer.Control -> if (isDark) stops(inkBright, ink, 0.128f, 0.073f)
            else stops(ink, ink, 0.062f, 0.093f)
        GlassLayer.Selected -> stops(stoneHi, stone, if (isDark) 0.21f else 0.16f, 0.105f)
        GlassLayer.Primary -> if (isDark) stops(stoneHi, stone, 0.94f, 0.84f)
            else stops(stoneHi, stoneDeep, 0.95f, 0.89f)
        GlassLayer.Inverse -> stops(inkBright, ink, 0.91f, 0.81f)
        GlassLayer.Danger -> {
            val shade = if (isDark) inkInv else ink
            stops(lerp(danger, shade, 0.19f), lerp(danger, shade, 0.31f), 0.92f, 0.87f)
        }
        GlassLayer.Warning -> stops(bad, danger, 0.135f, 0.072f)
        GlassLayer.Disabled -> stops(ink, ink, 0.055f, 0.032f)
        GlassLayer.Quiet -> GlassColors(Color.Transparent, Color.Transparent)
        GlassLayer.Floating -> if (blurred) stops(if (isDark) glassFill else waterTop, sheetSolid, 0.67f, 0.60f)
            else stops(if (isDark) elevated2 else waterTop, sheetSolid, 0.80f, 0.70f)
        GlassLayer.Sheet, GlassLayer.Notice, GlassLayer.Error -> {
            // 无采样的菜单可能直接浮在长列表上，提示条还可能跨越视频。遮字由这一层负责。
            val dense = layer != GlassLayer.Sheet
            val top = lerp(elevated, waterTop, if (isDark || dense) 0.31f else 0.68f)
            val bottom = lerp(sheetSolid, if (isDark || dense) waterBot else waterTop, 0.34f)
            if (!blurred && !dense) {
                // 无法采样时，直接透出下层文字会与菜单重叠。用主题色保留深浅变化。
                val tint = if (isDark) waterBot else stoneDeep
                return stops(lerp(top, tint, 0.035f), lerp(bottom, tint, 0.065f), 0.98f, 0.975f)
            }
            val a = when {
                !blurred -> 0.91f
                isDark -> 0.70f
                dense -> 0.76f
                else -> 0.72f
            }
            val b = if (blurred) a + 0.065f else 0.94f
            if (layer == GlassLayer.Error) stops(lerp(top, danger, 0.12f), lerp(bottom, bad, 0.075f), a, b)
            else stops(top, bottom, a, b)
        }
    }
}

/** 用于裁切过的按钮、列表项和面板。仅在尺寸或材质改变时准备画笔，不创建采样源或图层。 */
internal fun Modifier.glass(
    palette: TrackFerryPalette,
    layer: GlassLayer,
    shape: Shape? = null,
    blurred: Boolean = false,
): Modifier {
    if (layer == GlassLayer.Quiet) return this
    return glass(palette.glassColors(layer, blurred), shape)
}

internal fun Modifier.glass(colors: GlassColors, shape: Shape? = null): Modifier =
    drawWithCache {
        val paint = Brush.linearGradient(
            colors = listOf(colors.top, colors.bottom),
            start = Offset(size.width * 0.42f, 0f),
            end = Offset(size.width * 0.58f, size.height.coerceAtLeast(1f)),
        )
        val outline = shape?.createOutline(size, layoutDirection, this)
        onDrawBehind {
            if (outline == null) drawRect(brush = paint) else drawOutline(outline, brush = paint)
        }
    }

@Composable
internal fun glassCheckboxColors() = with(LocalPalette.current) {
    CheckboxDefaults.colors(
        checkedColor = actionInk(), uncheckedColor = ink2, checkmarkColor = inkOnStone,
        disabledCheckedColor = stone.copy(alpha = 0.45f), disabledUncheckedColor = line,
    )
}

@Composable
internal fun glassTextFieldColors() = with(LocalPalette.current) {
    val well = glassColors(GlassLayer.Field)
    OutlinedTextFieldDefaults.colors(
        focusedContainerColor = well.top,
        unfocusedContainerColor = well.bottom,
        disabledContainerColor = glassColors(GlassLayer.Disabled).top,
        focusedBorderColor = actionInk(),
        unfocusedBorderColor = line,
        disabledBorderColor = lineSoft,
        focusedTextColor = inkBright,
        unfocusedTextColor = ink,
        disabledTextColor = ink3,
        focusedLabelColor = actionInk(),
        unfocusedLabelColor = ink2,
        disabledLabelColor = ink3,
        focusedPlaceholderColor = ink2,
        unfocusedPlaceholderColor = ink2,
        disabledPlaceholderColor = ink3,
        cursorColor = actionInk(),
    )
}

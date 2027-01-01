package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import com.trackferry.nativeapp.design.GlassLayer
import com.trackferry.nativeapp.design.glass
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LocalPalette

/** 同一行的小按钮和输入框共用可见高度。触区单独留足，不给底色加外边距。 */
internal val controlHeight = DesignTokens.Layout.chipHeightDp - DesignTokens.Layout.spaceXsDp * 2
internal val touchSize = DesignTokens.Layout.trackCoverSizeDp

internal fun Modifier.compactAction(enabled: Boolean = true, onClick: () -> Unit) =
    sizeIn(minWidth = touchSize, minHeight = touchSize)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .wrapContentHeight()
        .heightIn(min = controlHeight)

/** 留白也能按，底色只铺中间一层。宽度和多行文字由调用处决定。 */
@Composable
internal fun Modifier.actionSurface(
    primary: Boolean,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
): Modifier {
    val palette = LocalPalette.current
    val layout = DesignTokens.Layout
    val layer = when {
        !enabled -> GlassLayer.Disabled
        destructive -> GlassLayer.Danger
        primary -> GlassLayer.Primary
        else -> GlassLayer.Control
    }
    return heightIn(min = touchSize)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(vertical = layout.spaceSmDp)
        .clip(RoundedCornerShape(layout.space2xlDp))
        .glass(palette, layer)
        .padding(horizontal = layout.spaceXlDp, vertical = layout.spaceSmDp)
}

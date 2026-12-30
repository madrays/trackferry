package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.trackferry.nativeapp.design.GlassLayer
import com.trackferry.nativeapp.design.glass
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LocalPalette

/**
 * 读数据时的中间态：转圈、在读什么、为什么慢。用在首次同步曲库这类要等一会儿的地方，
 * 不让页面只剩一片空白或一行小字。
 */
@Composable
internal fun LoadingState(title: String, hint: String? = null, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = DesignTokens.Layout.trackRowMinHeightDp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.dockBottomMarginDp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(DesignTokens.Layout.controlSecondaryIconDp),
            color = palette.stone,
            trackColor = palette.line,
        )
        Text(
            text = title,
            color = palette.ink,
            fontSize = DesignTokens.TypeSize.body,
            fontWeight = FontWeight.SemiBold,
        )
        if (!hint.isNullOrBlank()) {
            Text(
                text = hint,
                color = palette.ink2,
                fontSize = DesignTokens.TypeSize.caption,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = DesignTokens.Layout.gutterDp),
            )
        }
    }
}

@Composable
internal fun EmptyState(text: String) {
    Text(
        text,
        color = LocalPalette.current.ink2,
        fontSize = DesignTokens.TypeSize.body,
        lineHeight = DesignTokens.TypeSize.bodyLineHeight,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth()
            .glass(LocalPalette.current, GlassLayer.Inset, RoundedCornerShape(DesignTokens.Layout.folderPanelRadiusDp))
            .padding(horizontal = DesignTokens.Layout.space3xlDp, vertical = DesignTokens.Layout.folderEmptyPadDp),
    )
}

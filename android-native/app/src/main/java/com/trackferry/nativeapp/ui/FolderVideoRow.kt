package com.trackferry.nativeapp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.DesignTokens.Layout as L
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.TfIcon
import com.trackferry.nativeapp.design.TfVectorIcon
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.player.MvItem
import com.trackferry.nativeapp.player.MvRules
import com.trackferry.nativeapp.stage.CoverArtwork
import com.trackferry.nativeapp.stage.formatDuration

@Composable
internal fun FolderVideoRow(video: MvItem, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val shape = RoundedCornerShape(L.folderGlyphDp)
    val title = TextStyle(fontSize = DesignTokens.TypeSize.folderNote, fontWeight = FontWeight(560),
        lineHeight = DesignTokens.TypeSize.folderNoteLineHeight)
    val facts = remember(video) {
        listOfNotNull(
            MvRules.sharpness(video.width, video.height),
            video.video.ifBlank { video.container }.uppercase(),
            video.durationMs.takeIf { it > 0 }?.let(::formatDuration),
        ).filter { it.isNotBlank() }.joinToString(" · ")
    }
    Row(
        modifier = modifier.clip(shape).background(palette.glassFill.copy(alpha = 0.4f))
            .border(L.hairlineDp, palette.lineSoft, shape)
            .clickable(role = Role.Button, onClickLabel = "播放 MV", onClick = onClick)
            .spec("folder.video.${video.id}", radius = L.folderGlyphDp, font = title, padLeft = L.spaceMdDp, padRight = L.spaceMdDp)
            .padding(L.spaceMdDp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(L.spaceXlDp),
    ) {
        Box(
            Modifier.width(L.folderCardWidthDp).aspectRatio(16f / 10f)
                .clip(RoundedCornerShape(L.spaceLgDp)).background(palette.stoneSoft),
            contentAlignment = Alignment.Center,
        ) {
            if (video.coverUrl.isNullOrBlank()) {
                TfVectorIcon(TfIcon.Film, palette.ink2, size = L.folderRowIconDp)
            } else {
                CoverArtwork(FolderFallbackArt, L.folderCardWidthDp, L.spaceLgDp, Modifier.fillMaxSize(), coverUrl = video.coverUrl)
                Box(Modifier.fillMaxSize().background(DesignTokens.FolderArt.darkGlass))
                TfVectorIcon(TfIcon.Play, DesignTokens.NightPalette.inkBright, size = L.controlSecondaryIconDp)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(L.space2xsDp)) {
            Text(video.name, style = title, color = palette.inkBright, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (facts.isNotEmpty()) Text(facts, color = palette.ink2, fontSize = DesignTokens.TypeSize.folderSmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (video.trackId != null) Text("已配对歌曲", color = palette.stone, fontSize = DesignTokens.TypeSize.folderSmall)
        }
    }
}

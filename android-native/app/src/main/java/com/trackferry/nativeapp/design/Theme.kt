package com.trackferry.nativeapp.design

import android.animation.ValueAnimator
import android.app.UiModeManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

val LocalPalette = staticCompositionLocalOf { DesignTokens.NightPalette }
internal val LocalHighContrast = staticCompositionLocalOf { false }

/** 一个交互源可同时收到键盘和触屏的按下。过期的松手不能打断刚接手的按压。 */
internal class PressFeedback {
    private val down = mutableSetOf<PressInteraction.Press>()

    fun accept(event: PressInteraction): PressInteraction? = when (event) {
        is PressInteraction.Press -> event.takeIf { down.add(event) && down.size == 1 }
        is PressInteraction.Release -> event.takeIf { down.remove(event.press) && down.isEmpty() }
        is PressInteraction.Cancel -> event.takeIf { down.remove(event.press) && down.isEmpty() }
        else -> null
    }

    fun reset() = down.clear()
}

/** 以控件实际宽度限制边缘位移。长列表行的字号不随按压明显跳动。 */
internal fun pressScaleFor(width: Float, edge: Float, amount: Float): Float {
    if (width <= 0f) return 1f
    return 1f - (edge * 2f / width).coerceIn(0f, 0.055f) * amount.coerceIn(0f, 1f)
}

private data class TrackFerryPressIndication(val focusInk: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        TrackFerryPressNode(interactionSource, focusInk)
}

/** 只观察现有交互，不抢指针。滚动取消不补按压，快速点击只补到半程。 */
private class TrackFerryPressNode(
    private val interactionSource: InteractionSource,
    private val focusInk: Color,
) : Modifier.Node(), DrawModifierNode {
    private var amount by mutableFloatStateOf(0f)
    private var focused by mutableStateOf(false)
    private val presses = PressFeedback()

    override fun onAttach() {
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            interactionSource.interactions.mapNotNull { event ->
                when (event) {
                    is FocusInteraction.Focus -> focused = true
                    is FocusInteraction.Unfocus -> focused = false
                }
                (event as? PressInteraction)?.let(presses::accept)
            }.collectLatest { event ->
                if (!ValueAnimator.areAnimatorsEnabled()) {
                    amount = if (event is PressInteraction.Press) 0.48f else 0f
                } else if (event is PressInteraction.Press) {
                    animate(amount, 1f, animationSpec = tween(65)) { value, _ -> amount = value }
                } else {
                    if (event is PressInteraction.Release && amount < 0.48f) {
                        animate(amount, 0.48f, animationSpec = tween(32)) { value, _ -> amount = value }
                    }
                    if (amount > 0f) {
                        animate(amount, 0f, animationSpec = spring(dampingRatio = 0.86f, stiffness = 760f)) { value, _ ->
                            amount = value
                        }
                    }
                    amount = 0f
                }
            }
        }
    }

    override fun onDetach() {
        presses.reset()
        amount = 0f
        focused = false
    }

    override fun ContentDrawScope.draw() {
        val s = pressScaleFor(size.maxDimension, DesignTokens.Layout.folderArtGapDp.toPx(), amount)
        if (s == 1f) drawContent() else scale(s, s, center) { this@draw.drawContent() }
        if (focused) {
            val h = DesignTokens.Layout.space2xsDp.toPx()
            val w = minOf(size.width * 0.24f, DesignTokens.Layout.space3xlDp.toPx())
            val y = size.height - h
            drawLine(focusInk, Offset(center.x - w, y), Offset(center.x + w, y), h, StrokeCap.Round)
        }
    }
}

@RequiresApi(34)
private object SystemContrast {
    @Composable
    fun increased(): Boolean {
        val context = LocalContext.current
        val manager = remember(context) { context.getSystemService(UiModeManager::class.java) } ?: return false
        var high by remember(manager) { mutableStateOf(manager.contrast > 0f) }
        DisposableEffect(manager, context) {
            val listener = UiModeManager.ContrastChangeListener { high = it > 0f }
            manager.addContrastChangeListener(context.mainExecutor, listener)
            onDispose { manager.removeContrastChangeListener(listener) }
        }
        return high
    }
}

@Composable
fun TrackFerryTheme(
    preset: ThemePreset,
    content: @Composable () -> Unit,
) {
    val high = Build.VERSION.SDK_INT >= 34 && SystemContrast.increased()
    val palette = remember(preset, high) {
        val p = DesignTokens.paletteFor(preset)
        if (!high) p else p.copy(
            ink2 = p.ink.copy(alpha = 0.91f), ink3 = p.ink.copy(alpha = 0.78f),
            line = p.ink.copy(alpha = 0.34f), lineSoft = p.line, stone = p.actionInk(),
        )
    }
    val selection = remember(palette) {
        TextSelectionColors(palette.actionInk(), palette.stone.copy(alpha = 0.26f))
    }
    CompositionLocalProvider(
        LocalPalette provides palette,
        LocalHighContrast provides high,
        LocalTextSelectionColors provides selection,
        LocalIndication provides TrackFerryPressIndication(palette.actionInk()),
        content = content,
    )
}

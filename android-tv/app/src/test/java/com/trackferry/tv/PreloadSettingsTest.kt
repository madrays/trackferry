package com.trackferry.tv

import android.view.KeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h640dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreloadSettingsTest {
    @Test fun tvRemoteEntersOnTheSelectedNetworkAndReachesBufferAndSize() {
        val host = StageHost()
        val app = host.activity
        val first = FocusRequester()
        val nas = NasConnection(CarPageKit.link())
        lateinit var manager: FocusManager
        lateinit var input: InputModeManager
        PreloadSettings.load(app)
        assertEquals(PreloadOptions(), PreloadSettings.options.value)
        host.show {
            manager = LocalFocusManager.current
            input = LocalInputModeManager.current
            val scroll = rememberScrollState()
            Column(Modifier.verticalScroll(scroll)) { PreloadPane(nas, scroll, true, first) }
        }
        try {
            host.advance()
            input.requestInputMode(InputMode.Keyboard)
            first.requestFocus()
            host.advance()
            val view = CarPageKit.nodes(app.window).first().view
            fun selected(node: SemanticsNode): Int =
                (if (node.config.getOrNull(SemanticsProperties.Selected) == true) 1 else 0) + node.children.sumOf(::selected)
            val root = view as ViewRootForTest
            root.measureAndLayoutForTest()
            assertEquals(3, selected(root.semanticsOwner.unmergedRootSemanticsNode))
            fun chooseAfter(steps: Int) {
                repeat(steps) {
                    assertTrue(manager.moveFocus(FocusDirection.Down))
                    host.advance()
                    root.measureAndLayoutForTest()
                }
                view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
                view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
                host.advance()
            }
            chooseAfter(1)
            assertEquals(PreloadNetwork.All, PreloadSettings.options.value.network)
            chooseAfter(2)
            assertTrue(PreloadSettings.options.value.weak)
            chooseAfter(1)
            val saved = PreloadOptions(PreloadNetwork.All, weak = true, sizeMb = 32)
            assertEquals(saved, PreloadSettings.options.value)
            PreloadSettings.choose(app.createDeviceProtectedStorageContext(), PreloadOptions())
            PreloadSettings.load(app)
            assertEquals(saved, PreloadSettings.options.value)
        } finally {
            host.close()
            PreloadSettings.choose(app, PreloadOptions())
        }
    }

    @Test fun carTouchChangesOnlyPreloadingAndPreservesAutomaticAndManualChoices() {
        val host = StageHost()
        val app = host.activity
        val nas = NasConnection(CarPageKit.link())
        CarMode.choose(app, CarKeep.Half)
        CarMode.choose(app, true)
        CarMode.keepQuality(app, 192)
        PreloadSettings.choose(app, PreloadOptions())
        val focus = FocusRequester()
        host.show {
            val scroll = rememberScrollState()
            CompositionLocalProvider(LocalCarFrame provides CarFrame(960.dp, 640.dp, Density(1f))) {
                Column(Modifier.verticalScroll(scroll)) { PreloadPane(nas, scroll, true, focus) }
            }
        }
        try {
            host.advance()
            CarPageKit.tap(host, PreloadNetwork.All.label)
            assertEquals(PreloadNetwork.All, PreloadSettings.options.value.network)
            CarPageKit.tap(host, PreloadNetwork.Off.label)
            assertEquals(PreloadNetwork.Off, PreloadSettings.options.value.network)
            assertEquals(CarKeep.Half, CarMode.keep.value)
            assertEquals(192, CarMode.keepKbps.value)
            assertFalse(CarMode.keepMetered.value)
        } finally {
            host.close()
            CarMode.choose(app, false)
            CarStore.release()
            PreloadSettings.choose(app, PreloadOptions())
        }
    }
}

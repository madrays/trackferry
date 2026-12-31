package com.trackferry.nativeapp.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.design.LocalGlassBlurEnabled
import com.trackferry.nativeapp.design.LocalHazeState
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.model.LibrarySnapshot
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp-xhdpi", sdk = [34], application = android.app.Application::class)
class SearchMembershipUiTest {
    @get:Rule val rule = createComposeRule()

    private fun setSearchContent(
        library: LibrarySnapshot,
        provider: (String) -> List<Track>,
        onPlay: (Track) -> Unit = {},
    ) {
        val output = OutputTarget("local", "本机", "", OutputKind.Local)
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                CompositionLocalProvider(LocalHazeState provides null, LocalGlassBlurEnabled provides false) {
                    SearchScreen(
                        library = library,
                        currentTrackId = null,
                        activeOutput = output,
                        onlineSearchProvider = provider,
                        onOpenOutputSheet = {},
                        onPlayTrack = onPlay,
                        onEnqueueNext = {},
                    )
                }
            }
        }
    }

    @Test fun onlineSwitchFiltersExistingRowsAndRecoversWithoutRefetch() {
        val restricted = SandboxRepository().library.value.tracks.first().copy(
            id = "online-m1",
            title = "会员限定",
            artist = "甲",
            album = "",
            sourceKey = "netease",
            sourcePlatform = "网易云",
            restricted = true,
            dead = "",
            note = "",
        )
        val providerCalls = java.util.concurrent.atomic.AtomicInteger()
        val raw = SandboxRepository().library.value
        setSearchContent(raw.copy(tracks = emptyList(), albums = emptyList(), artists = emptyList()), { q ->
            providerCalls.incrementAndGet()
            listOf(restricted.copy(title = "$q-会员限定"))
        })

        rule.onNode(hasSetTextAction()).performTextInput("限定")
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("在线音源").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("在线音源").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("已隐藏", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(rule.onAllNodesWithText("限定-会员限定").fetchSemanticsNodes().isEmpty())
        assertTrue(rule.onAllNodesWithText("在线音源也没有找到。", substring = true).fetchSemanticsNodes().isEmpty())
        assertEquals(1, providerCalls.get())

        rule.onNodeWithContentDescription("显示会员歌曲").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("限定-会员限定").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(rule.onAllNodesWithText("要会员").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithContentDescription("限定-会员限定，更多操作").fetchSemanticsNodes().isEmpty())
        assertEquals(1, providerCalls.get())

        rule.onNodeWithContentDescription("显示会员歌曲").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("已隐藏", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(rule.onAllNodesWithText("限定-会员限定").fetchSemanticsNodes().isEmpty())
        assertTrue(rule.onAllNodesWithText("在线音源也没有找到。", substring = true).fetchSemanticsNodes().isEmpty())
        assertEquals(1, providerCalls.get())
    }

    @Test fun localLibrarySearchNeverHidesRestrictedLocalSongsOrShowsOnlineSwitch() {
        val local = SandboxRepository().library.value.tracks.first().copy(
            id = "local-1",
            title = "本机会员",
            artist = "乙",
            album = "",
            sourceKey = "library",
            sourcePlatform = "曲库",
            restricted = true,
            dead = "",
            note = "",
        )
        val raw = SandboxRepository().library.value
        setSearchContent(raw.copy(tracks = listOf(local), albums = emptyList(), artists = emptyList()), { emptyList() })

        rule.onNode(hasSetTextAction()).performTextInput("本机会员")
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("本机会员").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(rule.onAllNodesWithContentDescription("显示会员歌曲").fetchSemanticsNodes().isEmpty())
    }
}

package com.dvplayer.ui.phone.screens

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.ListQuery
import com.dvplayer.core.LiveProgramme
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class LiveCatchupUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `portrait keeps channels beside the selected guide and switches groups`() {
        val repo = object : DvRepository(RuntimeEnvironment.getApplication()) {
            override suspend fun items(libraryId: String, page: Int, pageSize: Int, query: ListQuery?) = Page(
                items = listOf("甲", "乙", "丙").map {
                    MediaItem(id = it, title = "频道$it", kind = "video", sourceId = "s",
                        parentTitle = if (it == "丙") "体育" else "综合")
                },
                total = 3, page = page, pageSize = pageSize, hasMore = false,
            )

            override suspend fun liveProgrammes(channelId: String, refresh: Boolean): List<LiveProgramme> {
                val now = System.currentTimeMillis()
                val current = LiveProgramme(id = "now", title = "正在播出$channelId", startMs = now - 60_000, endMs = now + 60_000)
                return listOf(current, current.copy(id = "next", title = "下一个$channelId", startMs = now + 60_000, endMs = now + 120_000))
            }
        }
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    SourceLiveScreen(repo, "s", "lib", "直播", {}, { _, _, _, _ -> }, { _, _ -> })
                }
            }
        }
        val first = compose.onNodeWithText("频道甲").assertIsSelected().getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("频道乙")
        assertTrue(first.bottom <= second.getUnclippedBoundsInRoot().top)
        assertTrue(first.right < compose.onNodeWithText("立即观看").getUnclippedBoundsInRoot().left)
        second.performClick().assertIsSelected()
        compose.onNodeWithText("下一个乙").assertHasNoClickAction()
        compose.onNodeWithText("综合").performClick()
        compose.onNodeWithText("体育").performClick()
        compose.onNodeWithText("频道丙").assertIsSelected()
        compose.onNodeWithText("下一个丙").assertHasNoClickAction()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w900dp-h650dp-land")
    fun `future row is inert and replay sends play unit not channel or programme id`() {
        val repo = object : DvRepository(RuntimeEnvironment.getApplication()) {
            override suspend fun items(libraryId: String, page: Int, pageSize: Int, query: ListQuery?) = Page(
                items = listOf(MediaItem(id = "channel", title = "频道", kind = "video", sourceId = "s")),
                total = 1, page = page, pageSize = pageSize, hasMore = false,
            )

            override suspend fun liveProgrammes(channelId: String, refresh: Boolean): List<LiveProgramme> {
                val now = System.currentTimeMillis()
                val past = LiveProgramme(
                    id = "past", title = "昨日节目", startMs = now - 120_000, endMs = now - 60_000,
                    canCatchup = true, playItemId = "s:replay",
                )
                return listOf(past, past.copy(id = "next", title = "未来节目", startMs = now + 60_000, endMs = now + 120_000))
            }
        }
        var played: Pair<String, String?>? = null
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    SourceLiveScreen(
                        repo, "s", "lib", "直播", onBack = {},
                        onPlayLive = { _, _, _, _ -> error("播放了直播频道") },
                        onPlayItem = { id, title -> played = id to title },
                    )
                }
            }
        }
        compose.onNodeWithText("未来节目").assertHasNoClickAction()
        compose.onNodeWithText("回看").performClick()
        compose.onNodeWithText("昨日节目").performClick()
        compose.runOnIdle { assertEquals("s:replay" to "昨日节目", played) }
    }
}

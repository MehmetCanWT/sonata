package dev.sonata.android

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.ui.SonataTheme
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import org.junit.Rule
import org.junit.Test
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidTrack

class HomeChartUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun basic() = verifyHome(DesignTheme.BASIC)
    @Test fun crimson() = verifyHome(DesignTheme.CRIMSON_RELIQUARY)
    @Test fun material() = verifyHome(DesignTheme.MATERIAL_3)

    private fun verifyHome(theme: DesignTheme) {
        val songs = (1..6).map { AndroidTrack("song$it", "Parça $it", "Ada", "Albüm", 180uL, null, false) }
        val artist = AndroidHomeCard(AndroidHomeCardKind.ARTIST, "artist", "Ada", "Artist", null, null)
        val shelves = listOf(
            AndroidHomeShelf("Your Mix", songs.takeLast(2), emptyList()),
            AndroidHomeShelf("Top Artists", emptyList(), listOf(artist)),
            AndroidHomeShelf("Top Tracks", songs, emptyList()),
        )
        compose.setContent {
            SonataTheme(designTheme = theme, appLanguage = AppLanguage.TURKISH) {
                HomeTabContent(
                    homeState = HomeExploreUiState(loading = false, shelves = shelves),
                    libraryState = LibraryUiState(),
                    authState = AuthUiState(authInitialized = true, signedIn = true),
                    serversState = ServersSourcesUiState(),
                    activeTrackId = null,
                    isPlaying = false,
                    settings = SonataSettingsState(designTheme = theme, hideTopPicks = true),
                    listState = rememberLazyListState(),
                    contentPadding = PaddingValues(0.dp),
                    onRefresh = {},
                    onSignIn = {},
                    onPlayTrack = { _, _ -> },
                    onOpenCard = { _, _ -> },
                    onOpenPlaylist = {},
                    onOpenMood = {},
                    onShowAllMoods = {},
                )
            }
        }
        val home = compose.onAllNodes(hasScrollToIndexAction()).onFirst()
        for (text in listOf("Popüler Şarkılar", "4", "Popüler Sanatçılar", "Miksin")) {
            home.performScrollToNode(hasText(text))
            compose.onNodeWithText(text).assertIsDisplayed()
        }
    }
}

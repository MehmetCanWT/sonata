package dev.sonata.android

import dev.sonata.android.data.BackgroundAnalysisCandidate
import dev.sonata.android.data.BackgroundAnalysisPlanner
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.sonata_android.AndroidTrack

class BackgroundAnalysisPlannerTest {
    private fun track(id: String) = AndroidTrack(
        id = id,
        title = "Test Track $id",
        artist = "Test Artist",
        album = "Test Album",
        durationSecs = 180uL,
        thumbnailUrl = null,
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    @Test
    fun selectsOnlyUnanalyzedDeduplicatedTracksUpToLimit() {
        val candidates = (1..20).map { i ->
            BackgroundAnalysisCandidate(
                track = track("test-track-$i"),
                localPath = "/tmp/test-$i.flac",
                hasCachedAnalysis = i % 5 == 0,
            )
        } + BackgroundAnalysisCandidate(
            track = track("test-track-1"),
            localPath = "/tmp/test-1-dup.flac",
            hasCachedAnalysis = false,
        )

        val selected = BackgroundAnalysisPlanner.selectBatch(candidates, maxTracks = 10)
        assertEquals(10, selected.size)
        assertEquals(selected.size, selected.map { it.track.id }.toSet().size)
        assertEquals(0, selected.count { it.hasCachedAnalysis })
    }
}

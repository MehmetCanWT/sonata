package dev.sonata.android

import dev.sonata.android.playback.AudioPipelineReducer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LufsFallbackTest {
    @Test
    fun computesClampedGainAndRejectsInvalidRms() {
        assertNull(AudioPipelineReducer.computeLufsFallbackGainDb(Double.NaN))
        assertNull(AudioPipelineReducer.computeLufsFallbackGainDb(Double.POSITIVE_INFINITY))
        assertNull(AudioPipelineReducer.computeLufsFallbackGainDb(-60.0))
        assertNull(AudioPipelineReducer.computeLufsFallbackGainDb(-0.5))
        assertEquals(-6.0f, AudioPipelineReducer.computeLufsFallbackGainDb(-8.0)!!, 0.001f)
        assertEquals(9.0f, AudioPipelineReducer.computeLufsFallbackGainDb(-30.0)!!, 0.001f)
        assertEquals(-12.0f, AudioPipelineReducer.computeLufsFallbackGainDb(-1.5)!!, 0.001f)
    }
}

package com.hkfuertes.shairport

import org.junit.Assert.assertEquals
import org.junit.Test

class NowPlayingTest {
    @Test
    fun progressCarriesOnWhilePlaying() {
        val progress = NowPlaying.Progress()
        progress.update(-1, true, 0) // playing, no position from the sender yet
        assertEquals(-1L, progress.position)
        progress.update(10_000, true, 1_000) // the sender's report
        assertEquals(10_000L, progress.position)
        progress.update(10_000, false, 4_000) // paused (classic AirPlay: no new report)
        assertEquals(13_000L, progress.position)
        progress.update(10_000, true, 9_000) // resumed: nothing played while paused
        assertEquals(13_000L, progress.position)
        assertEquals(9_000L, progress.at)
        progress.update(2_000, true, 9_500) // a seek
        assertEquals(2_000L, progress.position)
    }

    @Test
    fun senderVolumeDoesNotEchoThroughDelayedBroadcasts() {
        val changes = VolumeSync.Changes(5)
        var actual = 5
        val sent = mutableListOf<Int>()
        fun broadcast() {
            if (changes.observe(actual)) sent.add(actual)
        }
        fun airplay(index: Int) {
            changes.applied(index)
            actual = index
        }

        // The logged failure: the hub advances while broadcasts for Android's previous update arrive.
        airplay(6)
        repeat(5) { broadcast() }
        airplay(7)
        airplay(9)
        repeat(5) { broadcast() } // delayed notifications read current volume, not their old extras
        assertEquals(emptyList<Int>(), sent)

        actual = 10 // one genuine hardware/local change, with duplicate notifications
        repeat(5) { broadcast() }
        assertEquals(listOf(10), sent)
        airplay(10) // sender acknowledges our command
        repeat(5) { broadcast() }
        assertEquals(listOf(10), sent)

        airplay(15)
        actual = 12 // Android clamps the requested volume
        changes.applied(actual)
        broadcast()
        assertEquals(listOf(10), sent)

        actual = 9 // another genuine change must still work
        repeat(5) { broadcast() }
        assertEquals(listOf(10, 9), sent)
    }

    /** Linked volume: converting to sender units and back preserves Android's index. */
    @Test
    fun senderVolumeRoundTrips() {
        for (max in listOf(15, 25, 100, 160)) {
            for (index in 0..max) {
                assertEquals("$index/$max", index, VolumeSync.toIndex(VolumeSync.toAirplayVolume(index, max), max))
            }
        }
    }
}

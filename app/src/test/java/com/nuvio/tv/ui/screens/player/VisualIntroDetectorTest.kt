package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VisualIntroDetectorTest {
    private val hashes = listOf(0x123456789abcdefL, 0x76543210fedcbaL, 0xabcdef01234567L, 0x13579bdf02468L)
    private val reference = IntroReference("episode1", 90000L,
        hashes.mapIndexed { i, hash -> IntroFrame(10000L + i * 2000L, hash) })

    @Test fun repeatedOpeningWithOffset() {
        val samples = reference.frames.map { it.copy(ms = it.ms + 5000L) }
        assertEquals(92000L, matchIntroReference(samples, reference))
    }
    @Test fun unrelatedSequenceRejected() {
        assertNull(matchIntroReference(reference.frames.map { it.copy(hash = it.hash.inv()) }, reference))
    }
    @Test fun staticFrameOrSeekRejected() {
        assertNull(matchIntroReference(reference.frames.map { it.copy(hash = hashes.first()) }, reference))
        assertNull(matchIntroReference(reference.frames.mapIndexed { i, it -> it.copy(ms = i * 10000L) }, reference))
    }
    @Test fun ambiguousReferenceRejected() {
        val duplicate = reference.copy(frames = reference.frames + reference.frames.map { it.copy(ms = it.ms + 20000L) })
        assertNull(matchIntroReference(reference.frames, duplicate))
    }
}

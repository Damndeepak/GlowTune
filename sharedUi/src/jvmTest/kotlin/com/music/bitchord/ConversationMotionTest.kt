package com.music.bitchord

import com.music.bitchord.ui.player.ConversationMotion
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMotionTest {
    @Test fun groupsWordsWithoutRestartingOnEverySyllable() {
        val beats = ConversationMotion.beats(1_000L, (0..9).map { 1_000L + it * 160L })
        assertArrayEquals(longArrayOf(1_000L, 1_480L, 1_960L, 2_440L), beats)
    }

    @Test fun fastRapDoesNotStackPulses() {
        val beats = ConversationMotion.beats(1_000L, (0..18).map { 1_000L + it * 60L })
        assertTrue(beats.asList().zipWithNext().all { (a, b) -> b - a >= 360L })
        assertEquals(0f, ConversationMotion.pulse(beats, 999L), .0001f)
    }

    @Test fun pulseReturnsToRestAndSeekDoesNotAccumulate() {
        val beats = longArrayOf(1_000L, 1_500L)
        assertEquals(0f, ConversationMotion.pulse(beats, 1_000L), .0001f)
        assertEquals(1f, ConversationMotion.pulse(beats, 1_160L), .0001f)
        assertEquals(0f, ConversationMotion.pulse(beats, 1_320L), .0001f)
        assertEquals(0f, ConversationMotion.pulse(beats, 1_499L), .0001f)
        assertEquals(1f, ConversationMotion.pulse(beats, 1_660L), .0001f)
        assertEquals(1f, ConversationMotion.pulse(beats, 1_160L), .0001f)
    }

    @Test fun lineOnlyUsesOnePulseAndMapsAlternate() {
        assertArrayEquals(longArrayOf(3000L), ConversationMotion.beats(3000L, emptyList()))
        assertEquals(listOf(1, 2, 1, 2), (0..15).map(ConversationMotion::mapVariant).filter { it != 0 })
    }
}

package com.resonance.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Voice search must not ask the server twice for one query, but it also must not keep
 * answering from an old result: a later repeat of the same query has to reach the server
 * so a library or connectivity change is seen.
 */
class SearchHandoffTest {

    private var clock = 1_000L
    private val handoff = SearchHandoff<String>(ttlMs = 10_000L, now = { clock })

    @Test
    fun `the first answer is handed to the second callback once`() {
        handoff.keep("tone", generation = 4, items = listOf("song"))
        assertEquals(listOf("song"), handoff.take("tone", generation = 4))
        // A third read is a new question: the server is asked again.
        assertNull(handoff.take("tone", generation = 4))
    }

    @Test
    fun `an answer does not cross the account change or another query`() {
        handoff.keep("tone", generation = 4, items = listOf("song"))
        assertNull("another sign-in", handoff.take("tone", generation = 5))
        handoff.keep("tone", generation = 4, items = listOf("song"))
        assertNull("another query", handoff.take("other", generation = 4))
    }

    @Test
    fun `an answer that waited too long is dropped`() {
        handoff.keep("tone", generation = 4, items = listOf("song"))
        clock += 11_000L
        assertNull(handoff.take("tone", generation = 4))
    }
}

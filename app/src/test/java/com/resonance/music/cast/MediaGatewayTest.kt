package com.resonance.music.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A renderer is a third party on the LAN, so what its URL can reach is the security
 * boundary: one song, one account, for a while, and never the audio as artwork.
 */
class MediaGatewayTest {

    private var clock = 1_000L
    private val tokens = MediaTokens(now = { clock })

    @Test
    fun `a token resolves only to the media it was granted for`() {
        val stream = tokens.grant("song-1", artSize = null, owner = "alan", generation = 3)
        assertEquals("song-1", tokens.redeem(stream, art = false, "alan", 3)?.mediaId)
        // Replaying a stream token as an artwork URL must not work.
        assertNull(tokens.redeem(stream, art = true, "alan", 3))
        assertNull(tokens.redeem("not-a-token", art = false, "alan", 3))
    }

    @Test
    fun `artwork keeps the size it was granted with`() {
        val art = tokens.grant("cover-9", artSize = 600, owner = "alan", generation = 3)
        assertEquals(600, tokens.redeem(art, art = true, "alan", 3)?.artSize)
        assertNull(tokens.redeem(art, art = false, "alan", 3))
    }

    @Test
    fun `another account or sign-in cannot redeem a URL`() {
        val token = tokens.grant("song-1", artSize = null, owner = "alan", generation = 3)
        assertNull("another account", tokens.redeem(token, art = false, "someone", 3))
        val again = tokens.grant("song-1", artSize = null, owner = "alan", generation = 4)
        assertNull("an earlier sign-in", tokens.redeem(again, art = false, "alan", 3))
    }

    @Test
    fun `a URL stops working when the session ends`() {
        val token = tokens.grant("song-1", artSize = null, owner = "alan", generation = 3)
        tokens.clear()
        assertNull(tokens.redeem(token, art = false, "alan", 3))
        assertNull(tokens.find(token))
    }

    @Test
    fun `a URL expires on its own`() {
        val token = tokens.grant("song-1", artSize = null, owner = "alan", generation = 3)
        clock += 7L * 60 * 60 * 1000
        assertNull(tokens.redeem(token, art = false, "alan", 3))
    }

    @Test
    fun `tokens are unguessable and never repeat`() {
        val first = tokens.grant("song-1", artSize = null, owner = "alan", generation = 3)
        val second = tokens.grant("song-1", artSize = null, owner = "alan", generation = 3)
        assertEquals(24, first.length)
        assertEquals(false, first == second)
        assertEquals(true, first.all { it in "0123456789abcdef" })
    }
}

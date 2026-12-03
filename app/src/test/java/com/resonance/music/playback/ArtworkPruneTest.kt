package com.resonance.music.playback

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The provider-side artwork copy is not Coil's capped disk cache, so this prune is the only
 * thing holding the cache directory down. It runs on startup and after each new cover, which
 * means both the expired-file and the size-cap paths have to work while the app is in use.
 */
class ArtworkPruneTest {

    private val directory: File = Files.createTempDirectory("artwork-prune").toFile()
    private val now = 1_700_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun cover(name: String, bytes: Int, ageMs: Long): File =
        File(directory, name).apply {
            writeBytes(ByteArray(bytes))
            setLastModified(now - ageMs)
        }

    @Test
    fun `an expired cover is deleted and no longer counted`() {
        // Old but small: only the age rule can remove it, and it must not be counted as
        // part of the size budget either.
        val expired = cover("old.jpg", 100, ageMs = 40 * day)
        val fresh = cover("new.jpg", 100, ageMs = 1 * day)

        val removed = pruneArtwork(directory, now, maxAgeMs = 30 * day, maxBytes = 1_000)

        assertEquals(1, removed)
        assertFalse(expired.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `the size cap holds while the cache keeps growing`() {
        val oldest = cover("a.jpg", 400, ageMs = 3 * day)
        val middle = cover("b.jpg", 400, ageMs = 2 * day)
        val newest = cover("c.jpg", 400, ageMs = 1 * day)

        // 1200 bytes against a 500 byte cap: the two oldest go, the newest stays.
        assertEquals(2, pruneArtwork(directory, now, maxAgeMs = 30 * day, maxBytes = 500))
        assertFalse(oldest.exists())
        assertFalse(middle.exists())
        assertTrue(newest.exists())
        assertTrue(directory.listFiles()!!.sumOf { it.length() } <= 500)

        // Writing another cover and pruning again keeps the cap during continued use.
        val added = cover("d.jpg", 400, ageMs = 0)
        pruneArtwork(directory, now, maxAgeMs = 30 * day, maxBytes = 500)
        assertTrue("the newest cover survives", added.exists())
        assertTrue(directory.listFiles()!!.sumOf { it.length() } <= 500)
    }

    @Test
    fun `an absent cache directory is not an error`() {
        assertEquals(0, pruneArtwork(File(directory, "missing"), now, 30 * day, 500))
    }
}

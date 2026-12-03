package com.resonance.music.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The receiver pin is what stops anything else on the LAN from answering as a speaker:
 * the first certificate is remembered per device and a different one is refused.
 */
class CastTrustTest {

    @Test
    fun `a device is trusted the first time and keeps that certificate`() {
        assertTrue("first use pins", CastPin.accept(pinned = null, fingerprint = "aa11"))
        assertEquals("cast-trust-v1\naa11", CastPin.pin("aa11"))
        assertTrue(CastPin.accept(pinned = CastPin.pin("aa11"), fingerprint = "aa11"))
    }

    @Test
    fun `a device presenting a different certificate is refused`() {
        assertFalse(CastPin.accept(pinned = CastPin.pin("aa11"), fingerprint = "bb22"))
    }
}

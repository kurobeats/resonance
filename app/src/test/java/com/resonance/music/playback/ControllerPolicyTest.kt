package com.resonance.music.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session allow-list is reachable from any app on the phone, so a rejected caller must
 * not get in by naming a system package. Each exception has to be backed by an identity the
 * caller cannot forge: its uid's package list, the platform signature, or the pinned
 * Android Auto certificate.
 */
class ControllerPolicyTest {

    private fun allowed(
        uid: Int = 10_123,
        ownUid: Int = 10_000,
        trusted: Boolean = false,
        packageName: String = "com.example.other",
        packagesForUid: List<String> = listOf(packageName),
        platformSigned: (String) -> Boolean = { false },
        pinned: (String) -> Boolean = { false }
    ) = ControllerPolicy.allowed(
        uid = uid,
        ownUid = ownUid,
        trusted = trusted,
        packageName = packageName,
        packagesForUid = packagesForUid,
        platformSigned = platformSigned,
        pinnedCertificate = pinned
    )

    @Test
    fun `our own app and a trusted controller are let in`() {
        assertTrue(allowed(uid = 10_000, ownUid = 10_000))
        assertTrue(allowed(trusted = true))
    }

    @Test
    fun `a caller cannot claim a system package it is not`() {
        assertFalse(allowed(
            packageName = "com.android.systemui",
            packagesForUid = listOf("com.example.spoof"),
            platformSigned = { true }
        ))
    }

    @Test
    fun `a system client is allowed only with the platform signature`() {
        assertTrue(allowed(
            packageName = "com.android.systemui",
            platformSigned = { it == "com.android.systemui" }
        ))
        assertFalse(allowed(
            packageName = "com.android.systemui",
            platformSigned = { false }
        ))
    }

    @Test
    fun `the system uid is allowed`() {
        assertTrue(allowed(uid = ControllerPolicy.SYSTEM_UID, packageName = "android"))
    }

    @Test
    fun `android auto needs its pinned certificate`() {
        assertTrue(allowed(
            packageName = "com.google.android.projection.gearhead",
            pinned = { true }
        ))
        assertFalse(allowed(
            packageName = "com.google.android.projection.gearhead",
            pinned = { false }
        ))
    }

    @Test
    fun `an unknown app is rejected`() {
        assertFalse(allowed())
    }
}

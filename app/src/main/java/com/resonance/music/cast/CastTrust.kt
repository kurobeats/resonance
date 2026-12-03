package com.resonance.music.cast

import java.security.MessageDigest
import java.security.cert.X509Certificate

/**
 * Who we are willing to talk Cast to.
 *
 * A Cast device presents a self-signed certificate for its own address, so there is no CA
 * to check it against, and accepting any certificate would let anything on the LAN answer
 * in a speaker's place. The device is pinned instead: the first successful connection
 * records the certificate, and that device id must present the same one afterwards. A
 * changed certificate is a different device answering for that name and is refused.
 */
internal object CastPin {
    private const val HEADER = "cast-trust-v1\n"

    /** True when [fingerprint] is (still) the one pinned for this device. */
    fun accept(pinned: String?, fingerprint: String): Boolean =
        pinned == null || pinned.removePrefix(HEADER) == fingerprint

    fun pin(fingerprint: String) = HEADER + fingerprint

    fun fingerprint(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02x".format(it) }
}

/** The pinned fingerprints, one per Cast device id. */
internal class CastTrust(private val store: android.content.SharedPreferences) {

    /** Records the device's certificate on first use, then requires that same one. */
    fun accept(deviceId: String, certificate: X509Certificate): Boolean {
        // Only a device's own certificate is a Cast device's certificate; a CA-signed one
        // here means something else answered for the speaker.
        if (certificate.subjectX500Principal != certificate.issuerX500Principal) return false
        val fingerprint = CastPin.fingerprint(certificate)
        val pinned = store.getString(deviceId, null)
        if (!CastPin.accept(pinned, fingerprint)) return false
        if (pinned == null) store.edit().putString(deviceId, CastPin.pin(fingerprint)).apply()
        return true
    }
}

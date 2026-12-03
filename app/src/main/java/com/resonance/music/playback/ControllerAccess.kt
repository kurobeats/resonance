package com.resonance.music.playback

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import androidx.media3.session.MediaSession
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * Who may drive the session. Media3 trusts our own app and anything the platform flags as
 * trusted; everything else has to prove an identity here.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ControllerAccess @Inject constructor(@ApplicationContext private val context: Context) {
    fun allowed(controller: MediaSession.ControllerInfo): Boolean {
        val packages = context.packageManager.getPackagesForUid(controller.uid).orEmpty()
        return ControllerPolicy.allowed(
            uid = controller.uid,
            ownUid = Process.myUid(),
            trusted = controller.isTrusted,
            packageName = controller.packageName,
            packagesForUid = packages.toList(),
            platformSigned = { packageName ->
                context.packageManager.checkSignatures("android", packageName) ==
                    PackageManager.SIGNATURE_MATCH
            },
            pinnedCertificate = { packageName ->
                ControllerPolicy.CAR_CERTIFICATES[packageName].orEmpty().any { certificate ->
                    context.packageManager.hasSigningCertificate(
                        packageName,
                        certificate.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
                        PackageManager.CERT_INPUT_SHA256
                    )
                }
            }
        )
    }
}

/**
 * The decision itself, kept free of Android so the identity cases are unit-tested: a name
 * on its own proves nothing, because any app can call itself com.android.systemui.
 */
internal object ControllerPolicy {

    const val SYSTEM_UID = 1000

    /**
     * Platform components that legitimately drive or display playback, allowed only when
     * the platform signature matches as well. Android Auto is deliberately absent: it is
     * the one caller that must prove its production signing certificate, and allowing it
     * by name would bypass that pinning.
     */
    val SYSTEM_CLIENTS = setOf(
        "com.android.systemui",
        "com.android.bluetooth",
        "com.android.settings",
        "com.android.shell"
    )

    // Production signing certificates published by Android's Universal Android Music Player sample.
    // https://github.com/android/uamp/blob/main/common/src/main/res/xml/allowed_media_browser_callers.xml
    val CAR_CERTIFICATES = mapOf(
        "com.google.android.projection.gearhead" to listOf(
            "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf",
            "1ca8dcc0bed3cbd872d2cb791200c0292ca9975768a82d676b8b424fb65b5295"
        ),
        "com.google.android.googlequicksearchbox" to listOf(
            "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"
        )
    )

    fun allowed(
        uid: Int,
        ownUid: Int,
        trusted: Boolean,
        packageName: String,
        packagesForUid: List<String>,
        platformSigned: (String) -> Boolean,
        pinnedCertificate: (String) -> Boolean
    ): Boolean {
        if (uid == ownUid || trusted) return true
        // A caller naming a package that is not actually installed under its uid is not
        // that package, whatever it says.
        if (packageName !in packagesForUid) return false
        if (uid == SYSTEM_UID) return true
        if (packageName in SYSTEM_CLIENTS) return platformSigned(packageName)
        return pinnedCertificate(packageName)
    }
}

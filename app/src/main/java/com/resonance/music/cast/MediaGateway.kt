package com.resonance.music.cast

import android.content.Context
import android.util.Log
import com.resonance.music.data.api.SubsonicApiHelper
import com.resonance.music.data.repository.AuthRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one-time tokens in a renderer URL. A Cast or DLNA device is a third party on the
 * LAN: it must never be handed the Subsonic account token, which would let it call any
 * API as the user. It gets an unguessable URL that names one song or one cover instead.
 */
internal class MediaTokens(
    private val now: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom()
) {
    internal class Grant(
        val mediaId: String,
        /** Cover size, or null when the grant is for the audio stream. */
        val artSize: Int?,
        val owner: String,
        val generation: Long,
        val expiresAt: Long
    )

    private val grants = ConcurrentHashMap<String, Grant>()

    fun grant(mediaId: String, artSize: Int?, owner: String, generation: Long): String {
        dropExpired()
        val token = (0 until TOKEN_BYTES).map { HEX[random.nextInt(HEX.length)] }.joinToString("")
        grants[token] = Grant(mediaId, artSize, owner, generation, now() + TTL_MS)
        return token
    }

    /** The grant behind [token], or null when it is unknown, expired, the wrong kind of
     *  media, or from another account or sign-in. */
    fun redeem(token: String, art: Boolean, owner: String?, generation: Long): Grant? {
        val grant = grants[token] ?: return null
        if (grant.expiresAt <= now() || grant.owner != owner || grant.generation != generation) {
            grants.remove(token)
            return null
        }
        // A stream URL cannot be replayed as artwork, or the other way around.
        if ((grant.artSize == null) == art) return null
        return grant
    }

    fun find(token: String): Grant? = grants[token]?.takeIf { it.expiresAt > now() }

    /** Ends every outstanding URL: called when the cast session ends. */
    fun clear() = grants.clear()

    private fun dropExpired() {
        if (grants.size < MAX_TOKENS) return
        val stamp = now()
        grants.entries.removeAll { it.value.expiresAt <= stamp }
    }

    private companion object {
        const val TTL_MS = 6L * 60 * 60 * 1000
        const val TOKEN_BYTES = 24
        const val MAX_TOKENS = 64
        const val HEX = "0123456789abcdef"
    }
}

/**
 * Serves the renderer from the phone instead of from the music server, so the server
 * credentials stay on the phone: a renderer only ever holds a token URL that maps to the
 * song it was told to play. Range requests are relayed so seeking works.
 *
 * The server only exists while casting. [endSession] drops every token, so URLs handed to
 * a previous session stop working when the cast ends or the account changes.
 */
@Singleton
class MediaGateway @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: SubsonicApiHelper,
    private val auth: AuthRepository
) {
    private val tokens = MediaTokens()

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var server: ServerSocket? = null
    private var base: String? = null

    fun streamUrl(songId: String): String? = publish(songId, artSize = null)

    fun artUrl(coverId: String, size: Int): String? = publish(coverId, artSize = size)

    /** The song a stream URL belongs to, so the device's own skip maps back to the queue. */
    fun songFor(url: String?): String? =
        url?.let { tokens.find(tokenOf(it)) }?.takeIf { it.artSize == null }?.mediaId

    /** Invalidates every outstanding URL. */
    fun endSession() = tokens.clear()

    private fun publish(mediaId: String, artSize: Int?): String? {
        val base = ensureServer() ?: return null
        val credentials = auth.getCachedCredentials() ?: return null
        val token = tokens.grant(mediaId, artSize, credentials.username, auth.generation.value)
        return "$base/${if (artSize == null) "m" else "a"}/$token"
    }

    private fun ensureServer(): String? {
        base?.let { return it }
        return synchronized(this) {
            base?.let { return it }
            val address = lanAddress() ?: run {
                Log.w(TAG, "no LAN address to serve a renderer from")
                return null
            }
            runCatching {
                val socket = ServerSocket(0, 8, null)
                server = socket
                Thread({ acceptLoop(socket) }, "cast-media").apply { isDaemon = true }.start()
                "http://$address:${socket.localPort}".also { base = it }
            }.getOrNull()
        }
    }

    private fun lanAddress(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (network in interfaces) {
            if (!network.isUp || network.isLoopback) continue
            for (address in network.inetAddresses) {
                if (address is Inet4Address && address.isSiteLocalAddress) return address.hostAddress
            }
        }
        return null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val accepted = runCatching { socket.accept() }.getOrNull() ?: return
            Thread({ runCatching { serve(accepted) }.onFailure { Log.w(TAG, "media request failed", it) } },
                "cast-media-io").apply { isDaemon = true }.start()
        }
    }

    private fun serve(socket: Socket) = socket.use { connection ->
        connection.soTimeout = READ_TIMEOUT_MS
        val input = BufferedInputStream(connection.getInputStream())
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        val method = parts.getOrNull(0) ?: return
        val path = parts.getOrNull(1) ?: return
        var range: String? = null
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
        }
        val out = connection.getOutputStream()
        if (method != "GET" && method != "HEAD") return answer(out, 405)
        val art = path.contains("/a/")
        val grant = tokens.redeem(
            token = tokenOf(path),
            art = art,
            owner = auth.getCachedCredentials()?.username,
            generation = auth.generation.value
        ) ?: return answer(out, 404)
        val source = if (art) api.getCoverArtUrl(grant.mediaId, grant.artSize ?: 600)
            else api.getStreamUrl(grant.mediaId)
        if (source == null) return answer(out, 404)
        relay(out, source, range, head = method == "HEAD")
    }

    private fun relay(out: OutputStream, source: String, range: String?, head: Boolean) {
        val request = Request.Builder().url(source)
            .apply { if (range != null) header("Range", range) }
            .build()
        client.newCall(request).execute().use { response ->
            val headers = buildString {
                append("HTTP/1.1 ${response.code} ${if (response.code == 206) "Partial Content" else "OK"}\r\n")
                append("Content-Type: ${response.header("Content-Type") ?: "audio/mpeg"}\r\n")
                append("Accept-Ranges: bytes\r\n")
                response.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                response.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.UTF_8))
            out.flush()
            if (head) return
            response.body?.byteStream()?.copyTo(out)
            out.flush()
        }
    }

    private fun answer(out: OutputStream, status: Int) {
        val text = if (status == 404) "Not Found" else "Method Not Allowed"
        out.write("HTTP/1.1 $status $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) return line.takeIf { it.isNotEmpty() }?.toString()
            if (byte == '\n'.code) return line.toString().trimEnd('\r')
            line.append(byte.toChar())
            if (line.length > MAX_HEADER) return null
        }
    }

    private fun tokenOf(url: String) = url.substringBefore('?').trimEnd('/').substringAfterLast('/')

    private companion object {
        const val TAG = "MediaGateway"
        const val READ_TIMEOUT_MS = 10_000
        const val MAX_HEADER = 8 * 1024
    }
}

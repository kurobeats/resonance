package com.resonance.music.cast

import org.json.JSONObject
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * A stand-in for a Cast device: framing exactly like the real thing and canned replies for
 * the namespaces [CastSession] uses.
 *
 * It can speak TLS with the certificate in `cast-test-cert.pem`, and it answers each
 * request with the request id it was given — the two things a real device does and an
 * accepting-anything fake never showed. What still needs exercising beyond it: a device
 * that goes silent, one that ignores commands, and drops; none of those can be asked of a
 * real speaker.
 */
internal class FakeCastServer(
    private val appId: String = "CC1AD845",
    private val transportId: String = "transport-1",
    /** Serve over TLS with the bundled test certificate, as a real device would. */
    private val tls: Boolean = false,
    /** Only advertise the receiver once LAUNCH arrives, so open() really waits. */
    private val receiverStartsAfterLaunch: Boolean = false
) {
    private var server: ServerSocket? = null
    private var client: Socket? = null
    private var writer: OutputStream? = null

    /** Every message type received, in order, e.g. ["CONNECT", "GET_STATUS", "QUEUE_LOAD"]. */
    val received = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** The certificate this fake presents, for a test that pins it. */
    val certificate: X509Certificate? = if (tls) testCertificate() else null

    @Volatile var ignoreTransportCommands = false
    @Volatile var stopResponding = false
    @Volatile var currentContentId: String? = null
    @Volatile var currentTimeSeconds = 12.0
    @Volatile var currentState = "PLAYING"

    /** A real device leaves unchanged fields out of MEDIA_STATUS; so can this one. */
    @Volatile var omitUnchangedMedia = false

    /** Delay before the receiver answers, so a connect can overlap a command. */
    @Volatile var receiverDelayMs = 0L

    private var launched = false
    private var lastSentContentId: String? = null
    private var lastSentTime = -1.0

    val port: Int get() = server?.localPort ?: -1

    fun start() {
        val socket = if (tls) {
            val context = SSLContext.getInstance("TLS").apply {
                init(KeyManagerFactory.getInstance("SunX509").apply {
                    init(KeyStore.getInstance("PKCS12").apply {
                        load(null, null)
                        setKeyEntry("cast", testPrivateKey(), charArrayOf(),
                            arrayOf(testCertificate()))
                    }, charArrayOf())
                }.keyManagers, null, null)
            }
            context.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
                as SSLServerSocket
        } else {
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        }
        server = socket
        Thread({ serve(socket) }, "fake-cast-server").apply { isDaemon = true; start() }
    }

    fun stop() {
        runCatching { client?.close() }
        runCatching { writer?.close() }
        runCatching { server?.close() }
        server = null
    }

    private fun serve(socket: ServerSocket) {
        while (true) {
            val accepted = runCatching { socket.accept() }.getOrNull() ?: return
            client = accepted
            runCatching { (accepted as? javax.net.ssl.SSLSocket)?.startHandshake() }
            runCatching { accepted.getOutputStream().also { writer = it } }
            runCatching { readLoop(DataInputStream(accepted.inputStream)) }
            runCatching { accepted.close() }
        }
    }

    private fun readLoop(input: DataInputStream) {
        while (true) {
            val message = runCatching {
                val length = input.readInt()
                val buffer = ByteArray(length)
                input.readFully(buffer)
                CastMessage.decode(buffer)
            }.getOrNull() ?: return
            val payload = runCatching { JSONObject(message.payload) }.getOrNull() ?: continue
            val type = payload.optString("type")
            received.add(type)
            if (stopResponding) continue
            when (type) {
                "PING" -> send(NS_HEARTBEAT, message.sourceId, JSONObject().put("type", "PONG"))
                "GET_STATUS" -> if (message.namespace == NS_MEDIA) sendMediaStatus(payload)
                    else answerReceiver(payload)
                "LAUNCH" -> {
                    launched = true
                    answerReceiver(payload)
                }
                "SET_VOLUME" -> sendReceiverStatus(payload.optInt("requestId"))
                "QUEUE_LOAD" -> {
                    val items = payload.optJSONArray("items")
                    currentContentId = items?.optJSONObject(0)?.optJSONObject("media")
                        ?.optString("contentId")
                    queuedNext = items?.optJSONObject(1)?.optJSONObject("media")
                        ?.optString("contentId")
                    currentState = if (payload.optBoolean("autoplay", true)) "PLAYING" else "PAUSED"
                    sendMediaStatus(payload)
                }
                "QUEUE_NEXT" -> {
                    currentContentId = queuedNext ?: currentContentId
                    currentState = "PLAYING"
                    sendMediaStatus(payload)
                }
                "SEEK" -> if (!ignoreTransportCommands) {
                    currentTimeSeconds = payload.optDouble("currentTime", currentTimeSeconds)
                    if (payload.optString("resumeState") == "PLAYBACK_START") currentState = "PLAYING"
                    if (payload.optString("resumeState") == "PLAYBACK_PAUSE") currentState = "PAUSED"
                    sendMediaStatus(payload)
                }
                "PLAY" -> if (!ignoreTransportCommands) {
                    currentState = "PLAYING"
                    sendMediaStatus(payload)
                }
                "PAUSE" -> if (!ignoreTransportCommands) {
                    currentState = "PAUSED"
                    sendMediaStatus(payload)
                }
                "STOP" -> if (!ignoreTransportCommands) {
                    currentState = "IDLE"
                    sendMediaStatus(payload)
                }
            }
        }
    }

    /** The item the last QUEUE_LOAD queued behind the current one. */
    @Volatile var queuedNext: String? = null

    private fun answerReceiver(payload: JSONObject) {
        if (receiverDelayMs > 0) Thread.sleep(receiverDelayMs)
        // A device that has not launched our receiver says so by omitting the application.
        if (receiverStartsAfterLaunch && !launched) {
            return send(NS_RECEIVER, "sender-0", JSONObject()
                .put("type", "RECEIVER_STATUS")
                .put("requestId", payload.optInt("requestId"))
                .put("status", JSONObject()
                    .put("volume", JSONObject().put("level", 0.5))))
        }
        sendReceiverStatus(payload.optInt("requestId"))
    }

    private fun sendReceiverStatus(requestId: Int = 1) {
        send(NS_RECEIVER, "sender-0", JSONObject()
            .put("type", "RECEIVER_STATUS")
            .put("requestId", requestId)
            .put("status", JSONObject()
                .put("applications", org.json.JSONArray().put(JSONObject()
                    .put("appId", appId)
                    .put("transportId", transportId)))
                .put("volume", JSONObject().put("level", 0.5))))
    }

    private fun sendMediaStatus(request: JSONObject) {
        sendMediaStatus(request.optInt("requestId"))
    }

    private fun sendMediaStatus(requestId: Int) {
        val content = currentContentId
        // Unchanged fields are simply left out, the way a real receiver reports them.
        val mediaChanged = !omitUnchangedMedia || content != lastSentContentId
        val timeChanged = !omitUnchangedMedia || currentTimeSeconds != lastSentTime
        val status = JSONObject()
            .put("mediaSessionId", 1)
            .put("playerState", currentState)
        if (timeChanged) status.put("currentTime", currentTimeSeconds)
        if (!omitUnchangedMedia || mediaChanged) {
            status.put("media", JSONObject()
                .put("contentId", content ?: "")
                .put("duration", 180.0))
        }
        lastSentContentId = content
        lastSentTime = currentTimeSeconds
        send(NS_MEDIA, "sender-0", JSONObject()
            .put("type", "MEDIA_STATUS")
            .put("requestId", requestId)
            .put("status", org.json.JSONArray().put(status)))
    }

    private fun send(namespace: String, destination: String, payload: JSONObject) {
        val output = writer ?: return
        val frame = CastMessage("receiver-0", destination, namespace, payload.toString()).encode()
        val header = byteArrayOf(
            (frame.size ushr 24).toByte(), (frame.size ushr 16).toByte(),
            (frame.size ushr 8).toByte(), frame.size.toByte()
        )
        synchronized(this) {
            runCatching {
                output.write(header)
                output.write(frame)
                output.flush()
            }
        }
    }

    companion object {
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val NS_MEDIA = "urn:x-cast:com.google.cast.media"

        private fun resource(name: String): String =
            FakeCastServer::class.java.classLoader
                ?.getResourceAsStream(name)?.bufferedReader()?.use { it.readText() }
                ?: error("missing test resource $name")

        private fun testCertificate(): X509Certificate =
            CertificateFactory.getInstance("X.509")
                .generateCertificate(resource("cast-test-cert.pem").byteInputStream()) as X509Certificate

        private fun testPrivateKey() = KeyFactory.getInstance("RSA").generatePrivate(
            PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(
                resource("cast-test-key.pem")
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .trim()
            ))
        )
    }
}

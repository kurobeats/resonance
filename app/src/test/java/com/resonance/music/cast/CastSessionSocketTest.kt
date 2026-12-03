package com.resonance.music.cast

import com.resonance.music.data.api.models.SongItem
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The Cast socket against a fake device that answers like a real one: TLS with its own
 * certificate, and every reply quoting the request id it answers.
 *
 * What is covered here is what a real speaker cannot be asked to do on demand: go silent,
 * ignore a command, drop the connection, take a command while it is still starting, or
 * leave unchanged fields out of its status.
 */
class CastSessionSocketTest {

    private val plain = FakeCastServer()
    private val song = SongItem(id = "song-1", title = "Track One", artist = "A", album = "B")

    @After
    fun tearDown() = plain.stop()

    private suspend fun loadOne(session: CastSession): Boolean = session.load(
        "http://server/stream?id=song-1", song, "audio/ogg", null, 0, true
    )

    private fun session(server: FakeCastServer = plain, tls: Boolean = false) = CastSession(
        host = "127.0.0.1",
        port = server.port,
        heartbeatMs = 150,
        silenceMs = 600,
        openTimeoutMs = 3_000,
        loadTimeoutMs = 2_000,
        tls = tls,
        certificateAllowed = if (tls) { certificate -> certificate == server.certificate } else null
    )

    @Test
    fun `opens the receiver and loads a queue window`() = runBlocking {
        plain.start()
        val session = session()
        try {
            assertTrue("session should open; server saw ${plain.received}", session.open())
            // The receiver is already running in the fake, so no LAUNCH is needed.
            assertTrue(
                "should connect and ask for status: ${plain.received}",
                plain.received.containsAll(listOf("CONNECT", "GET_STATUS"))
            )

            assertTrue(session.loadWindow(
                url = "http://server/stream?id=song-1",
                song = song,
                mime = "audio/ogg",
                artUrl = null,
                next = SongItem(id = "song-2", title = "Track Two"),
                nextUrl = "http://server/stream?id=song-2",
                nextMime = "audio/ogg",
                nextArtUrl = null,
                positionMs = 5_000,
                playing = true
            ))
            assertTrue("queue should be sent", plain.received.contains("QUEUE_LOAD"))
            assertEquals("http://server/stream?id=song-1", plain.currentContentId)

            withTimeout(2_000) {
                while (session.state() != "PLAYING") delay(50)
            }
            assertEquals("PLAYING", session.state())
            assertEquals(12_000L, session.positionMs())
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends the transport command again when the device ignores it`() = runBlocking {
        plain.start()
        val session = session()
        try {
            assertTrue(session.open())
            assertTrue(loadOne(session))
            plain.ignoreTransportCommands = true
            session.pause()
            val pauses = plain.received.count { it == "PAUSE" }
            assertEquals("a pause the device ignored must be retried once", 2, pauses)
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not retry a command the device acknowledged`() = runBlocking {
        plain.start()
        val session = session()
        try {
            assertTrue(session.open())
            assertTrue(loadOne(session))
            session.pause()
            assertEquals(1, plain.received.count { it == "PAUSE" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `a status that omits unchanged media keeps the track and state`() = runBlocking {
        plain.start()
        val session = session()
        try {
            assertTrue(session.open())
            assertTrue(loadOne(session))
            plain.omitUnchangedMedia = true
            plain.currentState = "PAUSED"
            session.pause()
            // The device's reply carries the state but not the unchanged media.
            assertEquals("PAUSED_PLAYBACK", session.state())
            assertTrue("the loaded track is still the one the device plays",
                session.isPlayingContent("http://server/stream?id=song-1"))
        } finally {
            session.close()
        }
    }

    @Test
    fun `a seek keeps a paused receiver paused`() = runBlocking {
        plain.start()
        val session = session()
        try {
            assertTrue(session.open())
            assertTrue(loadOne(session))
            session.pause()
            session.seek(30_000, playing = false)
            assertEquals("a seek on a paused device must not start it", "PAUSED", plain.currentState)
        } finally {
            session.close()
        }
    }

    @Test
    fun `closes and reports when the device stops answering`() = runBlocking {
        plain.start()
        val session = session()
        val dropped = CountDownLatch(1)
        session.onDisconnected = { dropped.countDown() }
        try {
            assertTrue(session.open())
            plain.stopResponding = true
            // Two heartbeats plus the silence window: the watchdog must fire on its own.
            assertTrue("silence watchdog did not fire", dropped.await(6, TimeUnit.SECONDS))
            assertTrue("session should no longer be healthy", !session.isHealthy)
        } finally {
            session.close()
        }
    }

    @Test
    fun `reports a drop when the device closes the socket`() = runBlocking {
        plain.start()
        val session = session()
        val dropped = CountDownLatch(1)
        session.onDisconnected = { dropped.countDown() }
        try {
            assertTrue(session.open())
            plain.stop()
            assertTrue("a closed socket should report a drop", dropped.await(5, TimeUnit.SECONDS))
        } finally {
            session.close()
        }
    }

    @Test
    fun `holds a load that arrives before the receiver is ready`() = runBlocking {
        // This fake only announces the receiver after LAUNCH, so the load below really
        // arrives mid-connect instead of after it.
        val server = FakeCastServer(receiverStartsAfterLaunch = true)
        server.start()
        val session = session(server)
        try {
            val opening = async { session.open() }
            delay(150)
            assertTrue("a load before readiness is kept, not dropped", loadOne(session))
            assertTrue(opening.await())
            withTimeout(3_000) {
                while (server.currentContentId == null) delay(50)
            }
            assertEquals("http://server/stream?id=song-1", server.currentContentId)
        } finally {
            session.close()
            server.stop()
        }
    }

    @Test
    fun `a command issued while connecting is applied once the receiver is ready`() = runBlocking {
        val server = FakeCastServer(receiverStartsAfterLaunch = true)
        server.start()
        val session = session(server)
        try {
            val opening = async { session.open() }
            delay(150)
            // The load and the pause both arrive while the receiver is still starting.
            assertTrue(loadOne(session))
            session.pause()
            assertTrue(opening.await())
            withTimeout(3_000) {
                while (server.currentState != "PAUSED") delay(50)
            }
            assertEquals("PAUSED", server.currentState)
        } finally {
            session.close()
            server.stop()
        }
    }

    @Test
    fun `switching receivers loads on the new one and leaves the old one alone`() = runBlocking {
        val first = FakeCastServer()
        val second = FakeCastServer()
        first.start()
        second.start()
        val firstSession = session(first)
        try {
            assertTrue(firstSession.open())
            assertTrue(loadOne(firstSession))
            assertEquals("http://server/stream?id=song-1", first.currentContentId)
            firstSession.close()

            val before = first.received.size
            val secondSession = session(second)
            try {
                assertTrue(secondSession.open())
                assertTrue(secondSession.load(
                    "http://server/stream?id=song-2", song.copy(id = "song-2"),
                    "audio/ogg", null, 0, true
                ))
                assertEquals("http://server/stream?id=song-2", second.currentContentId)
                assertEquals("the old receiver sees no further commands", before, first.received.size)
            } finally {
                secondSession.close()
            }
        } finally {
            first.stop()
            second.stop()
        }
    }

    @Test
    fun `connects over TLS to the pinned receiver certificate`() = runBlocking {
        val server = FakeCastServer(tls = true)
        server.start()
        val session = session(server, tls = true)
        try {
            assertTrue("TLS session should open", session.open())
            assertTrue(loadOne(session))
            assertEquals("http://server/stream?id=song-1", server.currentContentId)
        } finally {
            session.close()
            server.stop()
        }
    }

    @Test
    fun `refuses a receiver whose certificate is not the pinned one`() = runBlocking {
        val server = FakeCastServer(tls = true)
        server.start()
        val session = CastSession(
            host = "127.0.0.1",
            port = server.port,
            openTimeoutMs = 2_000,
            loadTimeoutMs = 1_000,
            tls = true,
            certificateAllowed = { false }
        )
        try {
            assertFalse("a changed certificate must not be accepted", session.open())
        } finally {
            session.close()
            server.stop()
        }
    }

    @Test
    fun `a receiver that never finishes the handshake does not hang the connect`() = runBlocking {
        val silent = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val session = CastSession(
            host = "127.0.0.1",
            port = silent.localPort,
            openTimeoutMs = 2_000,
            loadTimeoutMs = 1_000,
            tls = true,
            certificateAllowed = { true },
            handshakeMs = 500
        )
        try {
            val started = System.currentTimeMillis()
            assertFalse(session.open())
            assertTrue("the handshake must be bounded",
                System.currentTimeMillis() - started < 4_000)
        } finally {
            session.close()
            silent.close()
        }
    }
}

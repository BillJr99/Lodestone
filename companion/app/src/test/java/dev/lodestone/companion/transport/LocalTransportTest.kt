// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** M16: the localhost carrier fits RadioTransport and carries only lines to lode_remote.py. */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalTransportTest {
    @Test
    fun overlappingConnectionsCloseEveryPeerOnDisconnect() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 2000
            val transport = LocalTransport(this, port = server.localPort)
            val start = CompletableDeferred<Unit>()
            val clients = List(4) { id ->
                launch(Dispatchers.IO) {
                    start.await()
                    transport.connect("client-$id")
                }
            }
            start.complete(Unit)
            clients.joinAll()
            transport.disconnect()
            assertEquals(Phase.Disconnected, transport.state.value.phase)
            repeat(clients.size) {
                server.accept().use { peer ->
                    peer.soTimeout = 2000
                    assertEquals(-1, peer.getInputStream().read())
                }
            }
        }
    }

    @Test
    fun aCommandLineReachesTheServerAndItsAnswerComesBack() = runTest {
        val server = ServerSocket(0)
        val sent = LinkedBlockingQueue<ByteArray>()
        val answers = LinkedBlockingQueue<ByteArray>()
        val done = CountDownLatch(1)
        // the fake peer is a real thread: the transport's own work runs on Dispatchers.IO, not on runTest's
        // virtual time, so nothing here is parked waiting for the scheduler to advance.
        val peer = Thread {
            val s = server.accept()
            val buf = ByteArray(4096)
            val n = s.getInputStream().read(buf)
            if (n > 0) sent.put(buf.copyOf(n))
            s.getOutputStream().write(byteArrayOf(0x61, 0x6E, 0x73, 0x77, 0x65, 0x72, 0x0D, 0x0A))
            s.getOutputStream().flush()
            done.await(3, TimeUnit.SECONDS)
            s.close()
        }.also { it.start() }

        val t = LocalTransport(CoroutineScope(SupervisorJob() + Dispatchers.IO), port = server.localPort)
        withContext(Dispatchers.IO) { t.connect("127.0.0.1:${server.localPort}") }
        assertEquals("the transport never connected", Phase.Connected, t.state.value.phase)
        val collector = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { t.incoming.collect { answers.put(it) } }

        withContext(Dispatchers.IO) { t.write(t.line("get 0 5 1")) }
        val line = sent.poll(3, TimeUnit.SECONDS) ?: error("the peer never saw the line")
        assertEquals(t.line("get 0 5 1").toList(), line.toList())
        val answer = answers.poll(3, TimeUnit.SECONDS) ?: error("the answer never arrived")
        assertEquals("answer\r\n", answer.toString(Charsets.US_ASCII))
        collector.cancel()
        done.countDown()
        peer.join(3_000)
        server.close()
        t.disconnect()
    }

    @Test
    fun aRefusedCommandStillShowsAsAnAnswerNotASilentFailure() = runTest {
        val executor = Executors.newSingleThreadExecutor()
        val server = executor.submit<ServerSocket> { ServerSocket(0) }.get()
        val refused = CountDownLatch(1)
        val done = CountDownLatch(1)
        val answers = LinkedBlockingQueue<ByteArray>()
        val thread = Thread {
            val s = server.accept()
            val buf = ByteArray(4096)
            s.getInputStream().read(buf)
            s.getOutputStream().write("ERR refused: set is not a read\r\n".toByteArray())
            s.getOutputStream().flush()
            refused.countDown()
            done.await(3, TimeUnit.SECONDS)
            s.close()
        }.also { it.start() }
        // a real dispatcher: runTest's virtual time would park the socket reader while the real server runs
        val t = LocalTransport(CoroutineScope(SupervisorJob() + Dispatchers.IO), port = server.localPort)
        t.connect("127.0.0.1:${server.localPort}")
        val collector = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { t.incoming.collect { answers.put(it) } }
        t.write(t.line("set 5 1"))
        assertTrue("no answer arrived", refused.await(3, TimeUnit.SECONDS))
        assertEquals(Phase.Connected, t.state.value.phase)      // a refusal is data, not a link failure
        val refusal = answers.poll(3, TimeUnit.SECONDS) ?: error("the refusal never arrived")
        assertEquals("ERR refused: set is not a read\r\n", refusal.toString(Charsets.US_ASCII))
        collector.cancel()
        done.countDown()
        thread.join(3_000)
        server.close()
        t.disconnect()
        executor.shutdownNow()
    }

    @Test
    fun aQuietLinkStillReceivesItsAnswerAfterFourSeconds() = runTest {
        val server = ServerSocket(0)
        val sent = LinkedBlockingQueue<ByteArray>()
        val answers = LinkedBlockingQueue<ByteArray>()
        val done = CountDownLatch(1)
        val peer = Thread {
            val s = server.accept()
            Thread.sleep(4_000)          // longer than the old 3 s read timeout: the link must stay up
            val buf = ByteArray(4096)
            val n = s.getInputStream().read(buf)
            if (n > 0) sent.put(buf.copyOf(n))
            s.getOutputStream().write(byteArrayOf(0x6C, 0x61, 0x74, 0x65, 0x0D, 0x0A))
            s.getOutputStream().flush()
            done.await(3, TimeUnit.SECONDS)
            s.close()
        }.also { it.start() }

        val t = LocalTransport(CoroutineScope(SupervisorJob() + Dispatchers.IO), port = server.localPort)
        t.connect("127.0.0.1:${server.localPort}")
        val collector = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { t.incoming.collect { answers.put(it) } }
        t.write(t.line("get 0 5 1"))
        val answer = answers.poll(10, TimeUnit.SECONDS) ?: error("the answer after the quiet spell never arrived")
        assertEquals("late\r\n", answer.toString(Charsets.US_ASCII))
        assertEquals(Phase.Connected, t.state.value.phase)       // a quiet link is not an unplugged one
        collector.cancel()
        done.countDown()
        peer.join(3_000)
        server.close()
        t.disconnect()
    }

    @Test
    fun onlyLoopbackIsAccepted() = runTest {
        val t = LocalTransport(CoroutineScope(SupervisorJob() + Dispatchers.IO), host = "192.168.1.5", port = 8765)
        t.connect("192.168.1.5:8765")          // the transport reports it; it does not throw mid-call
        assertEquals(Phase.Failed, t.state.value.phase)
        assertTrue((t.state.value.error ?: "").contains("this phone only"))
        t.disconnect()
    }

    @Test
    fun anUnreachableServerFailsClearlyRatherThanHanging() = runTest {
        val dead = ServerSocket(0).use { it.localPort }        // a port nothing listens on
        val t = LocalTransport(CoroutineScope(SupervisorJob() + Dispatchers.IO), port = dead)
        t.connect("127.0.0.1:$dead")
        assertEquals(Phase.Failed, t.state.value.phase)
        assertTrue((t.state.value.error ?: "").isNotEmpty())
        t.disconnect()
    }

    @Test fun reconnectClosesPreviousSocket() = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 2000
            val t = LocalTransport(this, port = server.localPort)
            try {
                t.connect("one")
                server.accept().use { first ->
                    first.soTimeout = 1000
                    t.connect("two")
                    server.accept().use { second ->
                        second.getOutputStream().write(42)
                        assertEquals(42, withTimeout(2000) { t.incoming.first().single().toInt() })
                        assertEquals("first socket should see EOF", -1, first.getInputStream().read())
                    }
                }
            } finally { t.disconnect() }
        }
    }

    @Test fun peerEofClosesLocalSocket() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 2000
            val t = LocalTransport(this, port = server.localPort)
            try {
                t.connect("one")
                server.accept().use { peer ->
                    peer.soTimeout = 1000
                    peer.shutdownOutput()
                    withTimeout(2000) { t.state.first { it.phase == Phase.Disconnected } }
                    assertEquals("peer should see EOF", -1, peer.getInputStream().read())
                }
            } finally { t.disconnect() }
        }
    }

    @Test fun reconnectDiscardsUnreadBytesFromPreviousSession() = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 2000
            val t = LocalTransport(this, port = server.localPort)
            try {
                t.connect("one")
                server.accept().use { first ->
                    first.getOutputStream().write(11)
                    first.shutdownOutput()
                    withTimeout(2000) { t.state.first { it.phase == Phase.Disconnected } }
                }
                t.connect("two")
                server.accept().use { second ->
                    second.getOutputStream().write(22)
                    assertEquals(22, withTimeout(2000) { t.incoming.first().single().toInt() })
                }
            } finally { t.disconnect() }
        }
    }
}

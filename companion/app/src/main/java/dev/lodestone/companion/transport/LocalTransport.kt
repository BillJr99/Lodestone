// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The carrier behind [RadioTransport] for the read-only remote link (M16): a localhost socket carrying terminal
 * command lines, answered by `tools/lodestone/remote/lode_remote.py` on the computer the radio is plugged into.
 *
 * It speaks **lines**, not the binary link frames: the radio's terminal takes text commands and answers in text,
 * while a Bluetooth transport carries `protocol/Messages.kt`'s frames. So this class cannot be handed to
 * [dev.lodestone.companion.session.RadioSession], whose reads are frame reads; it is the piece that proves a second
 * carrier fits the transport interface, and REMOTE.md says what a frame-faithful one still needs. See the
 * "Bluetooth" row in docs/lodestone/REMOTE.md: a network link reaches a radio not on the phone's own bus.
 *
 * Only loopback is accepted. The server refuses any other address, so a wrong host name fails here rather than
 * opening a route off the machine.
 */
class LocalTransport(
    private val scope: CoroutineScope,
    private val host: String = "127.0.0.1",
    private val port: Int = 8765,
) : RadioTransport {
    private val _state = MutableStateFlow(TransportState())
    override val state: StateFlow<TransportState> = _state

    private val incomingChannel = Channel<ByteArray>(Channel.UNLIMITED)
    override val incoming: Flow<ByteArray> = incomingChannel.receiveAsFlow()

    @Volatile private var socket: Socket? = null
    // Only the connecting coroutine closes an in-flight socket. Closing it during
    // native socket creation can leave the peer connected after disconnect.
    private var pending: Socket? = null
    private var reader: Job? = null

    override fun startScan() {
        // there is nothing to scan: the address is a setting, not something the radio advertises
        _state.value = TransportState(Phase.Scanning, listOf(Device("$host:$port", "local radio", 0)))
    }

    override fun stopScan() {
        if (_state.value.phase == Phase.Scanning) _state.value = _state.value.copy(phase = Phase.Disconnected)
    }

    override suspend fun connect(deviceId: String) {
        if (host != "127.0.0.1" && host != "::1" && !host.equals("localhost", ignoreCase = true)) {
            // The server refuses any non-loopback bind; so does the client, before it opens anything.
            _state.value = TransportState(Phase.Failed, error = "LocalTransport connects on this phone only: $host")
            return
        }
        val s = Socket()
        synchronized(this) {
            closeSocket()
            // Keep the flow for existing collectors, but never replay a previous session's bytes.
            while (incomingChannel.tryReceive().isSuccess) { }
            pending = s
            _state.value = TransportState(Phase.Connecting, connected = Device(deviceId, deviceId, 0))
        }
        try {
            s.connect(InetSocketAddress(host, port), 3_000)
            synchronized(this) {
                if (pending !== s) {
                    s.close()
                    return
                }
                pending = null
                socket = s
                _state.value = TransportState(Phase.Connected, connected = Device(deviceId, deviceId, 0))
                reader = scope.launch(Dispatchers.IO) { readLoop(s) }
            }
        } catch (exc: Exception) {
            runCatching { s.close() }
            synchronized(this) {
                if (pending !== s && socket !== s) return
                closeSocket()
                _state.value = TransportState(Phase.Failed, error = exc.message ?: "could not reach $host:$port")
            }
        }
    }

    private suspend fun readLoop(s: Socket) {
        val buf = ByteArray(4096)
        try {
            while (!Thread.currentThread().isInterrupted) {
                val n = s.getInputStream().read(buf)
                if (n < 0) break
                if (n > 0) synchronized(this) {
                    if (socket !== s) return
                    incomingChannel.trySend(buf.copyOf(n))
                }
            }
        } catch (_: Exception) {
            // unplugged or refused mid-read: the client sees the stream stop and can reconnect
        } finally {
            synchronized(this) {
                if (socket === s) {
                    closeSocket()
                    _state.value = TransportState()
                }
            }
        }
    }

    override suspend fun write(bytes: ByteArray) {
        socket?.getOutputStream()?.apply {
            write(bytes)
            flush()
        } ?: error("LocalTransport is not connected")
    }

    @Synchronized
    override fun disconnect() {
        closeSocket()
        _state.value = TransportState()
    }

    private fun closeSocket() {
        pending = null
        reader?.cancel()
        reader = null
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
    }

    override suspend fun unlockFastRate(): Boolean = false      // no BT513 module behind a socket

    /** A line the tests and a future UI send: newline-terminated, as lode_remote.py reads it. */
    fun line(command: String): ByteArray = (command + "\r\n").toByteArray(Charsets.US_ASCII)
}


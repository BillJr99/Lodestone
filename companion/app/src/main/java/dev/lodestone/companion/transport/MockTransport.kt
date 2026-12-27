// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.transport

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/** A transport to a [MockRadio]: no Bluetooth, no hardware. Scanning finds the demo radio at once. */
class MockTransport(
    val radio: MockRadio = MockRadio(),
    private val found: List<Device> = listOf(Device("00:00:00:00:00:01", "walkie-talkie", -58), Device("00:00:00:00:00:02", "walkie-talkie", -81)),
    /** When set, connecting fails with this message (to show the error states). */
    var failConnect: String? = null,
) : RadioTransport {
    private val _state = MutableStateFlow(TransportState())
    override val state: StateFlow<TransportState> = _state
    private val _incoming = Channel<ByteArray>(Channel.UNLIMITED)
    override val incoming: Flow<ByteArray> = _incoming.receiveAsFlow()

    var writes = 0; private set

    override fun startScan() { _state.value = TransportState(Phase.Scanning, found) }
    override fun stopScan() { if (_state.value.phase == Phase.Scanning) _state.value = _state.value.copy(phase = Phase.Disconnected) }

    override suspend fun connect(deviceId: String) {
        radio.resetParsers()
        val d = found.firstOrNull { it.id == deviceId }
        _state.value = TransportState(Phase.Connecting, found, d)
        val err = failConnect
        _state.value = if (d == null) TransportState(Phase.Failed, found, null, "No such radio.")
        else if (err != null) TransportState(Phase.Failed, found, null, err)
        else TransportState(Phase.Connected, found, d)
    }

    override suspend fun write(bytes: ByteArray) {
        writes++
        radio.receive(bytes).forEach { _incoming.trySend(it) }
    }

    /** Frames the radio sends on its own (a message arrived, a state change). */
    fun push(frames: List<ByteArray>) = frames.forEach { _incoming.trySend(it) }

    override fun disconnect() { _state.value = TransportState(Phase.Disconnected, emptyList()) }

    /** The link drops on its own. The app did not call [disconnect]. */
    fun loseConnection() {
        _state.value = _state.value.copy(phase = Phase.Disconnected, connected = null)
    }

    override suspend fun unlockFastRate(): Boolean = true
}

// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.transport

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class Phase { Disconnected, Scanning, Connecting, Connected, Failed }

/** A radio found by a scan: its address (the transport's own id), advertised name and signal. */
data class Device(val id: String, val name: String, val rssi: Int)

data class TransportState(
    val phase: Phase = Phase.Disconnected,
    val devices: List<Device> = emptyList(),
    val connected: Device? = null,
    val error: String? = null,
)

/**
 * The byte pipe to the radio's BT513 bridge (GATT service 0xFFE0, data characteristic 0xFFE1: write without
 * response, and notify). The link and KISS protocols run over it unchanged. [BleTransport] is the real one;
 * [MockTransport] is a simulated radio, used by default in tests and screenshots and as the app's Demo mode.
 */
interface RadioTransport {
    val state: StateFlow<TransportState>

    /** Bytes the radio sent (notifications), in order. */
    val incoming: Flow<ByteArray>

    fun startScan()
    fun stopScan()
    suspend fun connect(deviceId: String)
    suspend fun write(bytes: ByteArray)
    fun disconnect()

    /**
     * The BT513's per-connection speed unlock (a write of 3F 3F 3F 3F 02 and 15 random bytes to 0xFF31), after the
     * radio has agreed to BAUD 115200. True when the module answered. Transports with no module return false.
     */
    suspend fun unlockFastRate(): Boolean
}

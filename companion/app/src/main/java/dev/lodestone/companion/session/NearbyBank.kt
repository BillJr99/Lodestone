// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.NearbyWire

class NearbyBank internal constructor(
    internal val owner: RadioSession,
    internal val generation: Long,
    internal val deviceId: String,
    val capability: NearbyWire.Capability,
    internal val snapshots: Map<Int, NearbyWire.Snapshot>,
) {
    internal var consumed = false
    val slots: Map<Int, NearbyWire.Tuning?> get() = snapshots.mapValues { it.value.tuning }
}

data class NearbyWriteReport(
    val verified: List<Int> = emptyList(),
    val unchanged: List<Int> = emptyList(),
    val unreadable: List<Int> = emptyList(),
    val reason: String? = null,
)

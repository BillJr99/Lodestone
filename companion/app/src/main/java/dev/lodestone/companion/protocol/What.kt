// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.protocol

/** Link protocol constants matching Rust `ferrite_core::link::what`. */
object What {
    const val SETTINGS = 1
    const val CHANNEL = 2
    const val ZONE = 3
    const val PRESET = 4
    const val APRS = 5
    const val CONTACT = 6
    const val POSITION = 7
    const val QUICK = 8
    const val WAYPOINT = 9
    const val DTMF = 10
    const val PRESET_SKIPS = 11
    const val SAT = 12
    const val SAT_INFO = 13
    const val RADIO = 14
    const val LIST_HASH = 15
}
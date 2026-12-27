// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageUnpackTest {
    @Test fun standardFreeTextAndTelemetryPayloads() {
        val calls = CallsignTable()
        val vectors = mapOf(
            "000000269582e612ea88" to "CQ TA6CQ KN70",
            "0000000001579bde2540" to "0000000000ABCDEF12",
            "3c020b01e389cc381000" to "HELLO WORLD",
        )
        for ((hex, message) in vectors) {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            assertEquals(message, unpackMessage(bytes, calls))
        }
    }
}

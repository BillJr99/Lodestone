// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import dev.lodestone.companion.protocol.*
import dev.lodestone.companion.transport.*

/** Where the app stands with the radio, as the Connect screen shows it. */
enum class Stage { Idle, Scanning, Connecting, Handshake, Ready, NeedsPin, Failed }

data class ConnectionUi(
    val stage: Stage = Stage.Idle,
    val devices: List<Device> = emptyList(),
    val device: Device? = null,
    val mode: LinkMode = LinkMode.Link,
    val hello: Hello? = null,
    val info: Info? = null,
    /** The serial rate the radio's Bluetooth bridge runs at: 9600, or 115200 after the speed unlock. */
    val baud: Int = 9600,
    val error: String? = null,
    val demo: Boolean = false,
    /** Hold-to-talk: whether a press is sending, and why it cannot start. */
    val ptt: PttUi = PttUi(),
    /** The hold-to-talk loop's last refusal, for the button to show. */
    val pttMessage: String? = null,
)

/** What the KISS screen shows. */
data class KissUi(
    val active: Boolean = false,
    val rxFrames: Int = 0,
    val txFrames: Int = 0,
    val badFrames: Int = 0,
    val txDelayMs: Int = 300,
    val p: Int = 63,
    val slotMs: Int = 100,
    val heard: List<HeardFrame> = emptyList(),
    val lastError: String? = null,
)

data class HeardFrame(val header: String, val info: String, val outgoing: Boolean)

/** Outcome of a compose: shown as a banner under the form. */
sealed interface SendResult {
    /** [id] is the radio's message number (HF-19.2), so an APRSLink exchange can match its ack to its line. */
    data class Queued(val goesNow: Boolean, val id: Int? = null) : SendResult
    data class Failed(val reason: String) : SendResult
}

/** UI snapshot for RAD950 calibration and capture telemetry (receive-only). */
data class Rad950Ui(
    val status: Rad950CalStatus? = null,
    val attempts: List<Rad950Attempt> = emptyList(),
    val totalAttempts: Long = 0L,
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

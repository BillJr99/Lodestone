// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.voice

/** Source of already-encoded frames from the phone side. Null means nothing is ready. */
interface VoiceCapture {
    fun next(): ByteArray?
    fun stop()
}

/** Takes decoded payload bytes for the phone speaker side. */
interface VoicePlayback {
    fun play(payload: ByteArray)
    fun stop()
}

/** Carries framed bytes to the radio. */
interface VoiceLink {
    fun send(frame: ByteArray)
}

enum class VoiceDirection { IDLE, PHONE_TO_RADIO, RADIO_TO_PHONE, FAULT }

/**
 * Half-duplex voice stream over a mock-able link. Frame bytes match the radio's `voiceframe`
 * layout: sequence, codec id, length, payload. One direction runs at a time. A fault stops both
 * and nothing is sent until it is cleared. Radio-to-phone frames must carry the configured
 * [codec] byte; any other codec id is refused after the length checks and before sequence
 * accounting. This type never builds AudioRecord or AudioTrack: capture, playback and link are
 * injected, so the whole path is a host simulation with no radio or audio device.
 */
class VoiceStream(
    private val capture: VoiceCapture,
    private val playback: VoicePlayback,
    private val link: VoiceLink,
    private val nowMs: () -> Long,
    private val maxKeyMs: Long,
    private val codec: Int = 0,
) {
    var direction = VoiceDirection.IDLE
        private set
    var gaps = 0
        private set
    var duplicates = 0
        private set
    var rejected = 0
        private set
    private var seq = 0
    private var lastIn = -1
    private var keyedAt = 0L

    /** Start phone-to-radio. Ends radio-to-phone first. Refused in a fault. */
    fun startPhoneToRadio(): Boolean {
        if (direction == VoiceDirection.FAULT) return false
        if (direction == VoiceDirection.PHONE_TO_RADIO) return true
        if (direction == VoiceDirection.RADIO_TO_PHONE) playback.stop()
        direction = VoiceDirection.PHONE_TO_RADIO
        keyedAt = nowMs()
        return true
    }

    /** Start radio-to-phone. Ends phone-to-radio first. Refused in a fault. */
    fun startRadioToPhone(): Boolean {
        if (direction == VoiceDirection.FAULT) return false
        if (direction == VoiceDirection.RADIO_TO_PHONE) return true
        if (direction == VoiceDirection.PHONE_TO_RADIO) capture.stop()
        direction = VoiceDirection.RADIO_TO_PHONE
        lastIn = -1
        return true
    }

    fun stop() {
        if (direction == VoiceDirection.FAULT) return
        endDirection()
        direction = VoiceDirection.IDLE
    }

    /** Stop both directions. Nothing more is sent until [clearFault]. */
    fun fault() {
        capture.stop()
        playback.stop()
        direction = VoiceDirection.FAULT
    }

    fun clearFault() {
        if (direction == VoiceDirection.FAULT) direction = VoiceDirection.IDLE
    }

    /** Move one captured frame to the link. Returns true if a frame was sent. */
    fun pump(): Boolean {
        if (direction != VoiceDirection.PHONE_TO_RADIO) return false
        if (nowMs() - keyedAt >= maxKeyMs) {
            stop()
            return false
        }
        val payload = capture.next() ?: return false
        if (payload.isEmpty() || payload.size > MAX_PAYLOAD) return false
        val out = ByteArray(HEADER + payload.size)
        out[0] = seq.toByte()
        out[1] = codec.toByte()
        out[2] = payload.size.toByte()
        payload.copyInto(out, HEADER)
        seq = (seq + 1) and 0xFF
        link.send(out)
        return true
    }

    /**
     * During reception, validate the frame and [codec] before tracking sequence numbers.
     * The first valid frame sets the starting point. Only distances 1 through 127 modulo 256
     * advance playback. At 128 the direction is ambiguous. After a long loss, call [stop]
     * then [startRadioToPhone] to accept a new starting point.
     */
    fun onLinkFrame(bytes: ByteArray): Boolean {
        if (direction != VoiceDirection.RADIO_TO_PHONE) return false
        if (bytes.size < HEADER) { rejected++; return false }
        val len = bytes[2].toInt() and 0xFF
        if (len == 0 || len > MAX_PAYLOAD || bytes.size != HEADER + len) { rejected++; return false }
        if (bytes[1] != codec.toByte()) { rejected++; return false }
        val s = bytes[0].toInt() and 0xFF
        if (s == lastIn) { duplicates++; return false }
        if (lastIn >= 0) {
            val d = (s - lastIn) and 0xFF
            if (d >= 128) { rejected++; return false }
            gaps += d - 1
        }
        lastIn = s
        playback.play(bytes.copyOfRange(HEADER, bytes.size))
        return true
    }

    private fun endDirection() {
        when (direction) {
            VoiceDirection.PHONE_TO_RADIO -> capture.stop()
            VoiceDirection.RADIO_TO_PHONE -> playback.stop()
            else -> {}
        }
    }

    companion object {
        const val HEADER = 3
        /** Same limit as the radio's ring frame. */
        const val MAX_PAYLOAD = 8
    }
}

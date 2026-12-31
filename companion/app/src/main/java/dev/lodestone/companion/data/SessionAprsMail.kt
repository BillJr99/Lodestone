// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import dev.lodestone.companion.protocol.AprsMessage
import dev.lodestone.companion.protocol.MessageState
import dev.lodestone.companion.session.RadioSession
import dev.lodestone.companion.session.SendResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The APRSLink (WLNK-1) email screen: the compose, the inbox and the last read message. */
data class AprsMailUi(
    val busy: Boolean = false,
    val note: String? = null,
    val password: String = "",
    val to: String = "",
    val subject: String = "",
    val line: String = "",
    val lines: List<String> = emptyList(),
    val inbox: List<AprsMailReply> = emptyList(),
    val read: String? = null,
    val complete: Boolean = false,
    val composing: Boolean = false,
    val failure: String? = null,
)

/**
 * The [AprsMailGateway] over a live [RadioSession]: send and stop go through the radio's existing APRS transmit
 * path, and the inbound queue is fed by the session's new-message flow.
 *
 * The service callsign is WLNK-1. [send] returns the number the radio's APRS task gave the message (HF-19.2), which
 * is what its ack carries; the exchange matches an ack to its line by that number. A reply that is not an ack goes
 * back to [inbound] only, never to the channel, so a wait does not read the same stray twice.
 */
class SessionAprsMailGateway(
    private val session: RadioSession,
    inbound: Flow<AprsMessage>,
    private val scope: CoroutineScope,
) : AprsMailGateway {
    override val callsign = "WLNK-1"

    private val channel = Channel<String>(Channel.UNLIMITED)
    private val _inbound = MutableStateFlow<List<AprsMessage>>(emptyList())
    private val job: Job = scope.launch {
        inbound.collect { m ->
            add(m)
            if (m.peer.equals(callsign, ignoreCase = true)) channel.trySend(m.text)
        }
    }

    /** The inbound list is bounded: it is only the exchange's receipt, not a message store. */
    private fun add(m: AprsMessage) {
        _inbound.update { list -> (listOf(m) + list).distinctBy { it.peer to it.text }.take(MAX_INBOUND) }
    }

    override val inbound: List<AprsMessage> get() = _inbound.value

    /** Stops the inbound collector; the screen calls it when the exchange ends or a new one starts. */
    fun close() {
        if (job.isActive) job.cancel()
    }

    override fun queue(message: AprsMessage) {
        add(message)
        if (message.peer.equals(callsign, ignoreCase = true)) channel.trySend(message.text)
    }

    override fun unread(text: String): AprsMessage {
        val m = AprsMessage(true, MessageState.Unread, 0, 0, callsign, text)
        add(m)
        return m
    }

    override suspend fun nextInbound(timeoutMs: Long): String? =
        withTimeoutOrNull(timeoutMs) { channel.receive() }

    override suspend fun stop(to: String, text: String) {
        session.stopSending(to, text)
    }

    override suspend fun send(to: String, text: String): String? {
        val r = session.sendMessage(to, text)
        return (r as? SendResult.Queued)?.id?.toString()
    }

    private companion object {
        /** How many distinct inbound messages the exchange keeps; the oldest go first. */
        const val MAX_INBOUND = 50
    }
}

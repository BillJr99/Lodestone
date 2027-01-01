// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.lodestone.companion.session.KEY_KNOB
import dev.lodestone.companion.session.KeyResult
import dev.lodestone.companion.session.PttPress
import dev.lodestone.companion.session.PttUi
import dev.lodestone.companion.session.Press
import dev.lodestone.companion.session.Snapshot
import dev.lodestone.companion.session.monotonicMs
import dev.lodestone.companion.protocol.Msg
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object Keypad {
    const val KNOB = KEY_KNOB
    internal const val LONG_PRESS_MS = 700L
    private const val LONG_RELEASE_MS = 750L
    /** How often the hold button refreshes its finger token, and how old it may be before the keepalive stops. */
    internal const val PTT_TOKEN_MS = 300L
    internal const val PTT_TOKEN_FRESH_MS = 600L

    val names: Map<Int, String> = mapOf(
        0 to "SIDE1", 1 to "SIDE2", 2 to "VM", 3 to "SLOT",
        4 to "LEFT", 5 to "RIGHT", 6 to "MENU", 7 to "UP",
        8 to "DOWN", 9 to "BACK", 10 to "1", 11 to "2",
        12 to "3", 13 to "STAR", 14 to "4", 15 to "5",
        16 to "6", 17 to "0", 18 to "7", 19 to "8",
        20 to "9", 21 to "HASH",
    )

    internal fun unavailable(remoteKeys: Boolean?): String? = when (remoteKeys) {
        true -> null
        false -> KeyResult.Refused.message
        null -> "The radio did not report Remote keys."
    }

    internal fun available(remoteKeys: Boolean?, mirror: Snapshot?, now: Long): Boolean =
        remoteKeys == true && mirror != null && !mirror.expired(now)

    /** Keeps the normal Live View tick out of the one post-key refresh, including the radio's LONG hold. */
    internal class PressCycle {
        var busy = false
            private set

        suspend fun run(
            available: Boolean,
            press: Press,
            send: suspend () -> KeyResult,
            refresh: suspend () -> Unit,
        ): KeyResult? {
            if (!available || busy) return null
            busy = true
            try {
                val result = send()
                if (result !is KeyResult.NotSent) {
                    // A timeout can still mean the radio accepted LONG.
                    if (press == Press.Long && (result == KeyResult.Ok || result == KeyResult.Unknown)) {
                        delay(LONG_RELEASE_MS)
                    }
                    refresh()
                }
                return result
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun LiveKeypad(remoteKeys: Boolean?, phonePtt: Boolean?, ptt: PttUi, pttMessage: String?, mirror: Snapshot?, nowMs: Long, actions: AppActions) {
    Keypad.unavailable(remoteKeys)?.let {
        Banner(it)
        return
    }

    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val enabled = !busy && Keypad.available(remoteKeys, mirror, nowMs)

    fun send(code: Int, press: Press, steps: Int = 0) {
        if (busy || mirror == null || !Keypad.available(remoteKeys, mirror, monotonicMs())) return
        busy = true
        message = null
        scope.launch {
            try {
                message = actions.pressLiveKey(mirror, code, press, steps)?.message
            } finally {
                busy = false
            }
        }
    }

    val rows = listOf(
        listOf(6, 3, 9, 2),
        listOf(4, 7, 8, 5),
        listOf(10, 11, 12, 0),
        listOf(14, 15, 16, 1),
        listOf(18, 19, 20),
        listOf(13, 17, 21),
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionTitle("Remote keypad")
        for (row in rows) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (code in row) {
                    KeypadButton(Keypad.names.getValue(code), enabled, Modifier.weight(1f), longPress = true) { send(code, it) }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            KeypadButton("Knob left", enabled, Modifier.weight(1f)) { send(Keypad.KNOB, it, -1) }
            KeypadButton("Knob right", enabled, Modifier.weight(1f)) { send(Keypad.KNOB, it, 1) }
        }
        if (phonePtt == true) {
            PttButton(actions, ptt, pttMessage)
        }
        message?.let { Banner(it) }
    }
}

/** Hold to talk (0 9 2 6): press and hold keys the radio, letting go or a cancelled gesture releases it. */
@Composable
private fun PttButton(actions: AppActions, ptt: PttUi, pttMessage: String?) {
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    val tick = remember { java.util.concurrent.atomic.AtomicLong(monotonicMs()) }
    val enabled = ptt.disabledReason == null && !ptt.active
    val currentPtt by rememberUpdatedState(ptt)
    Column {
        Surface(
            color = if (ptt.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics(mergeDescendants = true) {
                role = Role.Button
                if (!enabled) disabled()
            }.pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    // Read the reason at press time: the gesture is not keyed on active, so Ok cannot cancel it.
                    if (currentPtt.disabledReason != null || currentPtt.active) return@awaitEachGesture
                    // The press token is made synchronously, so a quick tap releases it before pttDown sends ON.
                    val press = PttPress()
                    // The session's keepalive loop sends only while this token is fresh, so a hung UI thread stops it.
                    val refresher = scope.launch {
                        while (isActive) { tick.set(monotonicMs()); delay(Keypad.PTT_TOKEN_MS) }
                    }
                    val down = scope.async {
                        actions.pttDown(press, Msg.PTT_ACTIVE) { tick.get() + Keypad.PTT_TOKEN_FRESH_MS > monotonicMs() }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        refresher.cancel()
                        actions.pttUp(press)
                    }
                    scope.launch { message = down.await()?.message }
                }
            },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(if (ptt.active) "Keyed" else "Hold to talk", style = MaterialTheme.typography.labelMedium)
            }
        }
        (message ?: pttMessage)?.let { Banner(it) }
    }
}

@Composable
private fun KeypadButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier,
    longPress: Boolean = false,
    onPress: (Press) -> Unit,
) {
    val press by rememberUpdatedState(onPress)
    Surface(
        color = if (enabled) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.heightIn(min = 48.dp).semantics(mergeDescendants = true) {
            role = Role.Button
            if (enabled) {
                onClick { press(Press.Short); true }
                if (longPress) onLongClick { press(Press.Long); true }
            } else {
                disabled()
            }
        }.pointerInput(enabled, longPress) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown().consume()
                if (longPress) {
                    val short = withTimeoutOrNull(Keypad.LONG_PRESS_MS) {
                        val up = waitForUpOrCancellation()
                        up?.consume()
                        up != null
                    }
                    if (short == null) {
                        press(Press.Long)
                        waitForUpOrCancellation()?.consume()
                    } else if (short) {
                        press(Press.Short)
                    }
                } else {
                    waitForUpOrCancellation()?.let { it.consume(); press(Press.Short) }
                }
            }
        },
    ) {
        Box(contentAlignment = Alignment.Center) { Text(label, style = MaterialTheme.typography.labelMedium) }
    }
}

// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.data.AppPrefs
import dev.lodestone.companion.protocol.LogRecord
import dev.lodestone.companion.transport.RadioTransport
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * `lode-cancel-swallow`: a read the user leaves must stop the call. `AppActions.readLog` ran
 * `runCatching { cur().readLog() }`, which catches `CancellationException`, so a read the
 * caller had cancelled still delivered its result afterwards.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AppViewModelReadLogCancelTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    /** A transport whose connect works and whose log read never answers. */
    private class QuietLogTransport : RadioTransport {
        private val _state = MutableStateFlow(dev.lodestone.companion.transport.TransportState())
        override val state: StateFlow<dev.lodestone.companion.transport.TransportState> = _state
        override val incoming: Flow<ByteArray> = MutableStateFlow(ByteArray(0))
        var logRead = 0; private set
        override fun startScan() { _state.value = _state.value.copy(phase = dev.lodestone.companion.transport.Phase.Scanning) }
        override fun stopScan() { _state.value = _state.value.copy(phase = dev.lodestone.companion.transport.Phase.Disconnected) }
        override suspend fun connect(deviceId: String) {
            _state.value = dev.lodestone.companion.transport.TransportState(phase = dev.lodestone.companion.transport.Phase.Connected)
        }
        override suspend fun write(bytes: ByteArray) {
            val f = dev.lodestone.companion.protocol.FrameAssembler().feed(bytes).firstOrNull() ?: return
            if (f.type == dev.lodestone.companion.protocol.Msg.LOG_READ) {
                logRead++
                // No answer: the read waits until its request timeout, which the test cancels first.
            }
        }
        override fun disconnect() { _state.value = _state.value.copy(phase = dev.lodestone.companion.transport.Phase.Disconnected) }
        override suspend fun unlockFastRate(): Boolean = false
    }

    private fun model(): AppViewModel {
        lateinit var model: AppViewModel
        activity.scenario.onActivity { owner ->
            AppPrefs(owner.application).dailyCheck = false
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AppViewModel(owner.application) as T
            }
            model = ViewModelProvider(owner, factory)[AppViewModel::class.java]
        }
        return model
    }

    private fun install(model: AppViewModel, transport: QuietLogTransport): RadioSession {
        val session = RadioSession(transport, model.viewModelScope, requestTimeoutMs = 5_000, keepaliveMs = 1_000_000)
        val field = AppViewModel::class.java.getDeclaredField("session").apply { isAccessible = true }
        (field.get(model) as MutableStateFlow<RadioSession?>).value = session
        return session
    }

    @Test
    fun aReadTheUserLeavesDoesNotDeliverItsResult() {
        val model = model()
        val transport = QuietLogTransport()
        // Connected, but no handshake: the log read can go out and then wait. Session.connect would
        // hold the request lock on HELLO, so the log read would never be sent.
        runBlocking { transport.connect("00:00:00:00:00:01") }
        install(model, transport)

        val delivered = ArrayList<Result<List<LogRecord>>>()
        model.actions.readLog { delivered.add(it) }
        // idle() would also run the request timeout and deliver a failure before the cancel.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
        assertTrue("the read was made", transport.logRead > 0)

        // Leaving clears the view model scope, which is the coroutine the read runs on.
        model.viewModelScope.coroutineContext[Job]!!.cancel()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
        assertEquals("a cancelled read must not deliver", 0, delivered.size)
    }

    @Test
    fun aFailedReadDeliversTheRadiosMessage() {
        val model = model()
        install(model, QuietLogTransport())
        val delivered = ArrayList<Result<List<LogRecord>>>()
        model.actions.readLog { delivered.add(it) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, delivered.size)
        assertEquals("Link mode is not connected.", delivered[0].exceptionOrNull()?.message)
    }
}

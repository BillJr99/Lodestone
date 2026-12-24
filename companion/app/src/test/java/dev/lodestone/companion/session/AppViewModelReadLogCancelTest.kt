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
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockTransport
import dev.lodestone.companion.transport.RadioTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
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

    @Test
    fun aReadTheUserLeavesDoesNotDeliverItsResult() {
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
        val transport = QuietLogTransport()
        val scope = CoroutineScope(UnconfinedTestDispatcher())
        val session = RadioSession(transport, scope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        val field = AppViewModel::class.java.getDeclaredField("session").apply { isAccessible = true }
        (field.get(model) as MutableStateFlow<RadioSession?>).value = session
        scope.launch { session.connect(Device("00:00:00:00:00:01", "mock", -58).id, LinkMode.Link) }
        shadowOf(Looper.getMainLooper()).idle()

        val delivered = ArrayList<Result<List<LogRecord>>>()
        val job = scope.launch(Dispatchers.Main) {
            model.actions.readLog { delivered.add(it) }
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the read was made", transport.logRead > 0)

        job.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a cancelled read must not deliver", 0, delivered.size)
    }
}

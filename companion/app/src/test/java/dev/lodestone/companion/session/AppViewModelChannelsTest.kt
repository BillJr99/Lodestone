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
import dev.lodestone.companion.data.ForegroundFix
import dev.lodestone.companion.protocol.Channel
import dev.lodestone.companion.protocol.ChannelPackId
import dev.lodestone.companion.protocol.ChannelPositions
import dev.lodestone.companion.protocol.ChannelRecord
import dev.lodestone.companion.protocol.FrameAssembler
import dev.lodestone.companion.protocol.LinkCodec
import dev.lodestone.companion.protocol.Msg
import dev.lodestone.companion.protocol.Reader
import dev.lodestone.companion.protocol.Status
import dev.lodestone.companion.protocol.Writer
import dev.lodestone.companion.transport.Device
import dev.lodestone.companion.transport.LinkMode
import dev.lodestone.companion.transport.MockRadio
import dev.lodestone.companion.transport.MockTransport
import dev.lodestone.companion.transport.RadioTransport
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Real [AppViewModel] tests for `lode-slim-18b`: `loadChannelPack`, `localZoneLocate`, and
 * `AppUiState.channelsUi` backed by real [RadioSession] and fake [MockTransport] / [MockRadio].
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AppViewModelChannelsTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    private val device = Device("00:00:00:00:00:01", "mock", -58)

    private fun createModel(): AppViewModel {
        lateinit var model: AppViewModel
        activity.scenario.onActivity { owner ->
            AppPrefs(owner.application).dailyCheck = false
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AppViewModel(owner.application) as T
            }
            model = ViewModelProvider(owner, factory)[AppViewModel::class.java]
            model.actions.setDemo(true)
        }
        return model
    }

    @Suppress("UNCHECKED_CAST")
    private fun installSession(model: AppViewModel, transport: RadioTransport): RadioSession {
        val s = RadioSession(transport, model.viewModelScope, requestTimeoutMs = 1_000, keepaliveMs = 1_000_000)
        val field = AppViewModel::class.java.getDeclaredField("session").apply { isAccessible = true }
        (field.get(model) as MutableStateFlow<RadioSession?>).value = s
        return s
    }

    private fun connect(model: AppViewModel) {
        model.actions.connect(device, LinkMode.Link)
        awaitCondition("radio connected") { model.ui.value.connection.stage == Stage.Ready }
    }

    private fun awaitCondition(what: String, timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("timed out waiting for $what", predicate())
    }

    private class PositionTransport(
        private val mock: MockTransport,
        private val positions: Map<Int, Pair<Double, Double>>? = null,
    ) : RadioTransport by mock {
        override suspend fun write(bytes: ByteArray) {
            val f = FrameAssembler().feed(bytes).firstOrNull()
            if (f != null && f.type == Msg.READ_MANY && f.payload.isNotEmpty() && (f.payload[0].toInt() and 0xFF) == ChannelPositions.WHAT) {
                if (positions == null) {
                    mock.push(listOf(LinkCodec.build(f.type or LinkCodec.ANSWER, f.seq, byteArrayOf(Status.NotFound.code.toByte()))))
                    return
                }
                val r = Reader(f.payload)
                r.u8()
                val first = r.u16()
                val count = r.u16()
                val end = minOf(first + count, ChannelRecord.MAX_CHANNELS)
                val w = Writer().u16(end)
                for (idx in first until end) {
                    val coords = positions[idx] ?: continue
                    val lat = (coords.first * 1e7).toInt().toLong() and 0xFFFF_FFFFL
                    val lon = (coords.second * 1e7).toInt().toLong() and 0xFFFF_FFFFL
                    val rec = Writer().u32(lat).u32(lon).toBytes()
                    w.u16(idx).u8(rec.size).bytes(rec)
                }
                mock.push(listOf(LinkCodec.build(f.type or LinkCodec.ANSWER, f.seq, byteArrayOf(Status.Ok.code.toByte()) + w.toBytes())))
                return
            }
            mock.write(bytes)
        }
    }

    @Test fun loadChannelPackWritesCallingPackIntoFreeNumbersAndUpdatesChannelsUi() {
        val model = createModel()
        val radio = MockRadio(nearbyWritable = true)
        val mock = MockTransport(radio)
        installSession(model, mock)
        connect(model)

        model.actions.loadChannelPack(ChannelPackId.Calling.ordinal)
        awaitCondition("pack load finished") { !model.ui.value.channelsUi.packsBusy && model.ui.value.channelsUi.packsMessage != null }

        val ui = model.ui.value.channelsUi
        assertFalse(ui.packsError)
        assertEquals("Loaded 4 Calling channels into the free numbers.", ui.packsMessage)
        assertEquals(4, radio.channelWrites.size)
        val writtenFreqs = radio.channelWrites.map { (_, _, rec) ->
            val r = Reader(rec); r.u16(); r.u16(); r.u32()
        }
        assertEquals(listOf(2_960_000L, 5_252_500L, 14_652_000L, 44_600_000L), writtenFreqs)
    }

    @Test fun loadChannelPackAirbandSetsRxOnlyFlagOnEveryWrittenRecord() {
        val model = createModel()
        val radio = MockRadio(nearbyWritable = true)
        val mock = MockTransport(radio)
        installSession(model, mock)
        connect(model)

        model.actions.loadChannelPack(ChannelPackId.Airband.ordinal)
        awaitCondition("airband pack load finished") { !model.ui.value.channelsUi.packsBusy && model.ui.value.channelsUi.packsMessage != null }

        val ui = model.ui.value.channelsUi
        assertFalse(ui.packsError)
        assertEquals("Loaded 5 Airband channels into the free numbers.", ui.packsMessage)
        assertEquals(5, radio.channelWrites.size)
        for ((_, _, rec) in radio.channelWrites) {
            val r = Reader(rec)
            r.u16(); r.u16(); r.u32(); r.bytes(16)
            r.u8(); r.u8(); r.u16(); r.u16(); r.u32(); r.u8(); r.u8(); r.u8(); r.u8(); r.u8()
            assertEquals("airband pack row must carry FLAG_RX_ONLY", ChannelRecord.FLAG_RX_ONLY, r.u8())
        }
    }

    @Test fun loadChannelPackReportsErrorWhenNotEnoughFreeChannels() {
        val model = createModel()
        val radio = MockRadio(nearbyWritable = true)
        for (i in 0 until ChannelRecord.MAX_CHANNELS - 2) {
            radio.channelStore[i] = Channel(i, 0, 14_652_000L, "CH $i")
        }
        val mock = MockTransport(radio)
        installSession(model, mock)
        connect(model)

        model.actions.loadChannelPack(ChannelPackId.Calling.ordinal)
        awaitCondition("insufficient free channels error") { !model.ui.value.channelsUi.packsBusy && model.ui.value.channelsUi.packsMessage != null }

        val ui = model.ui.value.channelsUi
        assertTrue(ui.packsError)
        assertEquals("The radio has 2 free channel numbers; 4 are needed. Nothing was written.", ui.packsMessage)
        assertTrue(radio.channelWrites.isEmpty())
    }

    @Test fun loadChannelPackReportsErrorWhenUsedChannelsCannotBeRead() {
        val model = createModel()
        val mock = MockTransport(MockRadio(mode = LinkMode.Kiss))
        installSession(model, mock)

        model.actions.loadChannelPack(ChannelPackId.Calling.ordinal)
        awaitCondition("usedChannels failure") { !model.ui.value.channelsUi.packsBusy && model.ui.value.channelsUi.packsMessage != null }

        val ui = model.ui.value.channelsUi
        assertTrue(ui.packsError)
        assertEquals("The radio's channel list could not be read; nothing was written.", ui.packsMessage)
    }

    @Test fun localZoneLocateReportsMissingLocationRequest() {
        val model = createModel()
        model.locationRequest = null

        model.actions.localZoneLocate()
        shadowOf(Looper.getMainLooper()).idle()

        val ui = model.ui.value.channelsUi
        assertFalse(ui.localLocating)
        assertTrue(ui.localError)
        assertEquals("Location is not available on this phone.", ui.localMessage)
    }

    @Test fun localZoneLocatePropagatesLocationError() {
        val model = createModel()
        model.locationRequest = { _, onError -> onError("Location permission denied.") }

        model.actions.localZoneLocate()
        shadowOf(Looper.getMainLooper()).idle()

        val ui = model.ui.value.channelsUi
        assertFalse(ui.localLocating)
        assertTrue(ui.localError)
        assertEquals("Location permission denied.", ui.localMessage)
    }

    @Test fun localZoneLocateReadsPositionsFiltersWithin50KmAndSortsNearestFirst() {
        val model = createModel()
        val radio = MockRadio(nearbyWritable = true)
        val mock = MockTransport(radio)
        // Phone fix at (40.0000, -75.0000): ch 2 is ~5.5 km north, ch 0 is ~22 km north, ch 4 is ~111 km north (excluded).
        val transport = PositionTransport(
            mock,
            positions = mapOf(
                0 to (40.2000 to -75.0000),
                2 to (40.0500 to -75.0000),
                4 to (41.0000 to -75.0000),
            ),
        )
        installSession(model, transport)
        connect(model)
        model.locationRequest = { onFix, _ -> onFix(ForegroundFix(40.0000, -75.0000, 0L)) }

        model.actions.localZoneLocate()
        awaitCondition("local zone populated") { !model.ui.value.channelsUi.localLocating && model.ui.value.channelsUi.localChannels.isNotEmpty() }

        val ui = model.ui.value.channelsUi
        assertFalse(ui.localError)
        assertNull(ui.localMessage)
        assertEquals(listOf(2, 0), ui.localChannels.map { it.number })
    }

    @Test fun localZoneLocateShowsEmptyMessageWhenNoChannelWithin50Km() {
        val model = createModel()
        val radio = MockRadio(nearbyWritable = true)
        val mock = MockTransport(radio)
        val transport = PositionTransport(mock, positions = mapOf(0 to (42.0000 to -75.0000)))
        installSession(model, transport)
        connect(model)
        model.locationRequest = { onFix, _ -> onFix(ForegroundFix(40.0000, -75.0000, 0L)) }

        model.actions.localZoneLocate()
        awaitCondition("local zone empty message") { !model.ui.value.channelsUi.localLocating && model.ui.value.channelsUi.localMessage != null }

        val ui = model.ui.value.channelsUi
        assertFalse(ui.localError)
        assertTrue(ui.localChannels.isEmpty())
        assertEquals("No channel with a position is within 50 km.", ui.localMessage)
    }

    @Test fun localZoneLocateReportsErrorWhenPositionsCannotBeRead() {
        val model = createModel()
        val radio = MockRadio(nearbyWritable = true)
        val mock = MockTransport(radio)
        val transport = PositionTransport(mock, positions = null)
        installSession(model, transport)
        connect(model)
        model.locationRequest = { onFix, _ -> onFix(ForegroundFix(40.0000, -75.0000, 0L)) }

        model.actions.localZoneLocate()
        awaitCondition("local zone read error") { !model.ui.value.channelsUi.localLocating && model.ui.value.channelsUi.localMessage != null }

        val ui = model.ui.value.channelsUi
        assertTrue(ui.localError)
        assertEquals("The radio's channel positions could not be read; nothing is sorted.", ui.localMessage)
    }

    /** A radio that stops answering half way ends the pack and the local zone with a message. */
    @Test fun aSilentRadioEndsThePackAndTheLocalZone() {
        val model = createModel()
        val radio = MockRadio()
        val mock = MockTransport(radio)
        installSession(model, object : RadioTransport by mock {
            override suspend fun write(bytes: ByteArray) {
                mock.write(bytes)
                if (radio.channelWrites.size == 2) radio.mode = LinkMode.Kiss
            }
        })
        connect(model)
        fun wait() = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(30))
        model.actions.loadChannelPack(ChannelPackId.Calling.ordinal)
        wait()
        assertFalse(model.ui.value.channelsUi.packsBusy)
        assertTrue(model.ui.value.channelsUi.packsError)
        assertTrue(model.ui.value.channelsUi.packsMessage.orEmpty().contains("did not answer"))
        model.locationRequest = { onFix, _ -> onFix(ForegroundFix(40.0000, -75.0000, 0L)) }
        model.actions.localZoneLocate()
        awaitCondition("local zone ended") { !model.ui.value.channelsUi.localLocating && model.ui.value.channelsUi.localMessage != null }
        assertTrue(model.ui.value.channelsUi.localError)
    }
}

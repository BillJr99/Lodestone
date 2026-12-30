// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.rad950

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.ft8.audio.AudioSource
import dev.lodestone.companion.ft8.audio.FrameClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** One microphone: a Listen tap starts only the feature that asked for it. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class Rad950AudioVmTest {
    private class ZeroSource : AudioSource {
        override fun start(rateHz: Int) {}
        override fun read(into: ShortArray): Int {
            for (i in into.indices) into[i] = 0
            return into.size
        }
        override fun routedName() = "Zero input"
        override fun frameClock(framesRead: Long) =
            FrameClock(framesRead, SystemClock.elapsedRealtimeNanos(), SystemClock.elapsedRealtimeNanos())
        override fun stop() {}
        override fun close() {}
    }

    private fun await(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(20)
        }
        throw AssertionError("condition not met in ${timeoutMs}ms")
    }

    /** A capture whose source takes a while to close, so a handoff can be seen to overlap. */
    private class SlowSource(
        private val id: Int,
        private val events: MutableList<String>,
        private val lock: Any,
    ) : AudioSource {
        private val stopped = CountDownLatch(1)
        override fun start(rateHz: Int) { synchronized(lock) { events.add("start$id") } }
        override fun read(into: ShortArray): Int {
            stopped.await(5, TimeUnit.SECONDS)
            return -1
        }
        override fun routedName() = "Slow $id"
        override fun frameClock(framesRead: Long) =
            FrameClock(framesRead, SystemClock.elapsedRealtimeNanos(), SystemClock.elapsedRealtimeNanos())
        override fun stop() { stopped.countDown() }
        override fun close() {
            Thread.sleep(1_200)
            synchronized(lock) { events.add("close$id") }
        }
    }

    @Test fun rttyReleasesTheMicrophoneBeforeRad950Starts() {
        val events = mutableListOf<String>()
        val lock = Any()
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        var id = 0
        vm.audioSourceFactory = { SlowSource(++id, events, lock) }
        try {
            vm.actions.rttyListen(true)
            vm.onAudioPermission(true, false)
            await { synchronized(lock) { events.contains("start1") } }
            vm.actions.rad950AudioListen(true)
            vm.onAudioPermission(true, false)
            await { synchronized(lock) { events.contains("start2") } }
            val snapshot = synchronized(lock) { events.toList() }
            val closeFirst = snapshot.indexOf("close1")
            val startSecond = snapshot.indexOf("start2")
            assertTrue("second source opened before the first released: $snapshot", closeFirst in 0 until startSecond)
        } finally {
            vm.actions.rttyListen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }

    @Test fun microphoneHandoffWaitsForRelease() {
        val events = mutableListOf<String>()
        val lock = Any()
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        var id = 0
        vm.audioSourceFactory = { SlowSource(++id, events, lock) }
        try {
            vm.actions.ft8Listen(true)
            vm.onAudioPermission(true, false)
            await { synchronized(lock) { events.contains("start1") } }
            vm.actions.rad950AudioListen(true)
            vm.onAudioPermission(true, false)
            await { synchronized(lock) { events.contains("start2") } }
            val snapshot = synchronized(lock) { events.toList() }
            val closeFirst = snapshot.indexOf("close1")
            val startSecond = snapshot.indexOf("start2")
            assertTrue("second source opened before the first released: $snapshot", closeFirst in 0 until startSecond)
        } finally {
            vm.actions.ft8Listen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }

    @Test fun handoffDoesNotBlockThePermissionCaller() {
        val events = mutableListOf<String>()
        val lock = Any()
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        var id = 0
        vm.audioSourceFactory = { SlowSource(++id, events, lock) }
        try {
            vm.actions.ft8Listen(true)
            vm.onAudioPermission(true, false)
            await { synchronized(lock) { events.contains("start1") } }
            vm.actions.rad950AudioListen(true)
            val start = SystemClock.elapsedRealtime()
            vm.onAudioPermission(true, false)
            val elapsed = SystemClock.elapsedRealtime() - start
            assertTrue("onAudioPermission blocked the caller for ${elapsed}ms", elapsed < 900)
        } finally {
            vm.actions.ft8Listen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }

    @Test fun rad950ListenStartsOnlyRad950() {
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        vm.audioSourceFactory = { ZeroSource() }
        try {
            vm.actions.rad950AudioListen(true)
            vm.onAudioPermission(true, false)
            await { vm.ui.value.rad950Audio.listening }
            assertFalse(vm.ui.value.ft8.listening)
        } finally {
            vm.actions.ft8Listen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }

    @Test fun ft8ListenStartsOnlyFt8() {
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        vm.audioSourceFactory = { ZeroSource() }
        try {
            vm.actions.ft8Listen(true)
            vm.onAudioPermission(true, false)
            await { vm.ui.value.ft8.listening }
            assertFalse(vm.ui.value.rad950Audio.listening)
        } finally {
            vm.actions.ft8Listen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }

    /** A source whose close() blocks on [releaseClose] after signaling [closing]. */
    private class GatedCloseSource(
        private val id: Int,
        private val events: MutableList<String>,
        private val lock: Any,
        private val closing: CountDownLatch,
        private val releaseClose: CountDownLatch,
    ) : AudioSource {
        private val stopped = CountDownLatch(1)
        override fun start(rateHz: Int) { synchronized(lock) { events.add("start$id") } }
        override fun read(into: ShortArray): Int {
            stopped.await(5, TimeUnit.SECONDS)
            return -1
        }
        override fun routedName() = "Gated $id"
        override fun frameClock(framesRead: Long) =
            FrameClock(framesRead, SystemClock.elapsedRealtimeNanos(), SystemClock.elapsedRealtimeNanos())
        override fun stop() { stopped.countDown() }
        override fun close() {
            closing.countDown()
            releaseClose.await(5, TimeUnit.SECONDS)
            synchronized(lock) { events.add("close$id") }
        }
    }

    @Test fun stopDuringSlowHandoffPreventsStaleStart() {
        val events = mutableListOf<String>()
        val lock = Any()
        val closing = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        var id = 0
        vm.audioSourceFactory = { GatedCloseSource(++id, events, lock, closing, releaseClose) }
        try {
            vm.actions.ft8Listen(true)
            vm.onAudioPermission(true, false)
            await { synchronized(lock) { events.contains("start1") } }

            vm.actions.rad950AudioListen(true)
            vm.onAudioPermission(true, false)
            assertTrue("first source did not enter close()", closing.await(5, TimeUnit.SECONDS))

            // User taps Stop while the previous listener is still releasing the microphone.
            vm.actions.rad950AudioListen(false)
            releaseClose.countDown()
            await { synchronized(lock) { events.contains("close1") } }
            Thread.sleep(150)
            shadowOf(Looper.getMainLooper()).idle()

            val snapshot = synchronized(lock) { events.toList() }
            assertFalse("stale handoff started RAD950 after Stop: $snapshot", snapshot.contains("start2"))
            assertFalse(vm.ui.value.rad950Audio.listening)
            assertFalse(vm.ui.value.ft8.listening)
        } finally {
            releaseClose.countDown()
            vm.actions.ft8Listen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }

    @Test fun releaseTimeoutReportsErrorToRequesterNotPreviousListener() {
        val events = mutableListOf<String>()
        val lock = Any()
        val closing = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        vm.micReleaseTimeoutMs = 150L
        var id = 0
        vm.audioSourceFactory = { GatedCloseSource(++id, events, lock, closing, releaseClose) }
        try {
            vm.actions.ft8Listen(true)
            vm.onAudioPermission(true, false)
            await { synchronized(lock) { events.contains("start1") } }

            vm.actions.rad950AudioListen(true)
            vm.onAudioPermission(true, false)
            await { vm.ui.value.rad950Audio.error != null || vm.ui.value.ft8.error != null }

            assertNotNull("timeout error must be reported to requester (RAD950)", vm.ui.value.rad950Audio.error)
            assertNull("timeout error must not be reported to previous listener (FT8)", vm.ui.value.ft8.error)
            assertFalse(vm.ui.value.rad950Audio.listening)
        } finally {
            releaseClose.countDown()
            vm.actions.ft8Listen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }

    @Test fun pauseDuringPermissionDialogPreservesRequesterForGrantAndDenial() {
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        vm.audioSourceFactory = { ZeroSource() }
        try {
            vm.actions.rad950AudioListen(true)
            // Android pauses the activity while the system permission dialog is on screen.
            vm.pauseFt8Capture()
            vm.onAudioPermission(true, false)
            await { vm.ui.value.rad950Audio.listening }
            assertFalse(vm.ui.value.ft8.listening)

            vm.actions.rad950AudioListen(false)

            vm.actions.ft8Listen(true)
            vm.pauseFt8Capture()
            vm.onAudioPermission(false, true)
            await { vm.ui.value.ft8.permissionDenied }
            assertTrue(vm.ui.value.ft8.permissionPermanentlyDenied)
            assertFalse(vm.ui.value.ft8.listening)
        } finally {
            vm.actions.ft8Listen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }

    @Test fun permanentRttyDenialAlsoExplainsWhyFt8CannotListen() {
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        vm.audioSourceFactory = { ZeroSource() }
        try {
            vm.actions.rttyListen(true)
            vm.onAudioPermission(false, true)
            vm.actions.ft8Listen(true)
            vm.resolveAudioPermission(false) { error("Android already denied access") }
            await { vm.ui.value.ft8.permissionPermanentlyDenied }
            assertFalse(vm.ui.value.ft8.listening)
            // A grant from Android settings must take precedence over the earlier denial.
            vm.actions.ft8Listen(true)
            vm.resolveAudioPermission(true) { error("Already granted") }
            await { vm.ui.value.ft8.listening }
            assertFalse(vm.ui.value.ft8.permissionPermanentlyDenied)
        } finally {
            vm.actions.ft8Listen(false)
            vm.viewModelScope.cancel()
        }
    }

    @Test fun pauseThenUserCancelDropsLatePermissionGrant() {
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<Application>())
        vm.audioSourceFactory = { ZeroSource() }
        try {
            vm.actions.rad950AudioListen(true)
            vm.pauseFt8Capture()
            vm.actions.rad950AudioListen(false)
            vm.onAudioPermission(true, false)
            Thread.sleep(100)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(vm.ui.value.rad950Audio.listening)
            assertFalse(vm.ui.value.ft8.listening)
        } finally {
            vm.actions.ft8Listen(false)
            vm.actions.rad950AudioListen(false)
            vm.viewModelScope.cancel()
        }
    }
}

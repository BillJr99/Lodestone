// Copyright (c) 2026 billjr99
// SPDX-License-Identifier: MIT
package dev.lodestone.companion

import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.lodestone.companion.data.ContentResolverMemoryFileIo
import dev.lodestone.companion.data.ForegroundFix
import dev.lodestone.companion.data.MemoryFileSaver
import dev.lodestone.companion.data.ThemeChoice
import dev.lodestone.companion.guide.ShortwaveGuide
import dev.lodestone.companion.ui.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()
    private val locationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** The one location request in flight: its fix and its error. */
    private var locationCallback: ((ForegroundFix) -> Unit)? = null
    private var locationError: ((String) -> Unit)? = null
    private val coarseRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takeCoarseFix() else finishLocation("Location permission was not granted.")
    }

    /** Android 13 and later: asks once so message notifications can show. A refusal only means no notifications. */
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val pickCsv = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().take(8 * 1024 * 1024).toByteArray().toString(Charsets.UTF_8) } ?: ""
            vm.importCsv(uri.lastPathSegment?.substringAfterLast('/') ?: "file.csv", text)
        }
    }

    private val pickTle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().take(4 * 1024 * 1024).toByteArray().toString(Charsets.UTF_8) } ?: ""
            vm.importTle(uri.lastPathSegment?.substringAfterLast('/') ?: "file.tle", text)
        }
    }

    private val pickEibi = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            // The season file is Latin-1 (it carries names such as Béchar); reading it as UTF-8 would replace them.
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().take(8 * 1024 * 1024).toByteArray().toString(Charsets.ISO_8859_1) } ?: ""
            vm.importEibi(text)
        }
    }

    private val pickGuideCsv = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            locationScope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openInputStream(uri)?.use {
                            ShortwaveGuide.readCapped(it, ShortwaveGuide.MAX_BYTES + 1)
                        }
                    }.getOrNull()
                }
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "file.csv"
                if (text == null) vm.guideImportFailed(name) else vm.importGuideCsv(name, text)
            }
        }
    }

    private val pickMemory = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val text = contentResolver.openInputStream(uri)?.use {
                it.readBytes().take(8 * 1024 * 1024).toByteArray().toString(Charsets.UTF_8)
            } ?: ""
            // The destination is kept in the view model with the editor, so an activity recreate keeps it.
            vm.openMemoryEditor(uri.lastPathSegment?.substringAfterLast('/') ?: "memory.txt", text, uri)
            vm.openRoute?.invoke(Route.MemoryEditor)
        }
    }

    private val saveMemory = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = vm.memoryEditorText() ?: run { vm.memorySaveFailed("Nothing to save."); return@registerForActivityResult }
        val ok = runCatching {
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null
        }.getOrDefault(false)
        if (ok) vm.memorySaved() else vm.memorySaveFailed("The file could not be written.")
    }

    /** Writes the open dump back over itself: the old bytes are backed up, the new bytes are staged in the
     * cache first, and a failed write rolls the file back. */
    private fun saveMemoryInPlace() {
        val uri = vm.memoryUri ?: run {
            vm.memorySaveFailed("No file is open to write back. Use Save as to choose where it goes.")
            return
        }
        val text = vm.memoryEditorText() ?: run {
            vm.memorySaveFailed("The file could not be read, so nothing was written."); return
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        val io = ContentResolverMemoryFileIo(contentResolver)
        val old = io.read(uri)
        if (old == null) {
            vm.memorySaveFailed("The file could not be read, so nothing was written.")
            return
        }
        val base = uri.lastPathSegment?.substringAfterLast('/') ?: "memory"
        when (MemoryFileSaver(io, java.io.File(filesDir, "memory-backups"), cacheDir).save(uri, base, old, bytes)) {
            MemoryFileSaver.Result.SAVED -> vm.memorySaved()
            MemoryFileSaver.Result.UNCHANGED ->
                vm.memorySaveFailed("The file could not be written; the original was left unchanged.")
            MemoryFileSaver.Result.RESTORED ->
                vm.memorySaveFailed("The file could not be written; the original was restored.")
            MemoryFileSaver.Result.UNRECOVERED ->
                vm.memorySaveFailed("The file could not be written and the original could not be restored.")
        }
    }

    private var awaitingAudioPermission = false
    private var pendingAudioResult: Pair<Boolean, Boolean>? = null
    private val requestAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (awaitingAudioPermission) {
            awaitingAudioPermission = false
            val permanent = !granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            pendingAudioResult = granted to permanent
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) deliverAudioResult()
        }
    }

    private fun deliverAudioResult() {
        val (granted, permanent) = pendingAudioResult ?: return
        pendingAudioResult = null
        vm.onAudioPermission(granted, permanent)
    }

    override fun onResume() {
        super.onResume()
        deliverAudioResult()
    }

    override fun onPause() {
        vm.pauseFt8Capture()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // A dialog or another window over the app gives no ON_PAUSE: losing window focus lets go of hold to talk.
        if (!hasFocus) vm.actions.pttUp(null)
    }

    /**
     * One foreground coarse fix: ACCESS_COARSE_LOCATION, the network provider, from the existing AndroidX core
     * (LocationManagerCompat.getCurrentLocation). A fix older than 120 seconds or none at all lists nothing.
     */
    private fun takeCoarseFix() {
        val lm = getSystemService(LocationManager::class.java)
        if (lm == null || !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
            finishLocation("Location is off on this phone.")
            return
        }
        locationScope.launch {
            // One shot on the network provider; the answer comes through the consumer (the overload returns Unit).
            val deferred = CompletableDeferred<android.location.Location?>()
            val consumer = androidx.core.util.Consumer<android.location.Location?> { loc -> deferred.complete(loc) }
            @Suppress("MissingPermission")
            val signal = android.os.CancellationSignal()
            val fix = try {
                LocationManagerCompat.getCurrentLocation(lm, LocationManager.NETWORK_PROVIDER, signal, ContextCompat.getMainExecutor(this@MainActivity), consumer)
                withTimeoutOrNull(120_000) { deferred.await() }?.let {
                    ForegroundFix(it.latitude, it.longitude, it.elapsedRealtimeNanos / 1_000_000)
                }
            } catch (_: SecurityException) {
                finishLocation("Location permission is unavailable.")
                return@launch
            } finally {
                signal.cancel()
            }
            if (fix == null || fix.remainingMs(android.os.SystemClock.elapsedRealtime(), 120_000L) == 0L) {
                finishLocation("The phone gave no recent location.")
                return@launch
            }
            val cb = locationCallback
            finishLocation(null)
            cb?.invoke(fix)
        }
    }

    private fun finishLocation(why: String?) {
        val err = locationError
        locationCallback = null
        locationError = null
        if (why != null) err?.invoke(why)
    }

    override fun onDestroy() {
        vm.audioPermissionRequest = null
        vm.audioPermissionCancel = null
        locationScope.cancel()
        finishLocation("The location request ended.")
        vm.locationRequest = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        vm.picker = { pickCsv.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "*/*")) }
        vm.guidePicker = { pickGuideCsv.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "*/*")) }
        vm.tlePicker = { pickTle.launch(arrayOf("text/*", "application/json", "application/octet-stream", "*/*")) }
        vm.eibiPicker = { pickEibi.launch(arrayOf("text/*", "text/csv", "application/csv", "application/octet-stream", "*/*")) }
        vm.memoryPicker = { pickMemory.launch(arrayOf("text/*", "*/*")) }
        vm.memorySaver = { saveMemory.launch("memory.txt") }
        vm.memorySaverInPlace = { saveMemoryInPlace() }
        vm.audioPermissionRequest = {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !awaitingAudioPermission) {
                val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                vm.resolveAudioPermission(granted) {
                    awaitingAudioPermission = true
                    requestAudio.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
        vm.audioPermissionCancel = {
            awaitingAudioPermission = false
            pendingAudioResult = null
        }
        vm.locationRequest = { onFix, onError ->
            if (locationCallback != null) {
                onError("A location request is already in progress.")
            } else {
                locationCallback = onFix
                locationError = onError
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    coarseRequest.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                } else takeCoarseFix()
            }
        }
        setContent {
            val ui by vm.ui.collectAsStateWithLifecycle()
            var nav by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.listSaver(
                save = { listOf(it.tab.name, it.route?.name ?: "", it.aprs.name) },
                restore = { Nav(Tab.valueOf(it[0]), it[1].takeIf { s -> s.isNotEmpty() }?.let { s -> Route.valueOf(s) }, AprsTab.valueOf(it[2])) },
            )) { mutableStateOf(Nav()) }
            val dark = when (ui.settings.theme) { ThemeChoice.System -> isSystemInDarkTheme(); ThemeChoice.Light -> false; ThemeChoice.Dark -> true }
            val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
            LaunchedEffect(Unit) {
                val wanted = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                if (!ui.settings.demo) perms.launch(wanted)
            }
            // Live View, Terminal and the counter/tone page draw the session's screen lines; refresh about once a second while one is open and the radio is connected (the same tick moves the age shown).
            var nowMs by remember { mutableLongStateOf(dev.lodestone.companion.session.monotonicMs()) }
            val activityState by lifecycle.currentStateFlow.collectAsState()
            val refresh = autoRefreshesScreenLines(nav.route, ui.connection, activityState)
            LaunchedEffect(nav.route, refresh) {
                while (refresh) {
                    nowMs = dev.lodestone.companion.session.monotonicMs(); vm.actions.refreshScreen(); delay(1000)
                }
            }
            LifecycleResumeEffect(Unit) { vm.actions.continueInstall(); onPauseOrDispose { } }
            // A screen's button (the HF screen's "who is listed") navigates through the same state as the tabs.
            vm.openRoute = { route -> nav = nav.copy(route = route) }
            val onUpdateRoute = nav.route == Route.Update
            BackHandler(enabled = nav.route != null) { nav = nav.copy(route = if (onUpdateRoute) Route.Settings else null) }
            LodestoneTheme(dark) { AppContent(ui, nav, { nav = it }, vm.actions, nowMs) }
        }
    }
}

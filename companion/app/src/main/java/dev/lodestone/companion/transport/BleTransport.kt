// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.transport

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import dev.lodestone.companion.data.allowThrough
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.util.UUID

/**
 * The real transport: BLE to the radio's BT513 bridge. Service 0xFFE0; data characteristic 0xFFE1 takes writes
 * without response and notifies; 0xFF31 takes the optional 115200 speed unlock. The module forwards 20 bytes a
 * notification, so writes go out in 20-byte pieces with a pause (the radio paces its own answers the same way).
 *
 * The app asks for Bluetooth permissions before it uses this class (MainActivity). It has never been run against
 * a radio by the people who wrote it: see the README's verification notes.
 */
@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
class BleTransport(context: Context) : RadioTransport {
    private val app = context.applicationContext
    private val adapter: BluetoothAdapter? = (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val _state = MutableStateFlow(TransportState())
    override val state: StateFlow<TransportState> = _state
    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 512)
    override val incoming: Flow<ByteArray> = _incoming

    @Volatile private var gatt: BluetoothGatt? = null
    private var data: BluetoothGattCharacteristic? = null
    private var module: BluetoothGattCharacteristic? = null
    private var ready: CompletableDeferred<Boolean>? = null
    private var writeDone: CompletableDeferred<Unit>? = null
    private val found = LinkedHashMap<String, Device>()

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: ScanResult) {
            val name = r.scanRecord?.deviceName ?: r.device.name ?: "(unnamed)"
            found[r.device.address] = Device(r.device.address, name, r.rssi)
            _state.value = _state.value.copy(devices = found.values.sortedByDescending { it.rssi })
        }

        override fun onScanFailed(errorCode: Int) {
            _state.value = TransportState(Phase.Failed, emptyList(), null, "Bluetooth scan failed (code $errorCode).")
        }
    }

    override fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            _state.value = TransportState(Phase.Failed, emptyList(), null, "Bluetooth is off or not available on this phone.")
            return
        }
        found.clear()
        _state.value = TransportState(Phase.Scanning)
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb)
    }

    override fun stopScan() {
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCb) }
        if (_state.value.phase == Phase.Scanning) _state.value = _state.value.copy(phase = Phase.Disconnected)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) g.discoverServices()
            else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (g !== gatt) return
                ready?.complete(false)
                val wasUp = _state.value.phase == Phase.Connected
                _state.value = TransportState(if (wasUp) Phase.Disconnected else Phase.Failed, emptyList(), null,
                    if (wasUp) null else "Could not connect (status $status).")
                g.close()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            val svc = g.getService(SERVICE)
            data = svc?.getCharacteristic(DATA)
            module = svc?.getCharacteristic(MODULE) ?: g.services.firstNotNullOfOrNull { it.getCharacteristic(MODULE) }
            val d = data
            if (d == null) { ready?.complete(false); return }
            g.setCharacteristicNotification(d, true)
            val cccd = d.getDescriptor(CCCD)
            if (cccd == null) { ready?.complete(true); return }
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            else { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; @Suppress("DEPRECATION") g.writeDescriptor(cccd) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (g === gatt) ready?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (g === gatt) c.value?.let { _incoming.tryEmit(it.copyOf()) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (g === gatt) _incoming.tryEmit(value.copyOf())
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (g === gatt) writeDone?.complete(Unit)
        }
    }

    override suspend fun connect(deviceId: String) {
        stopScan()
        val device = runCatching { adapter?.getRemoteDevice(deviceId) }.getOrNull()
        if (device == null) { _state.value = TransportState(Phase.Failed, emptyList(), null, "That radio is not reachable."); return }
        val target = found[deviceId] ?: Device(deviceId, device.name ?: "walkie-talkie", 0)
        if (gatt != null) disconnect()
        _state.value = TransportState(Phase.Connecting, found.values.toList(), target)
        val r = CompletableDeferred<Boolean>().also { ready = it }
        gatt = device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE)
        val ok = allowThrough { withTimeout(15_000) { r.await() } }.getOrDefault(false)
        if (ok) _state.value = TransportState(Phase.Connected, emptyList(), target)
        else { disconnect(); _state.value = TransportState(Phase.Failed, emptyList(), null, "Connected, but the radio's Bluetooth bridge (service FFE0) did not answer.") }
    }

    override suspend fun write(bytes: ByteArray) {
        val g = gatt ?: return
        val c = data ?: return
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        var i = 0
        while (i < bytes.size) {
            val piece = bytes.copyOfRange(i, minOf(i + CHUNK, bytes.size))
            if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, piece, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            else { c.value = piece; @Suppress("DEPRECATION") g.writeCharacteristic(c) }
            i += CHUNK
            delay(CHUNK_GAP_MS)
        }
    }

    override suspend fun unlockFastRate(): Boolean {
        val g = gatt ?: return false
        val c = module ?: return false
        val random = ByteArray(15).also { SecureRandom().nextBytes(it) }
        val payload = dev.lodestone.companion.protocol.Requests.speedUnlock(random)
        val done = CompletableDeferred<Unit>().also { writeDone = it }
        if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        else { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = payload; @Suppress("DEPRECATION") g.writeCharacteristic(c) }
        return allowThrough { withTimeout(1_500) { done.await() } }.isSuccess
    }

    override fun disconnect() {
        val oldGatt = gatt
        gatt = null; data = null; module = null
        runCatching { oldGatt?.disconnect() }
        runCatching { oldGatt?.close() }
        _state.value = TransportState(Phase.Disconnected)
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val DATA: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val MODULE: UUID = UUID.fromString("0000ff31-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val CHUNK = 20
        const val CHUNK_GAP_MS = 25L
    }
}

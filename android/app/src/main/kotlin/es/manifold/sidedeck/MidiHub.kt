package es.manifold.sidedeck

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import io.flutter.plugin.common.EventChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Multi-device USB + Bluetooth LE MIDI hub for Android.
 *
 * Unlike the old single-device MidiMonitor, this opens ALL connected USB MIDI
 * output ports (so a hub with a silent EP-136 + an M-VAVE FM-1 works) and lets
 * the user scan and connect to BLE MIDI controllers (e.g. M-VAVE FM-1 running
 * Groove OS) via [MidiManager.openBluetoothDevice].
 *
 * Streams events over EventChannel("sidedeck/midi"):
 *  - {"event":"devices","devices":[{"id":..,"name":..,"transport":"usb"|"ble","address":..}]}
 *  - {"event":"device","name":..} / {"event":"none"} (compat summary)
 *  - {"event":"msg","status":..,"channel":..,"d1":..,"d2":..,"raw":..,"device":..}
 *  - {"event":"ble_scan","scanning":bool,"devices":[{"address":..,"name":..,"midiUuid":bool}]}
 *  - {"event":"error","error":..}
 */
object MidiHub : EventChannel.StreamHandler {
    private const val TAG = "sidedeck"
    private const val SCAN_TIMEOUT_MS = 10_000L
    private val BLE_MIDI_UUID: ParcelUuid =
        ParcelUuid(UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700"))

    private data class OpenConn(
        val id: Int,
        val name: String,
        val transport: String, // "usb" or "ble"
        val address: String,
        val device: MidiDevice,
        val ports: List<MidiOutputPort>,
    )

    private data class BleCandidate(
        val address: String,
        val name: String,
        val hasMidiUuid: Boolean,
    )

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var manager: MidiManager? = null
    private var sink: EventChannel.EventSink? = null
    private var registered = false

    private val conns = ConcurrentHashMap<Int, OpenConn>()
    private val openingIds = ConcurrentHashMap.newKeySet<Int>()
    private val openingAddresses = ConcurrentHashMap.newKeySet<String>()

    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private val foundBle = LinkedHashMap<String, BleCandidate>()
    private val stopScanRunnable = Runnable { stopBleScan() }

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(info: MidiDeviceInfo) {
            if (info.type == MidiDeviceInfo.TYPE_USB && info.outputPortCount > 0) {
                openUsbDevice(info)
            }
        }

        override fun onDeviceRemoved(info: MidiDeviceInfo) {
            val removed = conns.remove(info.id)
            if (removed != null) {
                closeConn(removed)
                Log.i(TAG, "midi hub: disconnected ${removed.name} (${removed.transport})")
                emitDevices()
            }
        }
    }

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            manager = appContext?.getSystemService(Context.MIDI_SERVICE) as MidiManager?
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        sink = events
        val m = manager
        if (m == null) {
            emit(mapOf("event" to "error", "error" to "This phone has no MIDI support."))
            return
        }
        if (!registered) {
            m.registerDeviceCallback(deviceCallback, main)
            registered = true
        }
        openAllUsbDevices()
        emitDevices()
    }

    override fun onCancel(arguments: Any?) {
        sink = null
        stopBleScan()
        if (registered) {
            try { manager?.unregisterDeviceCallback(deviceCallback) } catch (_: Exception) {}
            registered = false
        }
        closeAll()
    }

    fun shutdown() {
        stopBleScan()
        if (registered) {
            try { manager?.unregisterDeviceCallback(deviceCallback) } catch (_: Exception) {}
            registered = false
        }
        closeAll()
        sink = null
    }

    fun connectedDevices(): List<Map<String, Any>> =
        conns.values
            .sortedWith(compareBy({ it.transport != "ble" }, { it.name }))
            .map {
                mapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "transport" to it.transport,
                    "address" to it.address,
                )
            }

    fun hasBlePermissions(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun requiredBlePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    @SuppressLint("MissingPermission")
    fun startBleScan(activity: Activity): Map<String, Any> {
        init(activity)
        if (!hasBlePermissions(activity)) {
            activity.requestPermissions(requiredBlePermissions(), 4714)
            return mapOf("ok" to false, "permission" to true)
        }
        val btMgr = activity.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?
        val adapter = btMgr?.adapter
            ?: return mapOf("ok" to false, "error" to "This phone has no Bluetooth support.")
        if (!adapter.isEnabled) {
            return mapOf("ok" to false, "error" to "Turn on Bluetooth first.")
        }
        val leScanner = adapter.bluetoothLeScanner
            ?: return mapOf("ok" to false, "error" to "Bluetooth LE scanner is not available.")

        stopBleScan()
        foundBle.clear()

        // Also seed already-connected GATT or bonded MIDI-like LE devices in case
        // a paired controller stopped advertising.
        try {
            for (d in btMgr.getConnectedDevices(BluetoothProfile.GATT)) {
                val n = d.name?.trim().orEmpty()
                if (n.isNotEmpty()) {
                    foundBle[d.address] = BleCandidate(d.address, n, hasMidiUuid = true)
                }
            }
            for (d in adapter.bondedDevices.orEmpty()) {
                val n = d.name?.trim().orEmpty()
                if (n.isEmpty() || foundBle.containsKey(d.address)) continue
                val leCapable = d.type == BluetoothDevice.DEVICE_TYPE_LE ||
                    d.type == BluetoothDevice.DEVICE_TYPE_DUAL ||
                    d.type == BluetoothDevice.DEVICE_TYPE_UNKNOWN
                if (leCapable && looksLikeMidiName(n)) {
                    foundBle[d.address] = BleCandidate(d.address, n, hasMidiUuid = false)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "midi hub: seed ble list: $e")
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner = leScanner
        scanning = true
        try {
            // Unfiltered scan with software UUID/name matching catches peripherals
            // that omit the 128-bit MIDI UUID from primary ad packets (some M-VAVE builds).
            leScanner.startScan(null, settings, bleScanCallback)
        } catch (e: Exception) {
            scanning = false
            scanner = null
            return mapOf("ok" to false, "error" to "Could not start Bluetooth scan: ${e.message}")
        }
        main.removeCallbacks(stopScanRunnable)
        main.postDelayed(stopScanRunnable, SCAN_TIMEOUT_MS)
        emitBleScan()
        return mapOf("ok" to true)
    }

    @SuppressLint("MissingPermission")
    fun stopBleScan() {
        main.removeCallbacks(stopScanRunnable)
        if (!scanning) return
        scanning = false
        try {
            scanner?.stopScan(bleScanCallback)
        } catch (_: Exception) {}
        scanner = null
        emitBleScan()
    }

    private fun looksLikeMidiName(name: String): Boolean {
        val u = name.uppercase()
        return u.contains("MIDI") ||
            u.contains("FM-1") ||
            u.contains("FM1") ||
            u.contains("M-VAVE") ||
            u.contains("MVAVE") ||
            u.contains("SINCO") ||
            u.contains("GROOVE") ||
            u.contains("EP-") ||
            u.contains("K.O")
    }

    private val bleScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device ?: return
            val uuids = result.scanRecord?.serviceUuids.orEmpty()
            val hasMidi = uuids.any { it == BLE_MIDI_UUID }
            val name = result.scanRecord?.deviceName?.trim()
                ?.ifEmpty { d.name?.trim().orEmpty() }
                ?: d.name?.trim().orEmpty()
            if (!hasMidi && !looksLikeMidiName(name)) return
            val label = name.ifEmpty { d.address }
            val prev = foundBle[d.address]
            if (prev == null || (hasMidi && !prev.hasMidiUuid) || (prev.name == d.address && label != d.address)) {
                foundBle[d.address] = BleCandidate(d.address, label, hasMidi || (prev?.hasMidiUuid == true))
                main.post { emitBleScan() }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "midi hub: BLE scan failed code=$errorCode")
            main.post {
                stopBleScan()
                emit(mapOf("event" to "error", "error" to "Bluetooth scan failed (code $errorCode)."))
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connectBle(activity: Activity, address: String, onDone: (Map<String, Any>) -> Unit) {
        init(activity)
        if (!hasBlePermissions(activity)) {
            activity.requestPermissions(requiredBlePermissions(), 4714)
            onDone(mapOf("ok" to false, "permission" to true))
            return
        }
        val m = manager
        if (m == null) {
            onDone(mapOf("ok" to false, "error" to "This phone has no MIDI support."))
            return
        }
        val btMgr = activity.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?
        val adapter = btMgr?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onDone(mapOf("ok" to false, "error" to "Turn on Bluetooth first."))
            return
        }
        // Already open?
        val existing = conns.values.firstOrNull { it.transport == "ble" && it.address.equals(address, true) }
        if (existing != null) {
            onDone(mapOf("ok" to true, "name" to existing.name, "address" to existing.address))
            return
        }
        if (!openingAddresses.add(address)) {
            onDone(mapOf("ok" to false, "error" to "Already connecting to $address…"))
            return
        }
        stopBleScan()
        val btDevice = try {
            adapter.getRemoteDevice(address)
        } catch (e: Exception) {
            openingAddresses.remove(address)
            onDone(mapOf("ok" to false, "error" to "Invalid Bluetooth address: $address"))
            return
        }
        val fallbackName = foundBle[address]?.name ?: btDevice.name?.trim()?.ifEmpty { address } ?: address
        Log.i(TAG, "midi hub: opening BLE MIDI $fallbackName ($address)")
        m.openBluetoothDevice(btDevice, { d ->
            openingAddresses.remove(address)
            if (d == null) {
                Log.w(TAG, "midi hub: failed to open BLE MIDI $fallbackName")
                onDone(
                    mapOf(
                        "ok" to false,
                        "error" to "Could not connect BLE MIDI to $fallbackName. Make sure Bluetooth MIDI is on in Groove OS.",
                    ),
                )
                return@openBluetoothDevice
            }
            val info = d.info
            val name = nameOf(info, fallbackName)
            val ports = openOutputPorts(d, name)
            if (ports.isEmpty()) {
                try { d.close() } catch (_: Exception) {}
                onDone(mapOf("ok" to false, "error" to "$name has no readable MIDI output port."))
                return@openBluetoothDevice
            }
            val conn = OpenConn(
                id = info.id,
                name = name,
                transport = "ble",
                address = address,
                device = d,
                ports = ports,
            )
            conns.put(info.id, conn)?.let { closeConn(it) }
            Log.i(TAG, "midi hub: connected BLE MIDI $name (${ports.size} port(s))")
            emitDevices()
            onDone(mapOf("ok" to true, "name" to name, "address" to address))
        }, main)
    }

    fun disconnectBle(address: String) {
        val targets = conns.values.filter {
            it.transport == "ble" && (address.isEmpty() || it.address.equals(address, true))
        }
        for (c in targets) {
            conns.remove(c.id)
            closeConn(c)
            Log.i(TAG, "midi hub: closed BLE MIDI ${c.name}")
        }
        if (targets.isNotEmpty()) emitDevices()
    }

    @Suppress("DEPRECATION")
    private fun usbDevices(m: MidiManager): List<MidiDeviceInfo> {
        val all = if (Build.VERSION.SDK_INT >= 33) {
            m.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM).toList()
        } else {
            m.devices.toList()
        }
        return all.filter { it.type == MidiDeviceInfo.TYPE_USB && it.outputPortCount > 0 }
    }

    private fun openAllUsbDevices() {
        val m = manager ?: return
        for (info in usbDevices(m)) {
            openUsbDevice(info)
        }
    }

    private fun openUsbDevice(info: MidiDeviceInfo) {
        val m = manager ?: return
        if (conns.containsKey(info.id) || !openingIds.add(info.id)) return
        m.openDevice(info, { d ->
            openingIds.remove(info.id)
            if (d == null) {
                Log.w(TAG, "midi hub: could not open USB MIDI ${nameOf(info, "USB MIDI")}")
                return@openDevice
            }
            if (sink == null) {
                try { d.close() } catch (_: Exception) {}
                return@openDevice
            }
            val name = nameOf(info, "USB MIDI device")
            val ports = openOutputPorts(d, name)
            if (ports.isEmpty()) {
                try { d.close() } catch (_: Exception) {}
                return@openDevice
            }
            val conn = OpenConn(
                id = info.id,
                name = name,
                transport = "usb",
                address = "",
                device = d,
                ports = ports,
            )
            conns.put(info.id, conn)?.let { closeConn(it) }
            Log.i(TAG, "midi hub: listening to USB MIDI $name (${ports.size} port(s))")
            emitDevices()
        }, main)
    }

    private fun openOutputPorts(d: MidiDevice, deviceName: String): List<MidiOutputPort> {
        val count = d.info.outputPortCount
        val opened = ArrayList<MidiOutputPort>(count)
        for (i in 0 until count) {
            val p = try { d.openOutputPort(i) } catch (_: Exception) { null }
            if (p != null) {
                p.connect(Parser(deviceName) { msg -> main.post { emit(msg) } })
                opened.add(p)
            }
        }
        return opened
    }

    private fun nameOf(info: MidiDeviceInfo, fallback: String): String {
        val p = info.properties
        return p.getString(MidiDeviceInfo.PROPERTY_NAME)?.trim()?.ifEmpty { null }
            ?: p.getString(MidiDeviceInfo.PROPERTY_PRODUCT)?.trim()?.ifEmpty { null }
            ?: fallback
    }

    private fun closeConn(c: OpenConn) {
        for (p in c.ports) {
            try { p.close() } catch (_: Exception) {}
        }
        try { c.device.close() } catch (_: Exception) {}
    }

    private fun closeAll() {
        val list = conns.values.toList()
        conns.clear()
        for (c in list) closeConn(c)
    }

    private fun emitDevices() {
        val list = connectedDevices()
        emit(mapOf("event" to "devices", "devices" to list))
        if (list.isEmpty()) {
            emit(mapOf("event" to "none"))
        } else {
            val label = list.joinToString(", ") { "${it["name"]}" }
            emit(mapOf("event" to "device", "name" to label))
        }
    }

    private fun emitBleScan() {
        val list = foundBle.values
            .sortedWith(compareBy({ !it.hasMidiUuid }, { it.name.lowercase() }))
            .map {
                mapOf(
                    "address" to it.address,
                    "name" to it.name,
                    "midiUuid" to it.hasMidiUuid,
                )
            }
        emit(mapOf("event" to "ble_scan", "scanning" to scanning, "devices" to list))
    }

    private fun emit(map: Map<String, Any>) {
        sink?.success(map)
    }

    /**
     * Turns raw MIDI bytes into whole channel messages. Handles running status,
     * skips SysEx, and drops real-time clock / active sensing bytes.
     */
    private class Parser(
        private val deviceName: String,
        private val out: (Map<String, Any>) -> Unit,
    ) : MidiReceiver() {
        private var status = 0
        private val data = IntArray(2)
        private var have = 0
        private var inSysex = false

        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            for (i in offset until offset + count) feed(msg[i].toInt() and 0xFF)
        }

        private fun needed(s: Int) = when (s and 0xF0) {
            0xC0, 0xD0 -> 1
            else -> 2
        }

        private fun feed(b: Int) {
            if (b >= 0xF8) return // real-time: clock, start/stop, active sensing
            if (b == 0xF0) { inSysex = true; return }
            if (b == 0xF7) { inSysex = false; return }
            if (inSysex) return
            if (b >= 0x80) {
                status = if (b < 0xF0) b else 0
                have = 0
                return
            }
            if (status == 0) return
            data[have++] = b
            if (have < needed(status)) return
            val n = have
            have = 0
            val bytes = listOf(status) + data.take(n)
            out(
                mapOf(
                    "event" to "msg",
                    "status" to (status and 0xF0),
                    "channel" to (status and 0x0F) + 1,
                    "d1" to data[0],
                    "d2" to if (n > 1) data[1] else 0,
                    "raw" to bytes.joinToString(" ") { "%02X".format(it) },
                    "device" to deviceName,
                ),
            )
        }
    }
}

package com.cyborgsystems.bluechip.mythosui

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

/**
 * BLE Nordic UART Service (NimBLE ble_serial on the board).
 * RX 6E400002 = phone -> board (write), TX 6E400003 = board -> phone (notify).
 * An unexpected disconnect retries every 2 s until close().
 * Permissions are checked by MainActivity before any call.
 */
@SuppressLint("MissingPermission")
class BleLink(private val ctx: Context, private val l: Link.Listener) : Link {
    companion object {
        val NUS: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RX: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val RETRY_MS = 2000L
        const val SCAN_MS = 15000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private val q = ArrayDeque<ByteArray>()
    private var busy = false
    private var addr: String? = null
    private var name = ""
    @Volatile var fast = true               // "High-Speed BLE": high-priority interval + 2M PHY
    private var want = false
    override var up = false
        private set

    val enabled get() = adapter?.isEnabled == true

    /** Connect screen: "none" (no Bluetooth), "off" or "on" */
    fun btState(): String = when { adapter == null -> "none"; adapter.isEnabled -> "on"; else -> "off" }

    /* ---------- scan ---------- */
    private var scanning = false
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val rec = r.scanRecord
            val n = rec?.deviceName ?: r.device.name
            val uart = rec?.serviceUuids?.contains(ParcelUuid(NUS)) == true
            l.onDevice(r.device.address, n ?: "", r.rssi, uart)
        }
        override fun onScanFailed(code: Int) { l.onError("BLE scan failed ($code)"); stopScan() }
    }
    private val scanStop = Runnable { stopScan() }

    fun scan(on: Boolean) = main.post { if (on) startScan() else stopScan() }

    private fun startScan() {
        val sc = adapter?.bluetoothLeScanner ?: run { l.onError("Bluetooth is off"); return }
        if (scanning) return
        val s = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        sc.startScan(null, s, scanCb)
        scanning = true
        l.onScan(true)
        main.postDelayed(scanStop, SCAN_MS)
    }

    private fun stopScan() {
        main.removeCallbacks(scanStop)
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
        l.onScan(false)
    }

    /* ---------- connection ---------- */
    fun connect(address: String, devName: String) = main.post {
        stopScan()
        shut()
        addr = address; name = devName.ifEmpty { address }; want = true
        open()
    }

    private val retry = Runnable { if (want) open() }

    private fun open() {
        val a = adapter ?: return
        if (!a.isEnabled) { l.onState("lost", "$name - Bluetooth is off"); main.postDelayed(retry, RETRY_MS); return }
        l.onState("connecting", name)
        gatt = a.getRemoteDevice(addr).connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun shut() {
        main.removeCallbacks(retry)
        up = false
        rxChar = null
        synchronized(q) { q.clear(); busy = false }
        gatt?.let { try { it.disconnect() } catch (_: Exception) {}; try { it.close() } catch (_: Exception) {} }
        gatt = null
    }

    private fun lost() {
        shut()
        if (want) { l.onState("lost", "$name - reconnecting"); main.postDelayed(retry, RETRY_MS) }
        else l.onState("idle", "")
    }

    override fun close() { main.post { if (gatt != null) Dbg.i { "ble:$name: disconnect by user" }; want = false; stopScan(); shut(); l.onState("idle", "") } }

    fun release() { main.post { want = false; stopScan(); shut() } }

    /* GATT callbacks arrive on a binder thread: hop to main for state changes */
    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) = main.post {
            if (g != gatt) return@post
            if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                Dbg.i { "ble:$name: link up, negotiating" }
                if (!g.requestMtu(247)) g.discoverServices()
            } else {
                Dbg.i { "ble:$name: disconnected - GATT status $status (8 = timeout, 19 = closed by board, 133 = connect failed)" }
                lost()
            }
        }.let {}

        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) = main.post {
            if (g != gatt) return@post
            mtu = if (status == BluetoothGatt.GATT_SUCCESS) m else 23
            if (fast) {                                     // 2-4x throughput, more battery
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                Dbg.i { "ble:$name: high speed requested" }
            }
            g.discoverServices()
        }.let {}

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = main.post {
            if (g != gatt) return@post
            val svc = g.getService(NUS)
            val rx = svc?.getCharacteristic(RX)
            val tx = svc?.getCharacteristic(TX)
            if (rx == null || tx == null) {
                want = false; shut()
                l.onError("$name has no Nordic UART service"); l.onState("idle", ""); return@post
            }
            rxChar = rx
            g.setCharacteristicNotification(tx, true)
            val d = tx.getDescriptor(CCCD)
            if (d == null) ready() else writeDesc(g, d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        }.let {}

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = main.post {
            if (g == gatt && !up) ready()
        }.let {}

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == TX) l.onData(value)               // Android 13+
        }

        @Deprecated("pre-Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && c.uuid == TX) c.value?.let { l.onData(it.copyOf()) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            synchronized(q) { busy = false }
            pump()
        }
    }

    private fun ready() {
        up = true
        Dbg.i { "ble:$name: connected, MTU $mtu" }
        l.onState("connected", "ble:$name")
    }

    /* ---------- write: chunks of MTU-3, one GATT write at a time ---------- */
    override fun write(b: ByteArray) {
        if (!up) return
        val n = (mtu - 3).coerceAtLeast(20)
        synchronized(q) { var i = 0; while (i < b.size) { q.addLast(b.copyOfRange(i, minOf(b.size, i + n))); i += n } }
        pump()
    }

    private fun pump() {
        val g = gatt ?: return
        val c = rxChar ?: return
        val chunk: ByteArray
        synchronized(q) {
            if (busy || q.isEmpty()) return
            chunk = q.removeFirst(); busy = true
        }
        val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (!writeChar(g, c, chunk, type)) {                // stack busy: try again shortly
            synchronized(q) { q.addFirst(chunk); busy = false }
            main.postDelayed({ pump() }, 20)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeChar(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray, type: Int): Boolean =
        if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, v, type) == BluetoothStatusCodes.SUCCESS
        else { c.writeType = type; c.value = v; g.writeCharacteristic(c) }

    @Suppress("DEPRECATION")
    private fun writeDesc(g: BluetoothGatt, d: BluetoothGattDescriptor, v: ByteArray) {
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, v) else { d.value = v; g.writeDescriptor(d) }
    }
}

package com.cyborgsystems.bluechip.mythosui

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.concurrent.Executors

/**
 * USB serial (CDC-ACM, CP210x, CH34x, FTDI, ...). After an unplug it waits for
 * the device to come back and reconnects, until close().
 */
class UsbLink(private val ctx: Context, private val l: Link.Listener) : Link {
    private val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private val permAction = ctx.packageName + ".USB_PERMISSION"
    private val tx = Executors.newSingleThreadExecutor()
    private var port: UsbSerialPort? = null
    private var io: SerialInputOutputManager? = null
    private var dev: UsbDevice? = null
    private var want = false            // user wants a connection (reconnect on re-plug)
    private var gen = 0                 // ignores callbacks from an old port
    override var up = false
        private set

    private val rcv = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d = i.usbDevice()
            when (i.action) {
                permAction ->
                    if (want && d != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) open(d)
                    else if (want) { want = false; l.onError("USB permission denied"); l.onState("idle", "") }
                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    if (d != null && d.deviceName == dev?.deviceName) lost("unplugged")
                UsbManager.ACTION_USB_DEVICE_ATTACHED ->
                    if (want && !up) connect()
            }
        }
    }

    init {
        val f = IntentFilter().apply {
            addAction(permAction)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rcv, f, Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(rcv, f)
    }

    private fun driverFor(d: UsbDevice): UsbSerialDriver? =
        UsbSerialProber.getDefaultProber().probeDevice(d)
            ?: if ((0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_COMM })
                CdcAcmSerialDriver(d) else null

    /** the device of a USB_DEVICE_ATTACHED intent is really plugged in and is a serial device */
    fun attached(d: UsbDevice?): Boolean = d != null && um.deviceList[d.deviceName]?.let { driverFor(it) != null } == true

    /** a serial-capable device is plugged in (Connect screen: "Device ready") */
    fun present(): Boolean = um.deviceList.values.any { driverFor(it) != null }

    @Synchronized
    fun connect() {
        want = true
        if (up) return
        val d = um.deviceList.values.firstOrNull { driverFor(it) != null }
        if (d == null) { l.onState("lost", "USB - plug the board in"); return }
        if (um.hasPermission(d)) { open(d); return }
        l.onState("connecting", "USB")
        val flags = PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        um.requestPermission(d, PendingIntent.getBroadcast(ctx, 0, Intent(permAction).setPackage(ctx.packageName), flags))
    }

    @Synchronized
    private fun open(d: UsbDevice) {
        if (up) return
        val drv = driverFor(d) ?: return
        val conn = um.openDevice(d) ?: run { l.onError("USB: cannot open device"); l.onState("lost", "USB"); return }
        val p = drv.ports[0]
        try {
            p.open(conn)
            try { p.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE) } catch (_: Exception) {}  // line coding only (UART bridges); no control lines
            // DTR / RTS are never touched: on the ESP32-S3 USB Serial/JTAG they reset the chip
        } catch (e: Exception) {
            try { p.close() } catch (_: Exception) {}
            l.onError("USB: " + e.message); l.onState("lost", "USB"); return
        }
        val g = ++gen
        port = p; dev = d; up = true
        Dbg.i { "usb:${d.deviceName}: connected" }
        io = SerialInputOutputManager(p, object : SerialInputOutputManager.Listener {
            override fun onNewData(data: ByteArray) { if (g == gen) l.onData(data) }
            override fun onRunError(e: Exception) { if (g == gen) lost(e.toString()) }
        }).also { it.start() }
        l.onState("connected", "usb:" + d.deviceName)        // device path, e.g. /dev/bus/usb/001/002
    }

    @Synchronized
    private fun shut() {
        gen++
        up = false
        try { io?.stop() } catch (_: Exception) {}
        try { port?.close() } catch (_: Exception) {}
        io = null; port = null; dev = null
    }

    @Synchronized
    private fun lost(why: String) {
        if (!up) return
        Dbg.i { "usb:${dev?.deviceName}: disconnected - $why" }
        shut()
        if (want) l.onState("lost", "USB - waiting for the board") else l.onState("idle", "")
    }

    /** a serial line break of ms milliseconds, queued after any pending writes */
    fun brk(ms: Int) {
        val p = port ?: return
        tx.execute {
            try { p.setBreak(true); Thread.sleep(ms.toLong()); p.setBreak(false) }
            catch (e: Exception) { Dbg.i { "usb: break failed - $e" }; try { p.setBreak(false) } catch (_: Exception) {} }
        }
    }

    override fun write(b: ByteArray) {
        val p = port ?: return
        tx.execute { try { p.write(b, 2000) } catch (_: Exception) {} }
    }

    @Synchronized
    override fun close() {
        if (up) Dbg.i { "usb:${dev?.deviceName}: disconnect by user" }
        want = false
        shut()
        l.onState("idle", "")
    }

    fun release() {
        want = false
        shut()
        try { ctx.unregisterReceiver(rcv) } catch (_: Exception) {}
        tx.shutdown()
    }
}

@Suppress("DEPRECATION")
fun Intent.usbDevice(): UsbDevice? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    else getParcelableExtra(UsbManager.EXTRA_DEVICE)

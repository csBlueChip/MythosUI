package com.cyborgsystems.bluechip.mythosui

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.os.Process
import android.os.SystemClock
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import java.net.Inet4Address
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * The terminal UI is assets/index.html in a WebView; this class only moves
 * bytes. JS -> Kotlin: window.Native.*   Kotlin -> JS: window.WT.*
 */
class MainActivity : Activity(), Link.Listener {
    private companion object { const val REQ_LOCATION = 2; const val REQ_NOTIFY = 3 }
    private var keepAlive = false           // "Telnet KeepAlive" setting
    private var keepScreen = false          // "Keep Screen On" setting
    private var linkUp = false

    /** screen stays on only while the setting is on and a link is connected */
    private fun screenSync() {
        if (keepScreen && linkUp) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private var keepRunning = false

    private lateinit var web: WebView
    private lateinit var usb: UsbLink
    private lateinit var ble: BleLink
    private lateinit var tcp: TcpLink
    private var link: Link? = null
    private var usbOnReady = false          // launched by plugging the board in
    private var pendingBle: (() -> Unit)? = null
    private val utf8 = Utf8Stream()
    private val split = RxSplitter(
        { t -> val s = utf8.decode(t); if (s.isNotEmpty()) js("WT.rx(${q(s)})") },
        { f -> js("WT.frame('${Base64.encodeToString(f, Base64.NO_WRAP)}')") },
    )

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)   // chrome://inspect: debug builds only
        usb = UsbLink(this, this)
        ble = BleLink(this, this)
        tcp = TcpLink(this)
        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#111111"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true            // localStorage: history and settings
            settings.allowFileAccess = false             // pages come from AssetServer only
            settings.allowContentAccess = false
            settings.setGeolocationEnabled(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            webViewClient = AssetServer(this@MainActivity)   // blocks navigation and every other request
            addJavascriptInterface(Bridge(), "Native")
        }
        setContentView(web)
        usbOnReady = intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && usb.attached(intent.usbDevice())
        web.loadUrl(AssetServer.START)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        // only a real, attached serial device (any app can send this intent)
        if (i.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && usb.attached(i.usbDevice()) && link?.up != true) useUsb()
    }

    /* ---------- Telnet KeepAlive ---------- */
    private var background = false
    private var tcpUp = false
    private val KEEP_TIMEOUT_MS = 5 * 60 * 1000L
    /** KeepAlive on, app in the background, link down for 5 min (e.g. board off): close, then drop the notification */
    private val keepTimeout = Runnable {
        if (keepRunning && background && !tcpUp) {
            Dbg.i { "keepalive: link down for 5 min in the background - closing" }
            tcp.pause()                     // closes the link first; its "idle" stops the service; reconnects on return
        }
    }
    private fun keepTimer() {
        web.removeCallbacks(keepTimeout)
        if (keepRunning && background && !tcpUp) web.postDelayed(keepTimeout, KEEP_TIMEOUT_MS)
    }

    override fun onStop() {
        super.onStop()
        background = true
        keepTimer()
        if (!keepAlive && link === tcp && !isChangingConfigurations) tcp.pause()    // clean disconnect
    }

    override fun onStart() {
        super.onStart()
        background = false
        web.removeCallbacks(keepTimeout)
        tcp.resume()                        // only if pause() closed it
    }

    /** foreground service while telnet is up (or retrying) and KeepAlive is on */
    private fun keepSync(info: String = "") {
        val want = keepAlive && link === tcp && tcp.active
        if (want == keepRunning) return
        keepRunning = want
        val i = Intent(this, KeepService::class.java)
        if (want) { i.putExtra(KeepService.EXTRA_TEXT, info.ifEmpty { "telnet" }); startForegroundService(i) }
        else stopService(i)
    }

    override fun onDestroy() {
        if (keepRunning) stopService(Intent(this, KeepService::class.java))
        usb.release(); ble.release(); tcp.release()
        web.destroy()
        super.onDestroy()
    }

    /** one link at a time: close the previous one when switching */
    private fun switchTo(l: Link) {
        val old = link
        if (old != null && old !== l) old.close()
        link = l
    }

    private fun useUsb() {
        switchTo(usb)
        usb.connect()
    }

    /* ---------- Kotlin -> JS ---------- */
    private fun q(s: String) = JSONObject.quote(s)
    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    override fun onState(state: String, info: String) {
        if (state == "connected") { split.reset(); utf8.reset() }   // nothing half-received from the last link
        runOnUiThread {
            linkUp = state == "connected"
            screenSync()
            if (link === tcp) tcpUp = state == "connected"
            keepSync(info)
            keepTimer()
        }
        js("WT.state(${q(state)},${q(info)})")
    }
    override fun onData(b: ByteArray) = split.feed(b)
    override fun onError(msg: String) = js("WT.error(${q(msg)})")
    override fun onDevice(addr: String, name: String, rssi: Int, uart: Boolean) =
        js("WT.dev(${q(addr)},${q(name)},$rssi,${if (uart) 1 else 0})")
    override fun onScan(on: Boolean) = js("WT.scan($on)")

    /* ---------- BLE permissions ---------- */
    private fun withBle(f: () -> Unit) {
        val need = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { pendingBle = f; requestPermissions(missing.toTypedArray(), 1); return }
        if (!ble.enabled) {
            onError("Bluetooth is off")
            try { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } catch (_: Exception) {}
            return
        }
        f()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (code == REQ_LOCATION || code == REQ_NOTIFY) return   // location: polled; notify: service runs either way
        val f = pendingBle; pendingBle = null
        if (f != null && res.isNotEmpty() && res.all { it == PackageManager.PERMISSION_GRANTED }) withBle(f)
        else onError("Bluetooth permission denied")
    }

    /* ---------- Connect screen: state of the three modes ---------- */
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun locationOn(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
        else @Suppress("DEPRECATION") (Settings.Secure.getInt(contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0)
    }

    /** {on, conn, ip, gw, cidr, ssid, ssidState: ok | perm | location | unknown} */
    @Suppress("DEPRECATION")
    private fun wifiJson(): JSONObject {
        val j = JSONObject()
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        j.put("on", wm.isWifiEnabled)
        val net = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        j.put("conn", net != null)
        if (net != null) cm.getLinkProperties(net)?.let { lp ->
            lp.linkAddresses.firstOrNull { it.address is Inet4Address }?.let { j.put("ip", it.address.hostAddress); j.put("cidr", it.prefixLength) }
            lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.let { j.put("gw", it.gateway!!.hostAddress) }
        }
        when {
            !granted(Manifest.permission.ACCESS_FINE_LOCATION) -> j.put("ssidState", "perm")
            !locationOn() -> j.put("ssidState", "location")
            else -> {
                val s = wm.connectionInfo?.ssid?.trim('"')
                if (s.isNullOrEmpty() || s == "<unknown ssid>") j.put("ssidState", "unknown")
                else { j.put("ssidState", "ok"); j.put("ssid", s) }
            }
        }
        return j
    }

    private fun btOnPrompt() {
        try { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } catch (_: Exception) {}
    }

    /* ---------- JS -> Kotlin (called on a WebView thread) ---------- */
    inner class Bridge {
        @JavascriptInterface fun ready() = runOnUiThread {
            if (usbOnReady) { usbOnReady = false; useUsb() }
        }
        @JavascriptInterface fun usbConnect() = runOnUiThread { useUsb() }
        @JavascriptInterface fun bleScan(on: Boolean) = runOnUiThread {
            if (on) withBle { ble.scan(true) } else ble.scan(false)
        }
        @JavascriptInterface fun bleConnect(addr: String, name: String) = runOnUiThread {
            withBle {
                switchTo(ble)
                ble.connect(addr, name)
            }
        }
        @JavascriptInterface fun tcpConnect(host: String, port: Int, telnet: Boolean) = runOnUiThread {
            switchTo(tcp)
            tcp.connect(host.trim(), port, telnet)
        }
        /** Connect screen poll: {usb, bt, wifi} */
        @JavascriptInterface fun status(): String =
            JSONObject().put("usb", usb.present()).put("bt", ble.btState()).put("wifi", wifiJson()).toString()

        @JavascriptInterface fun version(): String =
            try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }

        /** BLE [Enable]: Android's "turn on Bluetooth" prompt (needs BLUETOOTH_CONNECT first on 12+) */
        @JavascriptInterface fun btEnable() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
                pendingBle = { btOnPrompt() }
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT), 1)
            } else btOnPrompt()
        }

        /** WiFi [Enable]: Android's Wi-Fi panel / settings */
        @JavascriptInterface fun wifiEnable() = runOnUiThread {
            val i = if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS)
            try { startActivity(i) } catch (_: Exception) {}
        }

        /** SSID [Enable]: ask for location; refused twice (no more prompts) -> app settings; location off -> its settings */
        @JavascriptInterface fun ssidEnable() = runOnUiThread {
            val fine = Manifest.permission.ACCESS_FINE_LOCATION
            val prefs = getPreferences(Context.MODE_PRIVATE)
            try {
                when {
                    granted(fine) -> if (!locationOn()) startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    prefs.getBoolean("locAsked", false) && !shouldShowRequestPermissionRationale(fine) ->
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    else -> {
                        prefs.edit().putBoolean("locAsked", true).apply()
                        requestPermissions(arrayOf(fine, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOCATION)
                    }
                }
            } catch (_: Exception) {}
        }

        /** "Telnet KeepAlive" switch; ask: request the notification permission (Android 13+) */
        @JavascriptInterface fun setKeepAlive(on: Boolean, ask: Boolean) = runOnUiThread {
            keepAlive = on
            if (on && ask && Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
            keepSync()
        }

        @JavascriptInterface fun sdkInt(): Int = Build.VERSION.SDK_INT

        /** [Clear permissions]: forget "already asked"; 13+: revoke runtime permissions and restart, older: app settings */
        @JavascriptInterface fun clearPerms() = runOnUiThread {
            getPreferences(Context.MODE_PRIVATE).edit().clear().apply()
            if (Build.VERSION.SDK_INT < 33) {
                try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
                return@runOnUiThread
            }
            val runtime = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS).filter { granted(it) }
            Dbg.i { "clear permissions: $runtime, restarting" }
            if (runtime.isNotEmpty()) revokeSelfPermissionsOnKill(runtime)   // applied when the app's process dies
            // relaunch ~1.5 s after this process is gone
            val again = PendingIntent.getActivity(this@MainActivity, 1,
                packageManager.getLaunchIntentForPackage(packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE)
            (getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                .set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1500, again)
            usb.release(); ble.release(); tcp.release()
            finishAndRemoveTask()
            web.postDelayed({ Process.killProcess(Process.myPid()) }, 300)
        }

        @JavascriptInterface fun setKeepScreenOn(on: Boolean) = runOnUiThread { keepScreen = on; screenSync() }

        @JavascriptInterface fun disconnect() = runOnUiThread { link?.close() }
        @JavascriptInterface fun write(s: String) { link?.write(s.toByteArray(Charsets.UTF_8)) }
    }
}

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
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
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
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * The terminal UI is assets/index.html in a WebView; this class only moves
 * bytes. JS -> Kotlin: window.Native.*   Kotlin -> JS: window.WT.*
 */
class MainActivity : Activity(), Link.Listener {
    private companion object { const val REQ_LOCATION = 2; const val REQ_NOTIFY = 3; const val REQ_SAVE = 10; const val REQ_LOAD = 11; const val REQ_PEM = 12; const val EXTRA_SID = "sid"; const val GITHUB_URL = "https://github.com/csBlueChip/MythosUI" }
    private var pickerOpen = false          // Android's file picker is up: not "leaving the app"
    private var pendingSave: String? = null
    private var keepAlive = false           // "Telnet KeepAlive" setting
    private var keepScreen = false          // "Keep Screen On" setting
    private var linkUp = false
    private var webUp = false               // the board's web page is open

    /** screen stays on only while the setting is on and a link is connected */
    private fun screenSync() {
        if (keepScreen && (linkUp || webUp)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private var keepRunning = false

    private lateinit var web: WebView
    private lateinit var browser: WebBrowser       // the board's web page (Protocol: Web)
    private var pendingPem: String? = null
    private lateinit var usb: UsbLink
    private lateinit var ble: BleLink
    private lateinit var tcp: TcpLink
    private var link: Link? = null
    private var usbOnReady = false          // launched by plugging the board in
    private var launchSid = ""              // opened from a home-screen shortcut: its session ID

    /** a shortcut carries only an ID; the snapshot stays in the page's private storage */
    private fun validSid(s: String?) = s != null && Regex("^[a-z0-9]{1,40}$").matches(s)
    private fun sidOf(i: Intent?): String = i?.getStringExtra(EXTRA_SID)?.takeIf { validSid(it) } ?: ""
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
        tcp = TcpLink(this, this)
        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#111111"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true            // localStorage: history and settings
            settings.allowFileAccess = false             // pages come from AssetServer only
            settings.allowContentAccess = false
            settings.setGeolocationEnabled(false)
            settings.safeBrowsingEnabled = false         // no Google lookups
            noFormData(settings)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS   // no autofill (content-autofill.googleapis.com)
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            webViewClient = AssetServer(this@MainActivity)   // blocks navigation and every other request
            addJavascriptInterface(Bridge(), "Native")
        }
        val root = FrameLayout(this)
        root.addView(web)
        setContentView(root)
        browser = WebBrowser(this, root, { js(it) }, { i, req ->
            pickerOpen = true
            try { startActivityForResult(i, req); true } catch (e: Exception) { pickerOpen = false; false }
        }, { up -> webUp = up; screenSync() }) { web.settings.textZoom }

        usbOnReady = intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && usb.attached(intent.usbDevice())
        launchSid = sidOf(intent)
        web.loadUrl(AssetServer.START)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        val sid = sidOf(i)
        if (sid.isNotEmpty()) {                 // another shortcut tapped while open: start that session
            link?.close(); link = null
            launchSid = sid
            web.loadUrl(AssetServer.START)
            return
        }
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
        if (!keepAlive && link === tcp && !isChangingConfigurations && !pickerOpen) tcp.pause()    // clean disconnect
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

    @Deprecated("Activity result API without AndroidX")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        when (code) {
            WebBrowser.REQ_UPLOAD -> { pickerOpen = false; browser.uploaded(result, data); return }
            WebBrowser.REQ_DL -> { pickerOpen = false; browser.downloadTo(if (result == RESULT_OK) data?.data else null); return }
            REQ_PEM -> {
                pickerOpen = false
                val uri = data?.data
                val t = pendingPem; pendingPem = null
                if (result != RESULT_OK || uri == null || t == null) return
                val ok = try { contentResolver.openOutputStream(uri, "wt")!!.use { it.write(t.toByteArray()) }; true } catch (e: Exception) { false }
                Toast.makeText(this, if (ok) "Exported" else "Export failed", Toast.LENGTH_SHORT).show()
                return
            }
        }
        if (code != REQ_SAVE && code != REQ_LOAD) return
        pickerOpen = false
        val uri = data?.data
        if (result != RESULT_OK || uri == null) { js("WT.cfgDone(false,${q("cancelled")})"); return }
        try {
            if (code == REQ_SAVE) {
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write((pendingSave ?: "").toByteArray(Charsets.UTF_8)) }
                pendingSave = null
                js("WT.cfgDone(true,${q("saved")})")
            } else {
                val t = contentResolver.openInputStream(uri)!!.use { s ->
                    val b = s.readBytes()
                    if (b.size > 1_000_000) throw Exception("file too big")
                    String(b, Charsets.UTF_8)
                }
                js("WT.cfgLoaded(${q(t)})")
            }
        } catch (e: Exception) { js("WT.cfgDone(false,${q(e.message ?: "error")})") }
    }

    /* Back button: the page decides (closes the top screen, asks to disconnect, or exits) */
    @Deprecated("predictive back is not enabled; onBackPressed still works")
    @Suppress("DEPRECATION")
    override fun onBackPressed() { if (!browser.back()) js("WT.back()") }

    /** WebView never stores what is typed into its forms (deprecated, but still honoured on older Android) */
    @Suppress("DEPRECATION")
    private fun noFormData(s: android.webkit.WebSettings) { s.saveFormData = false }

    /* volume keys: font size while the terminal is showing, volume otherwise */
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (browser.visible && (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            browser.zoomStep(if (code == KeyEvent.KEYCODE_VOLUME_UP) 10 else -10)    // the web page's text size
            return true
        }
        if (termVisible && (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            js("WT.vol(${if (code == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1})")
            return true
        }
        return super.onKeyDown(code, e)
    }
    override fun onKeyUp(code: Int, e: KeyEvent): Boolean =
        if ((termVisible || browser.visible) && (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)) true
        else super.onKeyUp(code, e)

    override fun onDestroy() {
        browser.close(false)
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
    @Volatile private var engine = true     // "Mythos Engine": off = plain serial terminal (no frame extraction)
    @Volatile private var hex = false        // hex mode (plain terminal): raw bytes to the page
    @Volatile private var termVisible = true // no screen over the terminal: volume keys change the font
    override fun onData(b: ByteArray) {
        if (!engine && hex) js("WT.hex('${Base64.encodeToString(b, Base64.NO_WRAP)}')")
        else if (engine) split.feed(b)
        else { val s = utf8.decode(b); if (s.isNotEmpty()) js("WT.rx(${q(s)})") }
    }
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
        // the real Wi-Fi network: a VPN (e.g. Rethink) also reports Wi-Fi, but has no gateway of its own
        val net = cm.allNetworks.firstOrNull {
            val c = cm.getNetworkCapabilities(it)
            c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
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

    /* ---------- home-screen shortcuts ---------- */
    private val shortcuts get() = getSystemService(ShortcutManager::class.java)

    private fun shortcutInfo(id: String, label: String, png: String, rank: Int = 0): ShortcutInfo? {
        val raw = png.substringAfter("base64,", "")
        val bmp = try { Base64.decode(raw, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) } } catch (e: IllegalArgumentException) { null }
            ?: return null
        val name = label.take(24).ifBlank { "MythosUI" }
        return ShortcutInfo.Builder(this, id)
            .setShortLabel(name)
            .setLongLabel(name)
            .setIcon(Icon.createWithAdaptiveBitmap(bmp))
            .setRank(rank)
            .setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(EXTRA_SID, id))
            .build()
    }

    /* ---------- JS -> Kotlin (called on a WebView thread) ---------- */
    inner class Bridge {
        @JavascriptInterface fun ready() = runOnUiThread {
            if (usbOnReady) { usbOnReady = false; useUsb() }
        }
        @JavascriptInterface fun usbConnect() = runOnUiThread { useUsb() }
        @JavascriptInterface fun launchSid(): String = launchSid
        /** new: Android's "Add to home screen?" prompt; update: change an existing one */
        @JavascriptInterface fun pinShortcut(id: String, label: String, png: String, update: Boolean): Boolean {
            if (!validSid(id)) return false
            val sm = shortcuts ?: return false
            val info = shortcutInfo(id, label, png) ?: return false
            return try {
                if (update) { sm.updateShortcuts(listOf(info)); true }
                else sm.isRequestPinShortcutSupported && sm.requestPinShortcut(info, null)
            } catch (e: Exception) { Dbg.i { "shortcut: $e" }; false }
        }
        /** long-press list: [{id, label, png}], newest first */
        @JavascriptInterface fun setRecent(json: String) {
            val sm = shortcuts ?: return
            try {
                val a = org.json.JSONArray(json)
                val max = minOf(4, sm.maxShortcutCountPerActivity)
                val list = (0 until minOf(a.length(), max)).mapNotNull { n ->
                    val o = a.getJSONObject(n)
                    val id = o.getString("id")
                    if (!validSid(id)) null
                    else shortcutInfo(id, o.getString("label"), o.getString("png"), n)
                }
                sm.dynamicShortcuts = list
            } catch (e: Exception) { Dbg.i { "recent: $e" } }
        }
        @JavascriptInterface fun pinnedIds(): String =
            org.json.JSONArray((shortcuts?.pinnedShortcuts ?: emptyList()).map { it.id }).toString()
        @JavascriptInterface fun disableShortcut(id: String) {
            try { shortcuts?.disableShortcuts(listOf(id), "This session no longer exists") } catch (e: Exception) { Dbg.i { "disable: $e" } }
        }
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

        @JavascriptInterface fun setEngine(on: Boolean) { if (on != engine) { split.reset(); engine = on } }
        @JavascriptInterface fun setHex(on: Boolean) { if (!on && hex) utf8.reset(); hex = on }
        @JavascriptInterface fun setTermVisible(on: Boolean) { termVisible = on }
        @JavascriptInterface fun setBleFast(on: Boolean) { ble.fast = on }

        /** share the log: written to the cache, offered read-only through LogProvider */
        @JavascriptInterface fun share(text: String) = runOnUiThread {
            try {
                LogProvider.file(cacheDir).writeText(text)
                val uri = Uri.parse("content://${LogProvider.authority(packageName)}/${LogProvider.NAME}")
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, "MythosUI log")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(send, "Share log"))
            } catch (e: Exception) { onError("share failed: ${e.message}") }
        }

        @JavascriptInterface fun setKeepScreenOn(on: Boolean) = runOnUiThread { keepScreen = on; screenSync() }

        @JavascriptInterface fun disconnect() = runOnUiThread { link?.close() }
        @JavascriptInterface fun write(s: String) { link?.write(s.toByteArray(Charsets.UTF_8)) }
        /** exact bytes (hex shortcut buttons) */
        @JavascriptInterface fun writeBytes(b64: String) { link?.write(Base64.decode(b64, Base64.DEFAULT)) }

        /** Special: Brk. Returns what the log shows. */
        @JavascriptInterface fun sendBreak(ms: Int): String {
            val l = link
            return when {
                l === usb && usb.up -> { usb.brk(ms.coerceIn(1, 99999)); "BRK $ms ms" }
                l === tcp && tcp.up && tcp.telnetMode -> { tcp.telnetBreak(); "IAC BRK" }
                else -> "BRK ignored"
            }
        }

        /** Back on the Connect screen: leave the app */
        @JavascriptInterface fun exitApp() = runOnUiThread { finish() }
        /** (i) screen: the project page in the browser. Fixed address: the page can't choose it. */
        @JavascriptInterface fun openGithub() = runOnUiThread {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)).addCategory(Intent.CATEGORY_BROWSABLE)) }
            catch (e: Exception) { Dbg.i { "github: $e" } }
        }

        /* ---------- the board's web page, and remembered certificates ---------- */
        /** opts: {nav, zoom, font, gx, gy} */
        @JavascriptInterface fun webOpen(url: String, opts: String) = runOnUiThread {
            if (link?.up == true) link?.close()
            val why = browser.open(url, opts)
            if (why.isNotEmpty()) js("WT.webFailed(${q(why)})")
        }
        @JavascriptInterface fun webClose() = runOnUiThread { browser.close(true) }
        @JavascriptInterface fun webShow(opts: String) = runOnUiThread { browser.show(opts) }
        @JavascriptInterface fun certAnswer(choice: String) = runOnUiThread { browser.answer(choice) }
        /** [{t, info...}] */
        @JavascriptInterface fun certList(): String {
            val a = org.json.JSONArray()
            browser.store.all.keys.sorted().forEach { t ->
                try { a.put(WebBrowser.info(Base64.decode(browser.store.getString(t, ""), 0)).put("t", t)) } catch (e: Exception) { Dbg.i { "cert $t: $e" } }
            }
            return a.toString()
        }
        @JavascriptInterface fun certDelete(json: String) {
            val a = org.json.JSONArray(json)
            browser.store.edit().apply { for (i in 0 until a.length()) remove(a.getString(i)) }.apply()
        }
        /** one .pem file with the chosen certificates, via Android's "Save as" */
        @JavascriptInterface fun certExport(json: String) = runOnUiThread {
            val a = org.json.JSONArray(json)
            val sb = StringBuilder()
            for (i in 0 until a.length()) {
                val t = a.getString(i)
                val b = browser.store.getString(t, null) ?: continue
                sb.append("# ").append(t).append('\n').append(WebBrowser.pem(Base64.decode(b, 0)))
            }
            if (sb.isEmpty()) return@runOnUiThread
            pendingPem = sb.toString()
            pickerOpen = true
            val name = if (a.length() == 1) "MythosUI-" + a.getString(0).replace(Regex("[^A-Za-z0-9.-]"), "_") + ".pem" else "MythosUI-certs.pem"
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/x-pem-file").putExtra(Intent.EXTRA_TITLE, name)
            try { startActivityForResult(i, REQ_PEM) } catch (e: Exception) { pickerOpen = false; pendingPem = null }
        }

        /** Save: Android's "Save as" screen; the page's JSON is written to the chosen file */
        @JavascriptInterface fun saveCfg(text: String, name: String) = runOnUiThread {
            pendingSave = text
            pickerOpen = true
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name)
            try { startActivityForResult(i, REQ_SAVE) } catch (e: Exception) { pickerOpen = false; js("WT.cfgDone(false,${q("no file picker: ${e.message}")})") }
        }
        /** Load: Android's file picker; the file's text goes back to the page */
        @JavascriptInterface fun loadCfg() = runOnUiThread {
            pickerOpen = true
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            try { startActivityForResult(i, REQ_LOAD) } catch (e: Exception) { pickerOpen = false; js("WT.cfgDone(false,${q("no file picker: ${e.message}")})") }
        }
    }
}

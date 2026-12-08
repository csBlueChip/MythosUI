package com.cyborgsystems.bluechip.mythosui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * In-app browser for the board's own web page (WiFi tab, Protocol: Web).
 * A second WebView, separate from the terminal page: no JS bridge, no file or content access,
 * no autofill. Its traffic is tied to the board's Wi-Fi (works while Android says "no internet")
 * and it can only reach addresses inside that Wi-Fi's subnet. Self-signed certificates are asked
 * about and can be remembered (pinned per address:port). Cookies, cache and the pages' storage
 * are cleared when it closes.
 */
class WebBrowser(
    private val act: Activity,
    private val root: FrameLayout,
    private val js: (String) -> Unit,
    private val pick: (Intent, Int) -> Boolean,     // start a system picker; false if none
    private val onUp: (Boolean) -> Unit,            // open / closed (Keep Screen On)
    private val textScale: () -> Int,               // the terminal page's text zoom, % (includes the phone's Font size)
) {
    companion object {
        const val REQ_UPLOAD = 20
        const val REQ_DL = 21
        private const val ORANGE = 0xFFDC6E14.toInt()

        fun x509(der: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

        fun fp(der: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02X".format(it) }

        private fun rdn(p: X500Principal, key: String): String {
            val m = Regex("""(?:^|,)$key=((?:\\.|[^,])*)""").find(p.getName(X500Principal.RFC2253)) ?: return ""
            return m.groupValues[1].replace(Regex("""\\(.)"""), "$1")
        }

        /** the fields the certificate screens show */
        fun info(der: ByteArray): JSONObject {
            val c = x509(der)
            val d = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val now = Date()
            val key = when (val k = c.publicKey) {
                is RSAPublicKey -> "RSA ${k.modulus.bitLength()}"
                is ECPublicKey -> "EC P-${k.params.curve.field.fieldSize}"
                else -> k.algorithm
            }
            return JSONObject()
                .put("cn", rdn(c.subjectX500Principal, "CN"))
                .put("o", rdn(c.subjectX500Principal, "O"))
                .put("issuer", if (c.subjectX500Principal == c.issuerX500Principal) "(self signed)" else rdn(c.issuerX500Principal, "CN"))
                .put("from", d.format(c.notBefore))
                .put("to", d.format(c.notAfter))
                .put("exp", now.before(c.notBefore) || now.after(c.notAfter))
                .put("key", key)
                .put("fp", fp(der))
        }

        fun pem(der: ByteArray): String =
            "-----BEGIN CERTIFICATE-----\n" + Base64.encodeToString(der, Base64.NO_WRAP).chunked(64).joinToString("\n") +
            "\n-----END CERTIFICATE-----\n"
    }

    /* remembered certificates: "host:port" -> DER (base64), private storage */
    val store = act.getSharedPreferences("certs", Context.MODE_PRIVATE)

    private val cm = act.getSystemService(ConnectivityManager::class.java)
    private var box: FrameLayout? = null
    private var gear: TextView? = null
    private var eng = false                             // Mythos Engine on: the page follows the terminal's text
    private var size = 0                                // the terminal's font size, px (Engine on)
    private var fontKey = ""                            // "" = the page's own fonts (Mythos Engine off)
    private var lineH = ""                              // the terminal's line spacing (Mythos Engine on)
    private var offZoom = 0                             // Engine off: text size set with the volume keys, % (0 = the phone's)
    /** Engine on: 100 (the size goes in --ui-size); Engine off: the volume-key text size, else the phone's */
    private fun zoomNow() = if (eng) 100 else (if (offZoom > 0) offZoom else textScale()).coerceIn(50, 300)
    private var content: LinearLayout? = null           // [bar] + page
    private var bar: LinearLayout? = null
    private var backBtn: TextView? = null
    private var dp: (Int) -> Int = { it }
    private var view: WebView? = null
    private var addr: TextView? = null
    private var nav = false
    private var net: Network? = null
    private var subnets: List<Pair<ByteArray, Int>> = emptyList()
    private val okHosts = ConcurrentHashMap<String, Boolean>()
    private val origins = ConcurrentHashMap.newKeySet<String>()
    private val onceOk = ConcurrentHashMap<String, String>()        // "Use Once": target -> fingerprint
    private class Ask(val target: String, val der: ByteArray, val h: SslErrorHandler)
    private val asks = ArrayList<Ask>()
    private var asking: Ask? = null
    private var upload: ValueCallback<Array<Uri>>? = null
    private var dlUrl: String? = null

    val open get() = box != null
    val visible get() = box?.visibility == View.VISIBLE

    /* the terminal's fonts, offered to the board's page at a fixed path on its own origin */
    private val FONT_PATH = "/__mythosui/font"
    private val FONT_FILES = mapOf("cascadia" to ("fonts/CascadiaMono-Regular.woff2" to "font/woff2"),
                                   "dejavu" to ("fonts/DejaVuSansMono.ttf" to "font/ttf"))
    private val FONT_GENERIC = setOf("monospace", "sans-serif", "serif")

    /**
     * The board's UI-size contract (board pages 0.8.14+): with the Mythos Engine on, the app sets
     * --ui-size, --ui-font and --ui-lh on <html> and fires "resize"; the page scales and re-flows
     * itself. Engine off: they are removed and the page uses its own defaults. Pages that don't
     * use the variables are left as they are. Run by the app, not by the page.
     */
    private fun applyUi() {
        val w = view ?: return
        val on = eng && size in 6..64
        val px = Math.round(size * textScale() / 10.0) / 10.0     // as big as the terminal really shows it
        val family = when {
            !on -> ""
            FONT_FILES.containsKey(fontKey) -> "\"MythosUIFont\", monospace"
            fontKey in FONT_GENERIC -> fontKey
            else -> ""
        }
        val face = if (on && FONT_FILES.containsKey(fontKey)) "@font-face{font-family:\"MythosUIFont\";src:url(\"$FONT_PATH\")}" else ""
        val lh = if (on && Regex("""^\d(\.\d{1,2})?$""").matches(lineH)) lineH else ""
        val q = { t: String -> JSONObject.quote(t) }
        w.evaluateJavascript("(function(){var r=document.documentElement,i='__mythosui_font',e=document.getElementById(i);" +
            "function v(k,x){if(x)r.style.setProperty(k,x);else r.style.removeProperty(k);}" +
            "v('--ui-size',${q(if (on) "${px}px" else "")});v('--ui-font',${q(family)});v('--ui-lh',${q(lh)});" +
            "var f=${q(face)};if(!f){if(e)e.remove();}else{if(!e){e=document.createElement('style');e.id=i;(document.head||r).appendChild(e);}e.textContent=f;}" +
            "window.dispatchEvent(new Event('resize'));})()", null)
    }

    private fun opts(json: String) {
        try {
            val o = JSONObject(json)
            eng = o.optBoolean("eng", false)
            size = o.optInt("size", 0)
            offZoom = o.optInt("zoom", 0)
            fontKey = o.optString("font", "")
            lineH = o.optString("lh", "")
        } catch (e: Exception) { Dbg.i { "web opts: $e" } }
    }

    /** volume keys: Engine on = the terminal's font size (the page follows); Engine off = the page's text size */
    fun zoomStep(d: Int): Boolean {
        val w = view ?: return false
        if (!visible) return false
        if (eng) { js("WT.vol(${if (d > 0) 1 else -1})"); return true }
        offZoom = (zoomNow() + d).coerceIn(50, 300)          // Engine off: text size, both ways (zooming can't go below 100 %)
        w.settings.textZoom = offZoom
        js("WT.webZoom($offZoom)")
        return true
    }

    /* ---------- the board's network ---------- */
    private fun wifiNet(): Network? {
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            if (!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (cm.getLinkProperties(n)?.linkAddresses?.any { it.address is Inet4Address } == true) return n
        }
        return null
    }

    private fun inSubnet(a: InetAddress): Boolean {
        val b = (a as? Inet4Address)?.address ?: return false
        return subnets.any { TcpLink.sameSubnet(it.first, b, it.second) }
    }

    /** only addresses in the Wi-Fi's subnet (names are resolved on the Wi-Fi). Background threads only. */
    private fun allowed(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        okHosts[host]?.let { return it }
        val ok = try {
            val n = net ?: return false
            val a = if (Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(host)) arrayOf(InetAddress.getByName(host)) else n.getAllByName(host)
            a.isNotEmpty() && a.all { inSubnet(it) }
        } catch (e: Exception) { false }
        okHosts[host] = ok
        if (!ok) Dbg.i { "web: blocked $host" }
        return ok
    }

    private fun target(u: Uri): String = "${u.host}:${if (u.port > 0) u.port else if (u.scheme == "https") 443 else 80}"

    /* ---------- open / close ---------- */
    /** "" when open, else why not */
    fun open(url: String, optJson: String): String {
        close(false)
        val u = Uri.parse(url)
        if ((u.scheme != "http" && u.scheme != "https") || u.host.isNullOrEmpty()) return "bad address"
        val n = wifiNet() ?: return "no Wi-Fi"
        net = n
        subnets = cm.getLinkProperties(n)?.linkAddresses
            ?.mapNotNull { la -> (la.address as? Inet4Address)?.let { it.address to la.prefixLength } } ?: emptyList()
        cm.bindProcessToNetwork(n)              // this browser's traffic goes over the board's Wi-Fi
        nav = try { JSONObject(optJson).optBoolean("nav", false) } catch (e: Exception) { false }
        opts(optJson)

        val dp = { v: Int -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), act.resources.displayMetrics).toInt() }
        val w = WebView(act).apply {
            setBackgroundColor(Color.parseColor("#111111"))
            settings.javaScriptEnabled = true           // the board's page needs it
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setGeolocationEnabled(false)
            settings.safeBrowsingEnabled = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mediaPlaybackRequiresUserGesture = true
            settings.setSupportZoom(true)               // pinch-zoom (this browser only)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.textZoom = zoomNow()
            @Suppress("DEPRECATION") settings.saveFormData = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            webViewClient = Client()
            webChromeClient = Chrome()
            setDownloadListener { dUrl, _, cd, mime, _ -> download(dUrl, cd, mime) }
        }
        this.dp = dp
        val b = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#111111")) }
        b.addView(w, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val f = FrameLayout(act)
        f.addView(b, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val g = gearView(f, optJson, dp)
        f.addView(g, FrameLayout.LayoutParams(dp(40), dp(40)))
        root.addView(f, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        box = f; view = w; gear = g; content = b
        addr = null; bar = null; backBtn = null
        setNav(nav, url)
        onUp(true)
        Dbg.i { "web: open $url" }
        w.loadUrl(url)
        return ""
    }

    /** closes and forgets everything the pages left behind (not remembered certificates) */
    fun close(tell: Boolean) {
        val w = view ?: return
        asking?.h?.cancel(); asks.forEach { it.h.cancel() }; asking = null; asks.clear()
        upload?.onReceiveValue(null); upload = null
        w.stopLoading()
        w.clearHistory(); w.clearCache(true); w.clearFormData(); w.clearSslPreferences()
        CookieManager.getInstance().removeAllCookies(null)
        origins.forEach { WebStorage.getInstance().deleteOrigin(it) }     // only the board's pages, not the terminal's
        origins.clear(); okHosts.clear(); onceOk.clear()
        root.removeView(box)
        w.destroy()
        box = null; view = null; addr = null; net = null; gear = null; content = null; bar = null; backBtn = null
        cm.bindProcessToNetwork(null)
        onUp(false)
        Dbg.i { "web: closed" }
        if (tell) js("WT.webClosed()")
    }

    /** back key: true if the browser used it */
    fun back(): Boolean {
        val b = box ?: return false
        if (b.visibility != View.VISIBLE) return false          // a prompt is up: the page handles it
        if (nav && view?.canGoBack() == true) { view?.goBack(); return true }
        b.visibility = View.INVISIBLE
        js("WT.webAsk()")                                       // "Disconnect?"
        return true
    }

    /** the 3D key look: lit top edge, dark bottom; pushed in while pressed */
    private fun key(): android.graphics.drawable.StateListDrawable {
        fun face(top: String, bot: String, edge: String) = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor(top), Color.parseColor(bot))
        ).apply { cornerRadius = dp(6).toFloat(); setStroke(dp(1), Color.parseColor(edge)) }
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), face("#1e1e1e", "#2e2e2e", "#151515"))
            addState(intArrayOf(), face("#404040", "#262626", "#4a4a4a"))
        }
    }

    /** navigation bar (Mythos Engine off): [<] [reload]  address  [X] */
    private fun setNav(on: Boolean, url: String?) {
        val c = content ?: return
        nav = on
        if (!on) { bar?.let { c.removeView(it) }; bar = null; addr = null; backBtn = null; return }
        if (bar != null) return
        val nb = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1e1e1e")); setPadding(dp(4), 0, dp(6), 0)
        }
        fun btn(t: String, f: () -> Unit) = TextView(act).apply {
            text = t; setTextColor(ORANGE); textSize = 15f; gravity = Gravity.CENTER
            background = key(); setOnClickListener { f() }
        }
        fun lp(start: Int) = LinearLayout.LayoutParams(dp(34), dp(28)).apply { marginStart = dp(start) }
        val bk = btn("\u25C0") { if (view?.canGoBack() == true) view?.goBack() }
        nb.addView(bk, lp(0))
        nb.addView(btn("\u21BB") { view?.reload() }, lp(4))
        val a = TextView(act).apply {
            setTextColor(Color.parseColor("#aaaaaa")); textSize = 13f; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
            typeface = android.graphics.Typeface.MONOSPACE; text = url ?: view?.url ?: ""
        }
        nb.addView(a, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8); marginEnd = dp(6) })
        nb.addView(btn("\u2715") { box?.visibility = View.INVISIBLE; js("WT.webAsk()") }, lp(0))   // "Disconnect?"
        c.addView(nb, 0, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
        bar = nb; addr = a; backBtn = bk
        backSync()
    }
    /** [<] greyed when there is no previous page */
    private fun backSync() {
        val b = backBtn ?: return
        val can = view?.canGoBack() == true
        b.isEnabled = can; b.alpha = if (can) 1f else 0.35f
    }

    /** back from a prompt or Settings; Settings may have changed the Engine, font or line spacing */
    fun show(optJson: String = "") {
        val b = box ?: return
        if (optJson.isNotEmpty()) {
            opts(optJson)
            setNav(try { JSONObject(optJson).optBoolean("nav", false) } catch (e: Exception) { false }, null)
            view?.settings?.textZoom = zoomNow()
            applyUi()
        }
        b.visibility = View.VISIBLE
    }

    /* ---------- the floating Settings button: tap = Settings, long-press = drag ---------- */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun gearView(parent: FrameLayout, optJson: String, dp: (Int) -> Int): TextView {
        val o = try { JSONObject(optJson) } catch (e: Exception) { JSONObject() }
        val gx = o.optDouble("gx", -1.0); val gy = o.optDouble("gy", -1.0)
        val g = TextView(act).apply {
            text = "\u2699"; textSize = 22f; gravity = Gravity.CENTER; setTextColor(ORANGE); alpha = 0.5f
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor("#333333")); setStroke(dp(1), Color.parseColor("#555555"))
            }
            contentDescription = "Settings"
        }
        val m = dp(8)
        fun place() {                                   // remembered as fractions of the free space
            val fw = (parent.width - g.width - 2 * m).coerceAtLeast(1); val fh = (parent.height - g.height - 2 * m).coerceAtLeast(1)
            g.translationX = m + (if (gx in 0.0..1.0) gx * fw else fw.toDouble()).toFloat()        // default: bottom-right,
            g.translationY = m + (if (gy in 0.0..1.0) gy * fh else (fh - dp(40)).coerceAtLeast(0).toDouble()).toFloat()   // above the Send button's spot
        }
        parent.post { place() }
        val slop = android.view.ViewConfiguration.get(act).scaledTouchSlop
        var x0 = 0f; var y0 = 0f; var tx0 = 0f; var ty0 = 0f; var moved = false; var drag = false
        val lp = Runnable { drag = true; g.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }
        g.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    x0 = e.rawX; y0 = e.rawY; tx0 = g.translationX; ty0 = g.translationY; moved = false; drag = false
                    g.alpha = 1f; g.postDelayed(lp, 500)
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - x0; val dy = e.rawY - y0
                    if (drag) {
                        g.translationX = (tx0 + dx).coerceIn(m.toFloat(), (parent.width - g.width - m).toFloat())
                        g.translationY = (ty0 + dy).coerceIn(m.toFloat(), (parent.height - g.height - m).toFloat())
                    } else if (Math.abs(dx) > slop || Math.abs(dy) > slop) { moved = true; g.removeCallbacks(lp) }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    g.removeCallbacks(lp); g.alpha = 0.5f
                    if (drag) {
                        val fw = (parent.width - g.width - 2 * m).coerceAtLeast(1); val fh = (parent.height - g.height - 2 * m).coerceAtLeast(1)
                        js("WT.webGear(${(g.translationX - m) / fw},${(g.translationY - m) / fh})")
                    } else if (!moved && e.actionMasked == android.view.MotionEvent.ACTION_UP) {
                        box?.visibility = View.INVISIBLE
                        js("WT.webSettings()")
                    }
                    drag = false
                }
            }
            true
        }
        return g
    }

    /* ---------- certificates ---------- */
    private fun derOf(c: SslCertificate): ByteArray? =
        if (Build.VERSION.SDK_INT >= 29) c.x509Certificate?.encoded
        else SslCertificate.saveState(c).getByteArray("x509-certificate")

    private fun nextAsk() {
        if (asking != null || asks.isEmpty()) return
        val a = asks.removeAt(0)
        val f = fp(a.der)
        if (onceOk[a.target] == f || store.getString(a.target, null)?.let { fp(Base64.decode(it, 0)) } == f) { a.h.proceed(); nextAsk(); return }
        asking = a
        val o = JSONObject().put("t", a.target).put("cur", info(a.der))
        val old = store.getString(a.target, null)
        if (old != null) o.put("mode", "chg").put("old", info(Base64.decode(old, 0))) else o.put("mode", "new")
        box?.visibility = View.INVISIBLE
        js("WT.cert(${JSONObject.quote(o.toString())})")
    }

    /** the page's answer: no | reject | once | keep | update */
    fun answer(choice: String) {
        val a = asking ?: return
        asking = null
        val f = fp(a.der)
        when (choice) {
            "once" -> onceOk[a.target] = f
            "keep", "update" -> store.edit().putString(a.target, Base64.encodeToString(a.der, Base64.NO_WRAP)).apply()
        }
        val ok = choice == "once" || choice == "keep" || choice == "update"
        if (ok) a.h.proceed() else a.h.cancel()
        // the same answer covers anything else waiting for this address
        asks.filter { it.target == a.target && fp(it.der) == f }.forEach { if (ok) it.h.proceed() else it.h.cancel(); asks.remove(it) }
        show()
        if (!ok && view?.canGoBack() != true) { close(true); return }  // the first page refused: nothing to show
        nextAsk()
    }

    /* ---------- downloads: Android's "Save as", fetched over the board's Wi-Fi ---------- */
    private fun download(url: String, cd: String?, mime: String?) {
        if (!url.startsWith("http:") && !url.startsWith("https:") && !url.startsWith("data:")) {
            Toast.makeText(act, "This kind of download isn't supported", Toast.LENGTH_SHORT).show(); return
        }
        dlUrl = url
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, URLUtil.guessFileName(url, cd, mime))
        if (!pick(i, REQ_DL)) dlUrl = null
    }

    private fun trustFor(target: String): Pair<SSLContext, HostnameVerifier> {
        val sys = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().first()
        fun accepted(c: X509Certificate): Boolean {
            val f = fp(c.encoded)
            return onceOk[target] == f || store.getString(target, null)?.let { fp(Base64.decode(it, 0)) } == f
        }
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, a: String) = sys.checkClientTrusted(chain, a)
            override fun checkServerTrusted(chain: Array<X509Certificate>, a: String) {
                try { sys.checkServerTrusted(chain, a) } catch (e: Exception) { if (chain.isEmpty() || !accepted(chain[0])) throw e }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = sys.acceptedIssuers
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        val hv = HostnameVerifier { h, s ->
            (s.peerCertificates.firstOrNull() as? X509Certificate)?.let { accepted(it) } == true ||
                HttpsURLConnection.getDefaultHostnameVerifier().verify(h, s)
        }
        return ctx to hv
    }

    fun downloadTo(uri: Uri?) {
        val url = dlUrl ?: return
        dlUrl = null
        if (uri == null) return
        Thread {
            val msg = try {
                act.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                    if (url.startsWith("data:")) {
                        val body = url.substringAfter(',')
                        out.write(if (url.substringBefore(',').endsWith(";base64")) Base64.decode(body, 0) else Uri.decode(body).toByteArray())
                    } else {
                        val u = Uri.parse(url)
                        if (!allowed(u.host)) throw Exception("outside the board's network")
                        val c = (net ?: throw Exception("browser closed")).openConnection(URL(url)) as HttpURLConnection
                        CookieManager.getInstance().getCookie(url)?.let { c.setRequestProperty("Cookie", it) }
                        if (c is HttpsURLConnection) trustFor(target(u)).let { c.sslSocketFactory = it.first.socketFactory; c.hostnameVerifier = it.second }
                        c.connectTimeout = 10000; c.readTimeout = 30000
                        try {
                            if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode}")
                            c.inputStream.use { it.copyTo(out) }
                        } finally { c.disconnect() }
                    }
                }
                "Saved"
            } catch (e: Exception) { Dbg.i { "web: download $e" }; "Download failed: ${e.message}" }
            act.runOnUiThread { Toast.makeText(act, msg, Toast.LENGTH_SHORT).show() }
        }.start()
    }

    /* ---------- uploads: Android's file picker ---------- */
    fun uploaded(result: Int, data: Intent?) {
        upload?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data))
        upload = null
    }

    private inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
            upload?.onReceiveValue(null)
            upload = cb
            if (!pick(p.createIntent(), REQ_UPLOAD)) { upload = null; cb.onReceiveValue(null) }
            return true
        }
    }

    private inner class Client : WebViewClient() {
        /** links: http(s) only, never another app */
        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
            val s = r.url.scheme
            if (s == "http" || s == "https") return false       // the address check is in shouldInterceptRequest
            Dbg.i { "web: blocked link ${r.url}" }
            return true
        }

        /** every request: only the board's network */
        override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
            val u = r.url
            val f = if (u.path == FONT_PATH) FONT_FILES[fontKey] else null
            if (f != null && allowed(u.host)) {             // the terminal's font, from the app's own files
                try { return WebResourceResponse(f.second, null, act.assets.open(f.first)) } catch (e: Exception) { Dbg.i { "web font: $e" } }
            }
            if ((u.scheme == "http" || u.scheme == "https") && allowed(u.host)) {
                origins.add("${u.scheme}://${u.host}" + (if (u.port > 0) ":${u.port}" else ""))
                return null
            }
            return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(),
                ByteArrayInputStream("Blocked: outside the board's network".toByteArray()))
        }

        override fun onPageStarted(v: WebView, url: String?, f: android.graphics.Bitmap?) { addr?.text = url; backSync() }
        override fun doUpdateVisitedHistory(v: WebView, url: String?, reload: Boolean) { addr?.text = url; backSync() }
        override fun onPageCommitVisible(v: WebView, url: String?) { applyUi() }
        override fun onPageFinished(v: WebView, url: String?) { applyUi() }

        override fun onReceivedSslError(v: WebView, h: SslErrorHandler, e: SslError) {
            val der = e.certificate?.let { derOf(it) }
            if (der == null) { h.cancel(); return }
            asks.add(Ask(target(Uri.parse(e.url)), der, h))
            nextAsk()
        }
    }
}

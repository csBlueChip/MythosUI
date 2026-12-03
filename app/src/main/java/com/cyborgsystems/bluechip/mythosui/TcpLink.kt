package com.cyborgsystems.bluechip.mythosui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * TCP to the board's telnet port. Raw: bytes pass untouched (needed for the LCD
 * mirror: frames contain 0xFF). Telnet: TelnetCodec strips IAC commands, refuses
 * options and doubles 0xFF on send. A lost link retries every 2 s until close().
 * Keepalive: Android's default (a board that lost power is noticed on the next send).
 */
class TcpLink(private val ctx: Context, private val l: Link.Listener) : Link {
    /**
     * The real Wi-Fi network (not a VPN) if the target is an IPv4 address inside its subnet.
     * Pinning the socket to it reaches the board even when the Wi-Fi has "no internet"
     * and Android uses mobile data for everything else.
     */
    private fun wifiFor(target: String): Network? {
        if (!Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(target)) return null     // hostnames: default network
        val t = (InetAddress.getByName(target) as? Inet4Address ?: return null).address
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            if (!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            for (la in lp.linkAddresses) {
                val a = (la.address as? Inet4Address)?.address ?: continue
                if (sameSubnet(a, t, la.prefixLength)) return n
            }
        }
        return null
    }

    companion object {
        /** both IPv4 addresses share the first [bits] bits */
        fun sameSubnet(a: ByteArray, b: ByteArray, bits: Int): Boolean {
            for (i in 0 until minOf(bits, 32)) {
                val m = 0x80 ushr (i % 8)
                if ((a[i / 8].toInt() and m) != (b[i / 8].toInt() and m)) return false
            }
            return true
        }

        const val RETRY_MS = 2000L
        const val CONNECT_MS = 5000
    }

    private val main = Handler(Looper.getMainLooper())
    private val tx = Executors.newSingleThreadExecutor()
    @Volatile private var sock: Socket? = null
    @Volatile private var gen = 0              // ignores an old socket's thread
    private var host = ""
    private var port = 23
    private var telnet = false
    private var want = false
    private var codec = TelnetCodec()
    @Volatile override var up = false
        private set

    private fun addr() = "$host:$port"
    private fun tag() = (if (telnet) "telnet:" else "tcp:") + addr()

    fun connect(h: String, p: Int, tel: Boolean) = main.post {
        shut()
        host = h; port = p; telnet = tel; want = true
        open()
    }

    private val retry = Runnable { if (want) open() }

    private fun open() {
        val g = ++gen
        l.onState("connecting", addr())
        Thread {
            var s: Socket? = null
            var why: String
            try {
                s = Socket()
                val wifi = try { wifiFor(host) } catch (_: Exception) { null }
                if (wifi != null) {
                    try { wifi.bindSocket(s); Dbg.i { "${tag()}: pinned to Wi-Fi" } }
                    catch (e: Exception) { Dbg.i { "${tag()}: Wi-Fi pin refused ($e), default network" } }  // e.g. a VPN without bypass
                }
                s.tcpNoDelay = true
                s.keepAlive = true
                Dbg.i { "${tag()}: connecting" }
                s.connect(InetSocketAddress(host, port), CONNECT_MS)
                if (g != gen) { s.close(); return@Thread }
                sock = s; codec = TelnetCodec(); up = true
                Dbg.i { "${tag()}: connected" }
                l.onState("connected", tag())
                val inp = s.getInputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) { why = "closed by board"; break }
                    if (g != gen) { why = "replaced"; break }
                    val d = buf.copyOf(n)
                    if (!telnet) { l.onData(d); continue }
                    val r = codec.decode(d)
                    if (r.reply.isNotEmpty()) send(r.reply)
                    if (r.data.isNotEmpty()) l.onData(r.data)
                }
            } catch (e: Exception) {
                why = if (g != gen) "closed by app" else e.toString()      // e.g. ETIMEDOUT = keepalive timeout
            }
            try { s?.close() } catch (_: Exception) {}
            Dbg.i { "${tag()}: disconnected - $why" }
            main.post { if (g == gen) lost() }
        }.start()
    }

    private fun send(b: ByteArray) {
        val s = sock ?: return
        val g = gen
        tx.execute {
            try { s.getOutputStream().write(b); s.getOutputStream().flush() }
            catch (e: Exception) {
                Dbg.i { "${tag()}: send failed - $e" }
                try { s.close() } catch (_: Exception) {}
                main.post { if (g == gen) lost() }
            }
        }
    }

    val telnetMode get() = telnet
    /** telnet "break": IAC BRK, sent as is (not through the 0xFF doubling) */
    fun telnetBreak() { if (up && telnet) send(byteArrayOf(0xFF.toByte(), 0xF3.toByte())) }

    override fun write(b: ByteArray) {
        if (!up) return
        send(if (telnet) TelnetCodec.encode(b) else b)
    }

    private fun shut() {
        main.removeCallbacks(retry)
        gen++
        up = false
        try { sock?.close() } catch (_: Exception) {}
        sock = null
    }

    private fun lost() {
        shut()
        if (want) { l.onState("lost", addr() + " - reconnecting"); main.postDelayed(retry, RETRY_MS) }
        else l.onState("idle", "")
    }

    /** KeepAlive off, app in the background: clean close (the board sees FIN), reconnect on resume() */
    private var paused = false
    fun pause() = main.post {
        if (!want) return@post
        Dbg.i { "${tag()}: disconnect, app in the background" }
        paused = true; want = false; shut(); l.onState("idle", "")
    }
    fun resume() = main.post {
        if (!paused) return@post
        paused = false; want = true
        Dbg.i { "${tag()}: reconnect, app in the foreground" }
        open()
    }
    val active get() = want

    override fun close() { main.post { Dbg.i { "${tag()}: disconnect by user" }; paused = false; want = false; shut(); l.onState("idle", "") } }

    fun release() { main.post { want = false; shut() }; tx.shutdown() }
}

/** Minimal telnet client: no options (every DO -> WONT, WILL -> DONT), IAC IAC = 0xFF, CR NUL = CR. */
class TelnetCodec {
    class Result(val data: ByteArray, val reply: ByteArray)

    private var st = 0           // 0 data, 1 IAC, 2 option byte, 3 sub-negotiation, 4 IAC in sub-negotiation
    private var cmd = 0
    private var cr = false       // last data byte was CR (a NUL after it is dropped)

    fun decode(b: ByteArray): Result {
        val out = ByteArrayOutputStream(b.size)
        val rep = ByteArrayOutputStream()
        for (x in b) {
            val c = x.toInt() and 0xFF
            when (st) {
                0 -> if (c == IAC) st = 1 else {
                    if (!(c == 0 && cr)) out.write(c)
                    cr = c == 13
                }
                1 -> when (c) {
                    IAC -> { out.write(IAC); cr = false; st = 0 }
                    WILL, WONT, DO, DONT -> { cmd = c; st = 2 }
                    SB -> st = 3
                    else -> st = 0                                  // NOP, GA, ...
                }
                2 -> {
                    if (cmd == DO) rep.write(byteArrayOf(IAC.toByte(), WONT.toByte(), c.toByte()))
                    else if (cmd == WILL) rep.write(byteArrayOf(IAC.toByte(), DONT.toByte(), c.toByte()))
                    st = 0
                }
                3 -> if (c == IAC) st = 4
                4 -> st = if (c == SE) 0 else 3
            }
        }
        return Result(out.toByteArray(), rep.toByteArray())
    }

    companion object {
        const val IAC = 255; const val DONT = 254; const val DO = 253; const val WONT = 252; const val WILL = 251
        const val SB = 250; const val SE = 240

        /** outgoing: 0xFF doubled; a bare CR (not followed by LF) sent as CR NUL */
        fun encode(b: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(b.size + 4)
            for (i in b.indices) {
                val c = b[i].toInt() and 0xFF
                out.write(c)
                if (c == IAC) out.write(IAC)
                else if (c == 13 && (i + 1 >= b.size || b[i + 1].toInt() != 10)) out.write(0)
            }
            return out.toByteArray()
        }
    }
}

package com.iqscanner.link

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The connection to IQScanner on the PC: pairing check, then the live stream, scan
 * views (always delivered: kept until the PC confirms them, sent again after a
 * reconnect), status and settings.  Reconnects by itself; finds the PC again by a
 * local broadcast if its address changed.
 *
 * The live stream never builds a delay: the next frame is made only once the last
 * one has gone out (so the PC always gets the freshest), the socket holds little
 * more than one frame, and quality and size follow what the Wi-Fi carries.  A PC
 * that confirms the frames it shows (LIVE_ACK) gets at most LIVE_IN_FLIGHT frames
 * ahead of what it showed: a slow PC is never flooded and the Wi-Fi carries only
 * what is used.
 */
class LinkClient(private val prefs: PhonePrefs, private val listener: Listener) {

    interface Listener {
        fun onLinkState(state: State, detail: String)
        fun onLinked()
        fun onSettings(s: JSONObject)
        fun onCommand(c: JSONObject)
        fun onSetControl(c: JSONObject)
        fun onBuild(b: JSONObject)
        fun onViewAck(index: Int, total: Int)
        /** The room the PC found from the views (and one view's dots): ROOM. */
        fun onRoom(r: JSONObject)
        /** A view of a scan made on the phone alone reached the PC: SCAN_ACK. */
        fun onScanAck(scan: String, index: Int)
        /** One of those scans, built on the PC, for the 3D viewer: POINTS. */
        fun onPoints(meta: JSONObject, data: ByteArray)
        /** The phone's own way into the cloud (its address): CLOUD. */
        fun onCloud(info: JSONObject)
    }

    enum class State { UNPAIRED, SEARCHING, CONNECTING, LINKED }

    @Volatile var state = State.UNPAIRED
        private set
    @Volatile var detail = ""
        private set
    @Volatile var pcName = ""
        private set
    /** What the linked PC offers (its WELCOME's "features"; an older PC names none). */
    @Volatile var pcFeatures: Set<String> = emptySet()
        private set
    @Volatile var rttMs = 0
        private set
    @Volatile var liveFps = 0f
        private set
    @Volatile var liveKbps = 0f
        private set
    /** JPEG quality of the live stream: lowered by itself when the Wi-Fi can't keep up. */
    @Volatile var liveQuality = 72
    @Volatile var maxLiveQuality = 80
    /** Half-size live frames: the Wi-Fi is too slow even at the lowest quality. */
    @Volatile var liveHalf = false
        private set

    val isLinked: Boolean get() = state == State.LINKED

    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var gen = 0                  // a stop() + start() never leaves two loops running
    @Volatile private var socket: Socket? = null
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private val reliable = ArrayDeque<ByteArray>()
    private var live: ByteArray? = null
    private var liveSeq = 0L
    private val pendingViews = LinkedHashMap<Int, ByteArray>()     // view index -> packed message
    private val liveTaken = lock.newCondition()
    // live frames sent and not yet shown by the PC (seq, sent at), when it confirms them
    private val inFlight = ArrayDeque<LongArray>()
    @Volatile private var paced = false
    @Volatile private var lastRx = 0L
    private var sentLive = 0
    private var sentBytes = 0L
    private var writeNs = 0L
    private var fpsT = 0L
    private var slowS = 0
    private var fastS = 0

    fun start() {
        if (running) return
        running = true
        val g = ++gen
        thread = Thread({ loop(g) }, "iqs-link").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        gen++
        closeSocket()
        thread?.interrupt()
        thread = null
    }

    private fun alive(g: Int) = running && gen == g

    /** A new pairing was scanned: drop the current link and connect with it. */
    fun reconnect() = closeSocket()

    private fun setState(s: State, d: String = "") {
        if (s == state && d == detail) return
        state = s
        detail = d
        listener.onLinkState(s, d)
    }

    private fun closeSocket() {
        val s = socket
        socket = null
        try { s?.close() } catch (_: IOException) { }
        lock.withLock {
            wake.signalAll()
            liveTaken.signalAll()
        }
    }

    // ------------------------------------------------------------ connecting
    private fun loop(g: Int) {
        var backoff = 500L
        while (alive(g)) {
            val p = prefs.pairing
            if (p == null) {
                setState(State.UNPAIRED, "")
                sleep(500)
                continue
            }
            setState(State.CONNECTING, "Connecting to ${p.pcName}…")
            var s = connectAny(p)
            if (s == null) {
                val found = discover(p)
                if (found != null) {
                    prefs.pairing = p.withHost(found.first, found.second)
                    s = connectTo(found.first, found.second)
                }
            }
            if (s == null) {
                setState(State.SEARCHING, "Looking for ${p.pcName}… (same Wi-Fi?)")
                sleep(backoff)
                backoff = minOf(backoff * 2, 4000L)
                continue
            }
            backoff = 500L
            if (!alive(g)) {
                try { s.close() } catch (_: IOException) { }
                break
            }
            try {
                session(s, p)
            } catch (_: IOException) {
            } catch (_: org.json.JSONException) {
            } finally {
                closeSocket()
            }
        }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { }
    }

    private fun connectTo(host: String, port: Int): Socket? = try {
        Socket().apply { connect(InetSocketAddress(host, port), 2500) }
    } catch (_: IOException) {
        null
    }

    private fun connectAny(p: Pairing): Socket? {
        for (h in p.hosts) {
            if (!running) return null
            val s = connectTo(h, p.port)
            if (s != null) {
                if (h != p.hosts.first()) prefs.pairing = p.withHost(h, p.port)
                return s
            }
        }
        return null
    }

    /** Ask the local network where the paired PC is now (only it answers). */
    private fun discover(p: Pairing): Pair<String, Int>? {
        try {
            DatagramSocket().use { ds ->
                ds.broadcast = true
                ds.soTimeout = 700
                val q = JSONObject().put("q", "iqscanner-link").put("id", Proto.keyId(p.key)).toString()
                    .toByteArray(Charsets.UTF_8)
                val targets = ArrayList<InetAddress>()
                targets.add(InetAddress.getByName("255.255.255.255"))
                try {
                    val nis = NetworkInterface.getNetworkInterfaces()
                    if (nis != null) for (ni in nis.toList()) {
                        if (!ni.isUp || ni.isLoopback) continue
                        for (ia in ni.interfaceAddresses) ia.broadcast?.let { targets.add(it) }
                    }
                } catch (_: Exception) { }
                repeat(2) {
                    for (t in targets) {
                        try { ds.send(DatagramPacket(q, q.size, t, Proto.DISCOVERY_PORT)) } catch (_: IOException) { }
                    }
                    val buf = ByteArray(1024)
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        ds.receive(pkt)
                        val a = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                        val host = pkt.address?.hostAddress
                        if (a.optString("a") == "iqscanner-link" && host != null) return host to a.optInt("p", p.port)
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    // ------------------------------------------------------------ one session
    private fun session(s: Socket, p: Pairing) {
        s.tcpNoDelay = true
        s.keepAlive = true
        // little more than one live frame waits in the socket: a slow Wi-Fi shows as a lower
        // frame rate, never as a growing delay
        try { s.sendBufferSize = 1 shl 17 } catch (_: Exception) { }
        // the PC pings every second: this long without a byte from it, the link is gone (a
        // fresh connection then gets going again quicker than a stalled one recovers)
        s.soTimeout = READ_TIMEOUT_MS
        val inp = DataInputStream(BufferedInputStream(s.getInputStream(), 1 shl 16))
        val out = BufferedOutputStream(s.getOutputStream(), 1 shl 18)
        val ch = Proto.read(inp)
        if (ch.kind != Proto.CHALLENGE) throw IOException("unexpected answer")
        val nonce = JSONObject(ch.json).optString("nonce")
        val hello = JSONObject()
            .put("device_id", prefs.deviceId)
            .put("name", prefs.phoneName)
            .put("app", BuildConfig.VERSION_NAME)
            .put("v", Proto.VERSION)
            .put("features", JSONArray(Proto.FEATURES))
            .put("mac", Proto.mac(p.key, nonce, prefs.deviceId))
        out.write(Proto.pack(Proto.HELLO, hello.toString()))
        out.flush()
        val ans = Proto.read(inp)
        if (ans.kind == Proto.REJECT) {
            prefs.pairing = null                    // the PC renewed its code: pair again
            setState(State.UNPAIRED, "This phone was unpaired on the PC. Scan the PC's code again.")
            return
        }
        if (ans.kind != Proto.WELCOME) throw IOException("unexpected answer")
        val welcome = JSONObject(ans.json)
        pcName = welcome.optString("pc", p.pcName)
        pcFeatures = welcome.optJSONArray("features")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }
            ?: emptySet()
        lock.withLock {
            reliable.clear()
            live = null
            inFlight.clear()
            paced = "live_ack" in pcFeatures
            for (v in pendingViews.values) reliable.addLast(v)      // not confirmed before the link broke
        }
        socket = s
        lastRx = SystemClock.elapsedRealtime()
        setState(State.LINKED, pcName)
        welcome.optJSONObject("settings")?.let { if (it.length() > 0) listener.onSettings(it) }
        listener.onLinked()
        val writer = Thread({ writeLoop(s, out) }, "iqs-link-write").apply { isDaemon = true; start() }
        try {
            while (running && socket === s) {
                val m = Proto.read(inp)
                lastRx = SystemClock.elapsedRealtime()
                handle(m)
            }
        } finally {
            if (socket === s) socket = null
            lock.withLock { wake.signalAll() }
            try { writer.join(1000) } catch (_: InterruptedException) { }
        }
    }

    private fun handle(m: Proto.Raw) {
        val o = JSONObject(m.json)
        when (m.kind) {
            Proto.PING -> send(Proto.PONG, JSONObject().put("t", o.opt("t") ?: 0))
            Proto.PONG -> rttMs = (SystemClock.elapsedRealtime() - o.optLong("t")).toInt().coerceAtLeast(0)
            Proto.SETTINGS -> listener.onSettings(o)
            Proto.COMMAND -> listener.onCommand(o)
            Proto.SET_CONTROL -> listener.onSetControl(o)
            Proto.BUILD -> listener.onBuild(o)
            Proto.ROOM -> listener.onRoom(o)
            Proto.SCAN_ACK -> listener.onScanAck(o.optString("scan"), o.optInt("index", -1))
            Proto.POINTS -> listener.onPoints(o, m.blob ?: ByteArray(0))
            Proto.CLOUD -> listener.onCloud(o)
            Proto.VIEW_ACK -> {
                val i = o.optInt("index", -1)
                lock.withLock { pendingViews.remove(i) }
                listener.onViewAck(i, if (o.isNull("total")) -1 else o.optInt("total", -1))
            }
            Proto.LIVE_ACK -> {
                val seq = o.optLong("seq", -1L)
                lock.withLock {
                    while (inFlight.isNotEmpty() && inFlight.first()[0] <= seq) inFlight.removeFirst()
                    liveTaken.signalAll()
                }
            }
            Proto.BYE -> throw IOException("closed by the PC")
        }
    }

    private fun writeLoop(s: Socket, out: OutputStream) {
        var lastPing = 0L
        try {
            while (running && socket === s) {
                var msg: ByteArray? = null
                var isLive = false
                var seq = 0L
                lock.withLock {
                    msg = reliable.removeFirstOrNull()
                    if (msg == null && live != null) {
                        msg = live
                        seq = liveSeq
                        live = null
                        isLive = true
                        if (paced) inFlight.addLast(longArrayOf(seq, SystemClock.elapsedRealtime()))
                        liveTaken.signalAll()
                    }
                    if (msg == null) wake.await(100, TimeUnit.MILLISECONDS)
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastPing >= 2000) {
                    lastPing = now
                    out.write(Proto.pack(Proto.PING, JSONObject().put("t", now).toString()))
                    out.flush()
                }
                val data = msg ?: continue
                val t0 = System.nanoTime()
                out.write(data)
                out.flush()
                if (isLive) countLive(data.size, System.nanoTime() - t0)
            }
        } catch (_: IOException) {
            closeSocket()
        } catch (_: InterruptedException) {
        }
    }

    /** One live frame went out: the frame rate, and quality/size for what the Wi-Fi carries. */
    private fun countLive(bytes: Int, ns: Long) {
        lock.withLock {
            sentLive++
            sentBytes += bytes
            writeNs += ns
            val now = SystemClock.elapsedRealtime()
            if (fpsT == 0L) fpsT = now
            if (now - fpsT >= 1000) {
                liveFps = sentLive * 1000f / (now - fpsT)
                liveKbps = sentBytes * 8f / (now - fpsT)
                // how long one frame takes to go out (the socket blocks when the Wi-Fi is the limit)
                val perFrameMs = if (sentLive > 0) writeNs / 1e6 / sentLive else 0.0
                if (perFrameMs > SLOW_MS) {
                    fastS = 0
                    if (liveQuality > MIN_QUALITY) liveQuality = maxOf(MIN_QUALITY, liveQuality - 8)
                    else if (++slowS >= 2 && !liveHalf) {
                        liveHalf = true
                        liveQuality = minOf(maxLiveQuality, 70)
                        slowS = 0
                    }
                } else if (perFrameMs < FAST_MS) {
                    slowS = 0
                    if (liveQuality < maxLiveQuality) liveQuality = minOf(maxLiveQuality, liveQuality + 3)
                    else if (liveHalf && ++fastS >= 4) {
                        liveHalf = false
                        liveQuality = maxOf(MIN_QUALITY, maxLiveQuality - 16)
                        fastS = 0
                    }
                } else {
                    slowS = 0
                    fastS = 0
                }
                sentLive = 0
                sentBytes = 0
                writeNs = 0
                fpsT = now
            }
        }
    }

    // ------------------------------------------------------------ sending
    fun send(kind: Int, obj: JSONObject, blob: ByteArray? = null): Boolean {
        if (socket == null) return false
        val b = Proto.pack(kind, obj.toString(), blob)
        lock.withLock {
            reliable.addLast(b)
            wake.signalAll()
        }
        return true
    }

    /** The newest live frame: replaces one that has not gone out yet. */
    fun offerLive(jpeg: ByteArray, meta: JSONObject) {
        if (socket == null) return
        val b = Proto.pack(Proto.LIVE, meta.toString(), jpeg)
        lock.withLock {
            live = b
            liveSeq = meta.optLong("seq", 0L)
            wake.signalAll()
        }
    }

    /** Wait (up to timeoutMs) until the last live frame has gone out and the PC has shown the
     *  ones before (when it confirms them): the next one is made then, fresh, instead of piling
     *  up behind a slow Wi-Fi or a slow PC. True when it is time for the next frame. */
    fun waitLiveSlot(timeoutMs: Long): Boolean = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (left > 0 && socket != null && (live != null || aheadOfPc())) left = liveTaken.awaitNanos(left)
        live == null && !aheadOfPc() && socket != null
    }

    /** Enough frames on their way that the PC has not shown yet (under the lock). */
    private fun aheadOfPc(): Boolean {
        if (!paced) return false
        val now = SystemClock.elapsedRealtime()
        // a confirmation that never came (a frame the PC could not read) does not stop the stream
        while (inFlight.isNotEmpty() && now - inFlight.first()[1] > LIVE_ACK_WAIT_MS) inFlight.removeFirst()
        return inFlight.size >= LIVE_IN_FLIGHT
    }

    /** A scan view: kept until the PC confirms it (sent again after a reconnect). */
    fun sendView(index: Int, jpeg: ByteArray, meta: JSONObject) {
        val b = Proto.pack(Proto.VIEW, meta.toString(), jpeg)
        lock.withLock {
            pendingViews[index] = b
            if (socket != null) {
                reliable.addLast(b)
                wake.signalAll()
            }
        }
    }

    fun forgetPendingViews() = lock.withLock { pendingViews.clear() }

    fun pendingViewCount(): Int = lock.withLock { pendingViews.size }

    fun command(cmd: String, extra: JSONObject? = null): Boolean {
        val o = extra ?: JSONObject()
        o.put("cmd", cmd)
        return send(Proto.COMMAND, o)
    }

    fun secondsSinceRx(): Long = (SystemClock.elapsedRealtime() - lastRx) / 1000

    companion object {
        const val MIN_QUALITY = 45
        const val SLOW_MS = 34.0          // a frame takes longer than this to go out: the Wi-Fi is the limit
        const val FAST_MS = 12.0
        const val READ_TIMEOUT_MS = 10000 // the PC's own idle timeout is the same
        const val LIVE_IN_FLIGHT = 2      // live frames ahead of what the PC showed (one on the way, one shown)
        const val LIVE_ACK_WAIT_MS = 1500L
    }
}

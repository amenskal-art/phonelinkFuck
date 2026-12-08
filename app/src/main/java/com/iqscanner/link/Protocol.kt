package com.iqscanner.link

import java.io.DataInputStream
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The link protocol between IQScanner Link (this phone) and IQScanner on the PC
 * (scanner/phone_link.py on the PC side).  Plain Java/Kotlin only, so it is
 * tested on the JVM against the PC's own code.
 *
 * Every message: 1 byte type + 4 bytes big-endian length + payload.  JSON payloads
 * are UTF-8; LIVE and VIEW carry 4 bytes JSON length + JSON + JPEG.
 */
object Proto {
    const val HELLO = 0x01
    const val CHALLENGE = 0x02
    const val WELCOME = 0x03
    const val REJECT = 0x04
    const val LIVE = 0x10
    const val VIEW = 0x11
    const val VIEW_ACK = 0x12
    const val LIVE_ACK = 0x13          // PC -> phone: done with the live frames up to "seq" (asked for in HELLO)
    const val SCAN_VIEW = 0x14         // phone -> PC: a view of a scan made on the phone alone ("phone_scans")
    const val SCAN_ACK = 0x15          // PC -> phone: that view is kept
    const val STATUS = 0x20
    const val SETTINGS = 0x21
    const val COMMAND = 0x22
    const val CONTROLS = 0x23
    const val SET_CONTROL = 0x24
    const val DEV = 0x25
    const val ROOM = 0x26              // PC -> phone: the room found from the views (asked for in HELLO)
    const val SCANS = 0x27             // phone -> PC: the scans made on the phone alone
    const val POINTS = 0x28            // PC -> phone: one of them built on the PC, for the 3D viewer (IQPC)
    const val CLOUD = 0x29             // PC -> phone: its own way into the cloud (the address)
    const val PING = 0x30
    const val PONG = 0x31
    const val BUILD = 0x40
    const val BYE = 0x7F

    const val VERSION = 1
    /** What this app can use, in HELLO (the PC sends ROOM only to a phone that names "room",
     *  LIVE_ACK only to one that names "live_ack"; "controls2": settings reported only when
     *  they change, a fresh report on COMMAND report_controls, SET_CONTROL "forget";
     *  "phone_scans": scans made without a PC, sent to it later or built in the cloud). */
    val FEATURES = listOf("room", "live_ack", "controls2", "phone_scans")
    const val DEFAULT_PORT = 47820
    const val DISCOVERY_PORT = 47821
    const val MAX_MSG = 64 shl 20

    fun isBinary(kind: Int) = kind == LIVE || kind == VIEW || kind == SCAN_VIEW || kind == POINTS

    /** One message, ready to write. */
    fun pack(kind: Int, json: String, blob: ByteArray? = null): ByteArray {
        val js = json.toByteArray(Charsets.UTF_8)
        val bodyLen = if (isBinary(kind)) 4 + js.size + (blob?.size ?: 0) else js.size
        val out = ByteBuffer.allocate(5 + bodyLen).order(ByteOrder.BIG_ENDIAN)
        out.put(kind.toByte())
        out.putInt(bodyLen)
        if (isBinary(kind)) {
            out.putInt(js.size)
            out.put(js)
            if (blob != null) out.put(blob)
        } else {
            out.put(js)
        }
        return out.array()
    }

    class Raw(val kind: Int, val json: String, val blob: ByteArray?)

    /** Reads one message (blocks). */
    fun read(inp: DataInputStream): Raw {
        val kind = inp.readUnsignedByte()
        val n = inp.readInt()
        if (n < 0 || n > MAX_MSG) throw IOException("message too large")
        val body = ByteArray(n)
        inp.readFully(body)
        if (!isBinary(kind)) return Raw(kind, String(body, Charsets.UTF_8).ifEmpty { "{}" }, null)
        if (n < 4) throw IOException("bad message")
        val jl = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        if (jl < 0 || 4 + jl > n) throw IOException("bad message")
        val json = String(body, 4, jl, Charsets.UTF_8).ifEmpty { "{}" }
        return Raw(kind, json, body.copyOfRange(4 + jl, n))
    }

    /** Proof that this phone knows the pairing key (the key itself never travels). */
    fun mac(key: ByteArray, nonce: String, deviceId: String): String {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal("$nonce|$deviceId".toByteArray(Charsets.UTF_8)).toHex()
    }

    /**
     * The phone's key for its own way into the cloud (cloud/phone_api.py cloud_key on the
     * PC): made from the pairing key on both sides, it never travels.
     */
    fun cloudKey(pairKey: ByteArray): String {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(pairKey, "HmacSHA256"))
        return Base32.encode(m.doFinal("iqscanner-cloud-v1".toByteArray(Charsets.UTF_8)).copyOf(20)).lowercase()
    }

    /** Names the pairing in discovery requests without revealing the key. */
    fun keyId(key: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256")
        d.update("iqscanner-link|".toByteArray(Charsets.UTF_8))
        d.update(key)
        return d.digest().toHex().substring(0, 16)
    }
}

fun ByteArray.toHex(): String {
    val hex = "0123456789abcdef"
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append(hex[v ushr 4]).append(hex[v and 0x0F])
    }
    return sb.toString()
}

/** RFC 4648 base32 (the pairing key in the PC's code is written this way). */
object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun decode(text: String): ByteArray? {
        val s = text.trim().trimEnd('=').uppercase()
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (ch in s) {
            val v = ALPHABET.indexOf(ch)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xFF)
                bits -= 8
            }
        }
        return out.toByteArray()
    }

    fun encode(data: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                sb.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }
}

/** What the PC's code holds: iqscanner://link?v=1&h=<ips>&p=<port>&k=<key>&n=<pc name>. */
class Pairing(val hosts: List<String>, val port: Int, val key: ByteArray, val pcName: String) {

    /** The address that answered first goes first next time. */
    fun withHost(host: String, port: Int): Pairing =
        Pairing(listOf(host) + hosts.filter { it != host }, port, key, pcName)

    fun encode(): String {
        val h = hosts.joinToString(",")
        return "v=1;p=$port;k=${Base32.encode(key)};h=$h;n=" + java.net.URLEncoder.encode(pcName, "UTF-8")
    }

    companion object {
        fun parse(text: String): Pairing? {
            val uri = try { URI(text.trim()) } catch (e: Exception) { return null }
            if (uri.scheme != "iqscanner" || uri.host != "link") return null
            val q = HashMap<String, String>()
            for (part in (uri.rawQuery ?: return null).split("&")) {
                val i = part.indexOf('=')
                if (i <= 0) continue
                q[part.substring(0, i)] = URLDecoder.decode(part.substring(i + 1), "UTF-8")
            }
            if (q["v"]?.toIntOrNull() != Proto.VERSION) return null
            val hosts = q["h"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return null
            val port = q["p"]?.toIntOrNull() ?: return null
            val key = Base32.decode(q["k"] ?: return null) ?: return null
            if (hosts.isEmpty() || port !in 1..65535 || key.size < 16) return null
            return Pairing(hosts, port, key, q["n"] ?: "PC")
        }

        fun decode(s: String?): Pairing? {
            if (s.isNullOrEmpty()) return null
            val m = HashMap<String, String>()
            for (part in s.split(";")) {
                val i = part.indexOf('=')
                if (i > 0) m[part.substring(0, i)] = part.substring(i + 1)
            }
            val key = Base32.decode(m["k"] ?: return null) ?: return null
            val port = m["p"]?.toIntOrNull() ?: return null
            val hosts = m["h"]?.split(",")?.filter { it.isNotEmpty() } ?: return null
            return Pairing(hosts, port, key, URLDecoder.decode(m["n"] ?: "PC", "UTF-8"))
        }
    }
}

/** PBKDF2-HMAC-SHA256 (the developer menu's password check, same as the PC's). */
object Pbkdf2 {
    fun sha256(password: String, salt: ByteArray, iterations: Int, length: Int = 32): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val out = ByteArray(length)
        var block = 1
        var pos = 0
        while (pos < length) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(),
                block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            block++
        }
        return out
    }
}

object DevPassword {
    private val SALT = "IQScanner/dev-menu/v1".toByteArray(Charsets.UTF_8)
    private const val ITERATIONS = 120000
    private const val HASH = "147683464e11ffe842588a07112d6df19c20b646f8519b1e8550ed3ddb74577f"

    /** Only the hash is in the app; slow on purpose (run it off the main thread). */
    fun check(password: String): Boolean {
        if (password.isEmpty()) return false
        val got = Pbkdf2.sha256(password, SALT, ITERATIONS).toHex()
        return MessageDigest.isEqual(got.toByteArray(), HASH.toByteArray())
    }
}

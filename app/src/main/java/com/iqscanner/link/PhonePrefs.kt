package com.iqscanner.link

import android.content.Context
import android.content.SharedPreferences
import android.hardware.usb.UsbDevice
import android.os.Build
import org.json.JSONObject
import java.util.UUID

/** The scanner's identity: what a registration (lock) remembers. */
class ScannerId(val vid: String, val pid: String, val serial: String, val name: String) {

    fun matches(o: ScannerId) = vid == o.vid && pid == o.pid && serial == o.serial

    val key: String get() = "$vid:$pid:${serial.ifEmpty { "noserial" }}"

    fun describe(): String = "${scannerLabel(name)} · ${vid.uppercase()}:${pid.uppercase()}" +
        if (serial.isNotEmpty()) " · S/N $serial" else ""

    fun toJson(): JSONObject = JSONObject().put("vid", vid).put("pid", pid).put("serial", serial).put("name", name)

    companion object {
        fun fromJson(s: String?): ScannerId? {
            if (s.isNullOrEmpty()) return null
            return try {
                val o = JSONObject(s)
                ScannerId(o.getString("vid"), o.getString("pid"), o.optString("serial"), o.optString("name"))
            } catch (_: Exception) {
                null
            }
        }

        fun of(d: UsbDevice): ScannerId {
            val serial = try { d.serialNumber ?: "" } catch (_: SecurityException) { "" }
            val name = (try { d.productName } catch (_: Exception) { null })?.trim().orEmpty()
            return ScannerId(String.format("%04x", d.vendorId), String.format("%04x", d.productId), serial.trim(),
                scannerLabel(name))
        }

        // the resolution class, the only part of the maker's name that is kept
        private val GRADES = listOf(
            Regex("(?i)(?<![\\w])8K(?![\\w])") to "8K",
            Regex("(?i)(?<![\\w])(?:4K|2160p|UHD|Ultra[\\s-]*HD)(?![\\w])") to "4K",
            Regex("(?i)(?<![\\w])(?:2K|1440p|QHD)(?![\\w])") to "2K",
            Regex("(?i)(?<![\\w])(?:Full[\\s-]*HD|FHD|1080p)(?![\\w])") to "Full HD",
            Regex("(?i)(?<![\\w])(?:HD|720p)(?![\\w])") to "HD")

        /**
         * A device name in IQScanner's words, as on the PC (scanner/devices.py): only
         * 3D-scanning words, "<resolution class> 3D Scanner" ("4K AI Camera" -> "4K 3D
         * Scanner", "webcamproduct" -> "3D Scanner").  The maker's own name never shows.
         */
        fun scannerLabel(name: String): String {
            for ((rx, grade) in GRADES) if (rx.containsMatchIn(name)) return "$grade 3D Scanner"
            return "3D Scanner"
        }
    }
}

class PhonePrefs(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("iqscanner_link", Context.MODE_PRIVATE)

    val deviceId: String
        get() {
            var id = p.getString("device_id", null)
            if (id == null) {
                id = UUID.randomUUID().toString()
                p.edit().putString("device_id", id).apply()
            }
            return id
        }

    val phoneName: String
        get() {
            val m = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }
            val model = Build.MODEL.orEmpty()
            return if (model.startsWith(m, ignoreCase = true)) model else "$m $model".trim()
        }

    var pairing: Pairing?
        get() = Pairing.decode(p.getString("pairing", null))
        set(v) {
            p.edit().putString("pairing", v?.encode()).apply()
        }

    /** The scanner locked to this phone in the developer menu (null: not locked). */
    var lockedScanner: ScannerId?
        get() = ScannerId.fromJson(p.getString("locked_scanner", null))
        set(v) {
            p.edit().putString("locked_scanner", v?.toJson()?.toString()).apply()
        }

    /** The phone's own way into the cloud (from the PC: CLOUD), for scans made without a PC. */
    var cloudUrl: String
        get() = p.getString("cloud_url", "") ?: ""
        set(v) {
            p.edit().putString("cloud_url", v).apply()
        }

    /** The live picture goes to the PC too (off: it stays on the phone; the scan still goes to the PC). */
    var liveToPc: Boolean
        get() = p.getBoolean("live_to_pc", true)
        set(v) {
            p.edit().putBoolean("live_to_pc", v).apply()
        }

    // ---- the scan options (the PC's while linked, kept here for scans on the phone alone)
    var guided: Boolean
        get() = p.getBoolean("opt_guided", true)
        set(v) = p.edit().putBoolean("opt_guided", v).apply()
    var overlap: Double
        get() = p.getFloat("opt_overlap", 0.65f).toDouble()
        set(v) = p.edit().putFloat("opt_overlap", v.toFloat()).apply()
    var grid: Boolean
        get() = p.getBoolean("opt_grid", true)
        set(v) = p.edit().putBoolean("opt_grid", v).apply()
    var hfov: Double
        get() = p.getFloat("opt_hfov", 64f).toDouble()
        set(v) = p.edit().putFloat("opt_hfov", v.toFloat()).apply()
    /** A new segment when moving closer to (or back from) what is scanned. */
    var closer: Boolean
        get() = p.getBoolean("opt_closer", true)
        set(v) = p.edit().putBoolean("opt_closer", v).apply()
    /** A new segment when walking along the scene or around an object (1.1.9.3). */
    var moving: Boolean
        get() = p.getBoolean("opt_moving", true)
        set(v) = p.edit().putBoolean("opt_moving", v).apply()
    /** The scan's sounds (on the scanner's speaker when it has one). */
    var sounds: Boolean
        get() = p.getBoolean("opt_sounds", true)
        set(v) = p.edit().putBoolean("opt_sounds", v).apply()
    /** Surfaces refined when the cloud builds a scan made on this phone. */
    var refine: Boolean
        get() = p.getBoolean("opt_refine", true)
        set(v) = p.edit().putBoolean("opt_refine", v).apply()

    /** The scanner's resolution: the largest 16:9 mode up to this many lines (1080: the smoothest). */
    var maxLines: Int
        get() = p.getInt("max_lines", 1080)
        set(v) = p.edit().putInt("max_lines", v).apply()

    /** The cloud account's figures as last known (CloudUsage as JSON). */
    var usage: String
        get() = p.getString("cloud_usage", "") ?: ""
        set(v) = p.edit().putString("cloud_usage", v).apply()

    /** The build card folded to one line (the user's choice, kept for the next builds). */
    var buildFolded: Boolean
        get() = p.getBoolean("build_folded", false)
        set(v) {
            p.edit().putBoolean("build_folded", v).apply()
        }

    init {
        // 1.1.8: the scanner settings kept before were saved by a faulty version (values
        // read back while the scanner was still settling, a lock loop with the PC): they
        // start afresh once
        if (p.getInt("locks_version", 1) < LOCKS_VERSION) {
            val e = p.edit()
            for (k in p.all.keys) if (k.startsWith("locks:")) e.remove(k)
            e.putInt("locks_version", LOCKS_VERSION).apply()
        }
    }

    /** Scanner settings the PC set (locked values), per scanner. */
    fun controlLocks(scanner: String): JSONObject = try {
        JSONObject(p.getString("locks:$scanner", "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    fun saveControlLocks(scanner: String, o: JSONObject) {
        p.edit().putString("locks:$scanner", o.toString()).apply()
    }

    /** The kept settings for ControlKeeper ({"exposure": {"auto": false, "value": 312}, ...}). */
    fun lockStore(): LockStore = object : LockStore {
        override fun load(scanner: String): MutableMap<String, ControlLock> {
            val o = controlLocks(scanner)
            val out = LinkedHashMap<String, ControlLock>()
            for (k in o.keys()) {
                val e = o.optJSONObject(k) ?: continue
                val auto = e.optBoolean("auto", false)
                out[k] = ControlLock(auto, if (auto || e.isNull("value") || !e.has("value")) null else e.optInt("value"))
            }
            return out
        }

        override fun save(scanner: String, locks: Map<String, ControlLock>) {
            val o = JSONObject()
            for ((k, l) in locks) {
                val e = JSONObject().put("auto", l.auto)
                if (l.value != null) e.put("value", l.value)
                o.put(k, e)
            }
            saveControlLocks(scanner, o)
        }
    }

    companion object {
        private const val LOCKS_VERSION = 2
    }
}

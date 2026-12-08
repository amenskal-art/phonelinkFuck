package com.iqscanner.link

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/** One setting of the scanner, as the PC shows it (range, default, value, automatic). */
class ControlItem(val key: String, val min: Int, val max: Int, val def: Int, var value: Int, val autoSupported: Boolean,
                  var auto: Boolean, val fmt: String = "", val options: List<Pair<Int, String>>? = null) {
    fun copy() = ControlItem(key, min, max, def, value, autoSupported, auto, fmt, options)
}

/** The scanner's settings over USB (ControlBridge), or a fake in the tests. */
interface SettingsDevice {
    /** Every setting the scanner really has, with its range: a few USB requests per setting. */
    fun list(): List<ControlItem>
    /** (value, automatic) of one setting now: one or two USB requests. */
    fun read(key: String): Pair<Int, Boolean>?
    /** `auto` true: automatic; a value: that value, manual; auto false alone: manual, the value kept. */
    fun set(key: String, value: Int?, auto: Boolean?)
}

/** A value the PC set: kept on the phone and put back whenever the scanner changes it. */
data class ControlLock(val auto: Boolean, val value: Int?)

interface LockStore {
    fun load(scanner: String): MutableMap<String, ControlLock>
    fun save(scanner: String, locks: Map<String, ControlLock>)
}

/** What the PC is told: the settings (each one with its range) and which opening of the scanner. */
class ControlReport(val items: List<ControlItem>, val cam: Int)

/**
 * The scanner's settings on the phone: applies what the PC sets, keeps those values
 * (put back when the scanner drifts), and tells the PC what the scanner has.
 *
 * Every call comes on one thread (the activity's settings thread); only `busySince`
 * is read from others.  USB requests are kept few: a scanner flooded with settings
 * requests drops its picture (1.1.7: a report after every change, each change answered
 * by the PC with more changes, froze the stream).  So: the ranges are read once per
 * opening, a change reads back only its own setting, the values are re-read at most
 * every REFRESH_MS when nothing changes, a report goes out only when something changed
 * (at most every REPORT_MIN_MS), and the watchdog reads only the locked settings.
 */
class ControlKeeper(private val store: LockStore, private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {

    private var dev: SettingsDevice? = null
    private var scanner = ""
    private val items = LinkedHashMap<String, ControlItem>()
    /** Which opening of the scanner this is (the PC sends its locked values again for a new one). */
    @Volatile var cam = 0
        private set
    /** Since when a USB request has been running (0: none); a request stuck for seconds means trouble. */
    @Volatile var busySince = 0L
        private set
    private var busyDepth = 0
    private var lastSig = ""
    private var lastReportMs = Long.MIN_VALUE / 2
    private var lastRefreshMs = 0L
    private var lastWatchMs = 0L
    private var lastSetMs = Long.MIN_VALUE / 2
    private val fights = HashMap<String, Int>()
    private val paused = HashMap<String, Long>()
    /** How often the watchdog had to put a value back (developer menu). */
    var reapplied = 0
        private set

    val isOpen: Boolean get() = dev != null

    private inline fun <T> busy(f: () -> T): T {
        if (busyDepth++ == 0) busySince = clock()
        try {
            return f()
        } finally {
            if (--busyDepth == 0) busySince = 0L
        }
    }

    /** The scanner opened: its stored values go back on it, then its settings are read. */
    fun opened(d: SettingsDevice, scannerKey: String) {
        dev = d
        scanner = scannerKey
        cam++
        fights.clear()
        paused.clear()
        for ((k, l) in store.load(scannerKey)) {
            try {
                busy { d.set(k, if (l.auto) null else l.value, l.auto) }
            } catch (_: Exception) {
            }
        }
        items.clear()
        try {
            for (it in busy { d.list() }) items[it.key] = it
        } catch (_: Exception) {
        }
        val now = clock()
        lastRefreshMs = now
        lastWatchMs = now
        lastSig = ""
    }

    fun closed() {
        dev = null
        items.clear()
    }

    /**
     * The PC changed a setting.  Kept as asked (not as read back while the scanner still
     * settles); a value the scanner rounds to its own steps is kept as the scanner has it.
     */
    fun set(key: String, value: Int?, auto: Boolean?, lock: Boolean = true) {
        val d = dev ?: return
        lastSetMs = clock()
        busy { d.set(key, value, auto) }
        val back = try { busy { d.read(key) } } catch (_: Exception) { null }
        val it = items[key]
        if (it != null && back != null) {
            it.value = back.first
            it.auto = back.second
        }
        fights.remove(key)
        paused.remove(key)
        if (!lock) return
        val l = when {
            auto == true -> ControlLock(true, null)
            value != null -> {
                val tol = if (it != null) max(1, (it.max - it.min) / 50) else 1
                ControlLock(false, if (back != null && !back.second && abs(back.first - value) <= tol) back.first else value)
            }
            auto == false -> ControlLock(false, back?.first ?: it?.value)
            else -> null
        } ?: return
        val locks = store.load(scanner)
        locks[key] = l
        store.save(scanner, locks)
    }

    /** The settings as last read (copies, for the settings screen: no USB request). */
    fun items(): List<ControlItem> = items.values.map { it.copy() }

    /**
     * 'Lock now' on the phone alone (the PC's ControlManager.lock_current, simpler): what the
     * automatic settings chose becomes fixed, and the picture looks the same afterwards.  Many
     * scanners report a stale exposure while on automatic (their default, or the last manual
     * value): locked at it, the picture jumped.  So the exposure is checked on the live
     * picture (`light`: the mean light of its middle, linear; null: none) and searched until
     * the light is as before (light follows exposure in proportion); a value that can't be
     * found goes back to automatic.  Returns (locked, stayed automatic).
     */
    fun lockNow(light: () -> Double?, settle: (Long) -> Unit): Pair<List<String>, List<String>> {
        val d = dev ?: return emptyList<String>() to emptyList()
        val locked = ArrayList<String>()
        val kept = ArrayList<String>()
        for (key in LOCK_KEYS) {
            val it = items[key] ?: continue
            if (!it.autoSupported) continue
            val now = try { busy { d.read(key) } } catch (_: Exception) { null } ?: continue
            if (!now.second || key != "exposure") {
                set(key, now.first, false)                // (fixed already: kept as it is)
                locked.add(key)
                continue
            }
            val before = light()
            set(key, now.first, false)
            var ok = before == null || before < 0.002     // (a black picture: nothing to compare)
            var v = items[key]?.value ?: now.first
            var round = 0
            while (!ok && round < 4) {
                round++
                settle(SETTLE_MS)
                val after = light() ?: break
                val ratio = before!! / max(after, 1e-5)
                if (abs(ln(ratio)) <= ln(BRIGHT_OK)) {
                    ok = true
                    break
                }
                val nv = (v * ratio).roundToInt().coerceIn(max(1, it.min), it.max)
                if (nv == v) break
                v = nv
                set(key, v, false)
            }
            if (ok) locked.add(key) else {
                set(key, null, true)
                kept.add(key)
            }
        }
        return locked to kept
    }

    /** Undo 'Lock now': exposure, white balance and focus automatic again. */
    fun unlockAuto(): List<String> {
        val out = ArrayList<String>()
        for (key in LOCK_KEYS) {
            val it = items[key] ?: continue
            if (!it.autoSupported || it.auto) continue
            set(key, null, true)
            out.add(key)
        }
        return out
    }

    /** Back to the scanner's own default (automatic where it can be), and no longer kept. */
    fun reset(key: String) {
        val it = items[key] ?: return
        if (it.autoSupported) set(key, null, true, lock = false) else set(key, it.def, false, lock = false)
        forget(key)
    }

    /** Forget the PC's values (one setting, or all with null): nothing is put back any more. */
    fun forget(key: String?) {
        val locks = store.load(scanner)
        if (key == null) locks.clear() else locks.remove(key)
        store.save(scanner, locks)
    }

    /** Every few seconds: the watchdog, a values refresh now and then; a report if one is due. */
    fun tick(): ControlReport? {
        val d = dev ?: return null
        val now = clock()
        val quiet = now - lastSetMs >= QUIET_MS
        if (quiet && now - lastWatchMs >= WATCH_MS) {
            lastWatchMs = now
            watch(d, now)
        }
        if (quiet && now - lastRefreshMs >= REFRESH_MS) {
            lastRefreshMs = now
            refresh(d)
        }
        return report(force = false)
    }

    /** All values read now and reported (the PC asked, or it just linked). */
    fun reportNow(): ControlReport? {
        val d = dev ?: return null
        refresh(d)
        lastRefreshMs = clock()
        return report(force = true)
    }

    /** A report when something changed since the last one (at most every REPORT_MIN_MS), or forced. */
    fun report(force: Boolean): ControlReport? {
        if (dev == null) return null
        val now = clock()
        val sig = signature()
        if (!force && (sig == lastSig || now - lastReportMs < REPORT_MIN_MS)) return null
        lastSig = sig
        lastReportMs = now
        return ControlReport(items.values.map { it.copy() }, cam)
    }

    private fun signature(): String = buildString {
        for (it in items.values) append(it.key).append('=').append(it.value).append(if (it.auto) 'a' else 'm').append(';')
    }

    private fun refresh(d: SettingsDevice) {
        for (it in items.values) {
            val got = try { busy { d.read(it.key) } } catch (_: Exception) { null } ?: continue
            it.value = got.first
            it.auto = got.second
        }
    }

    /**
     * The values the PC set stay set.  One put back FIGHT_LIMIT times in a row that
     * never stays (the scanner overrides it, or reports something else than it uses)
     * is left alone for FIGHT_PAUSE_MS: the phone never fights the scanner without end.
     */
    private fun watch(d: SettingsDevice, now: Long) {
        val locks = store.load(scanner)
        for ((k, l) in locks) {
            if ((paused[k] ?: 0L) > now) continue
            val it = items[k] ?: continue
            if (l.auto && !it.autoSupported) continue
            val got = try { busy { d.read(k) } } catch (_: Exception) { null } ?: continue
            it.value = got.first
            it.auto = got.second
            val drifted = got.second != l.auto || (!l.auto && l.value != null && got.first != l.value)
            if (!drifted) {
                fights.remove(k)
                continue
            }
            val n = fights[k] ?: 0
            if (n >= FIGHT_LIMIT) {
                fights.remove(k)
                paused[k] = now + FIGHT_PAUSE_MS
                continue
            }
            fights[k] = n + 1
            try {
                busy { d.set(k, if (l.auto) null else l.value, l.auto) }
                reapplied++
                busy { d.read(k) }?.let { r ->
                    it.value = r.first
                    it.auto = r.second
                }
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val WATCH_MS = 3000L          // the locked values are checked this often
        const val QUIET_MS = 3000L          // ... but not this soon after a change (the scanner settles)
        const val REFRESH_MS = 15000L       // all values read again at most this often
        const val REPORT_MIN_MS = 300L      // reports to the PC at most this often (unless asked for)
        const val FIGHT_LIMIT = 3
        const val FIGHT_PAUSE_MS = 60000L
        val LOCK_KEYS = listOf("exposure", "gain", "white_balance", "focus")
        const val SETTLE_MS = 700L          // a new exposure shows in the picture by then
        const val BRIGHT_OK = 1.2           // the light kept within this factor counts as the same
    }
}

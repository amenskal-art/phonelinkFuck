package com.iqscanner.link

import org.json.JSONArray
import org.json.JSONObject

/**
 * Sends one scan made on the phone alone to the PC (which builds it, then sends the 3D
 * model back: POINTS).  Its views go one after another, at most WINDOW of them not yet
 * confirmed (SCAN_ACK): the phone never holds more than a few full-size views in
 * memory, and the Wi-Fi carries the live stream as well.  A dropped link stops it; sent
 * again later, views the PC already has are confirmed without being kept twice.
 */
class ScanSender(
    private val scan: PhoneScan,
    private val send: (Int, JSONObject, ByteArray?) -> Boolean,
    private val linked: () -> Boolean,
    private val onChange: (PhoneScan) -> Unit,
) {
    private val lock = Object()
    private val acked = HashSet<Int>()
    @Volatile var cancelled = false

    val scanId: String get() = scan.id

    fun ack(index: Int) = synchronized(lock) {
        acked.add(index)
        lock.notifyAll()
    }

    /** True when the PC has every view (and was told to build it). */
    fun run(): Boolean {
        val n = scan.views
        if (n < 2) {
            scan.setState(PhoneScan.ERROR, "A scan needs at least 2 segments.")
            onChange(scan)
            return false
        }
        scan.setState(PhoneScan.SENDING, "Sending to the PC")
        onChange(scan)
        for (i in 1..n) {
            synchronized(lock) {
                while (!cancelled && linked() && i - 1 - acked.size >= WINDOW) lock.wait(250)
            }
            if (cancelled || !linked()) return stopped()
            val f = scan.viewFile(i)
            if (!f.isFile) continue
            val meta = JSONObject().put("scan", scan.id).put("index", i).put("of", n).put("name", scan.name)
                .put("t", scan.created)
            scan.pose(i)?.let { p ->
                val arr = JSONArray()
                for (v in p.split(',')) arr.put(v.trim().toDoubleOrNull() ?: 0.0)
                meta.put("pose", arr)
            }
            if (!send(Proto.SCAN_VIEW, meta, f.readBytes())) return stopped()
            scan.progress = i.toFloat() / n
            scan.message = "Sending to the PC · $i of $n segments"
            onChange(scan)
        }
        val t0 = System.currentTimeMillis()
        synchronized(lock) {
            while (!cancelled && linked() && acked.size < n && System.currentTimeMillis() - t0 < CONFIRM_MS) lock.wait(250)
        }
        if (cancelled || !linked() || acked.size < n) return stopped()
        send(Proto.COMMAND, JSONObject().put("cmd", "scan_sent").put("scan", scan.id).put("views", n)
            .put("name", scan.name), null)
        scan.progress = 1f
        scan.setState(PhoneScan.SENT, "On the PC · it builds the 3D model and sends it back here")
        onChange(scan)
        return true
    }

    private fun stopped(): Boolean {
        scan.setState(PhoneScan.SAVED, if (cancelled) "" else "The link to the PC dropped: send it again")
        onChange(scan)
        return false
    }

    companion object {
        const val WINDOW = 3
        const val CONFIRM_MS = 60000L
    }
}

package com.iqscanner.link

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.UUID

/**
 * A scan made on the phone alone (the scanner plugged into the phone, no PC at hand).
 * Kept in the app's own storage until it is built:
 *
 *     scans/<id>/scan.properties     name, when, views, state, the cloud's id for it
 *     scans/<id>/views/view_0001.jpg the view at full size (what the PC gets)
 *     scans/<id>/engine/view_0001.png the view at the 3D engine's size (what the cloud gets)
 *     scans/<id>/poses.txt           where the scanner was for each view (one line each)
 *     scans/<id>/cloud.iqpc          the 3D result, for the viewer (from the PC or the cloud)
 *
 * State: scanning (being made) -> saved -> sent (to the PC) / uploading / building ->
 * ready (the 3D result is here), or error (with its words in `message`).
 */
class PhoneScan(val dir: File) {
    val id: String get() = dir.name
    var name = ""
    var created = 0L
    var views = 0
    var state = SCANNING
    var cloudId = ""
    var uploaded = 0                  // views already in the cloud (an upload goes on from there)
    var message = ""
    var progress = 0f

    val cloudFile: File get() = File(dir, "cloud.iqpc")
    val hasResult: Boolean get() = cloudFile.isFile && cloudFile.length() > 28

    fun viewFile(i: Int) = File(dir, "views/view_%04d.jpg".format(Locale.ROOT, i))
    fun engineFile(i: Int) = File(dir, "engine/view_%04d.png".format(Locale.ROOT, i))

    @Synchronized
    fun load(): PhoneScan {
        val p = Properties()
        try {
            FileInputStream(File(dir, META)).use { p.load(it) }
        } catch (_: Exception) {
        }
        name = p.getProperty("name", "")
        created = p.getProperty("created", "0").toLongOrNull() ?: 0L
        views = p.getProperty("views", "0").toIntOrNull() ?: 0
        state = p.getProperty("state", SAVED)
        cloudId = p.getProperty("cloud_id", "")
        uploaded = p.getProperty("uploaded", "0").toIntOrNull() ?: 0
        message = p.getProperty("message", "")
        return this
    }

    /** The scan's facts on disk (written whole, then moved over the old file). */
    @Synchronized
    fun save() {
        val p = Properties()
        p.setProperty("name", name)
        p.setProperty("created", created.toString())
        p.setProperty("views", views.toString())
        p.setProperty("state", state)
        p.setProperty("cloud_id", cloudId)
        p.setProperty("uploaded", uploaded.toString())
        p.setProperty("message", message)
        val tmp = File(dir, "$META.part")
        FileOutputStream(tmp).use { p.store(it, "IQScanner Link scan") }
        tmp.renameTo(File(dir, META))
    }

    @Synchronized
    fun setState(s: String, msg: String = "", save: Boolean = true) {
        state = s
        message = msg
        if (save) save()
    }

    /** One view in (on the view thread): its full-size JPEG, the engine's copy, where the scanner was. */
    @Synchronized
    fun addView(jpeg: ByteArray, engine: ByteArray?, pose: String?): Int {
        val i = views + 1
        File(dir, "views").mkdirs()
        File(dir, "engine").mkdirs()
        viewFile(i).writeBytes(jpeg)
        if (engine != null) engineFile(i).writeBytes(engine)
        File(dir, "poses.txt").appendText("$i ${pose ?: "-"}\n")
        views = i
        save()
        return i
    }

    /** Where the scanner was for view i ("x,y,z,fx,fy,fz,ux,uy,uz"), or null. */
    fun pose(i: Int): String? {
        val f = File(dir, "poses.txt")
        if (!f.isFile) return null
        for (line in f.readLines()) {
            val sp = line.indexOf(' ')
            if (sp > 0 && line.substring(0, sp).toIntOrNull() == i) {
                val v = line.substring(sp + 1).trim()
                return if (v == "-" || v.isEmpty()) null else v
            }
        }
        return null
    }

    fun sizeBytes(): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** "12 Dec, 14:05" */
    fun whenText(): String = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date(created))

    companion object {
        const val META = "scan.properties"
        const val SCANNING = "scanning"
        const val SAVED = "saved"
        const val SENDING = "sending"
        const val SENT = "sent"
        const val UPLOADING = "uploading"
        const val BUILDING = "building"
        const val READY = "ready"
        const val ERROR = "error"
    }
}

/** Every scan made on the phone alone (newest first). */
class PhoneScans(private val root: File) {

    init {
        root.mkdirs()
    }

    fun list(): List<PhoneScan> =
        (root.listFiles { f -> f.isDirectory && File(f, PhoneScan.META).isFile } ?: emptyArray())
            .map { PhoneScan(it).load() }
            .sortedByDescending { it.created }

    fun get(id: String): PhoneScan? {
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return null
        val d = File(root, id)
        return if (File(d, PhoneScan.META).isFile) PhoneScan(d).load() else null
    }

    fun create(now: Long = System.currentTimeMillis()): PhoneScan {
        val id = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(now)) + "-" +
            UUID.randomUUID().toString().substring(0, 4)
        val d = File(root, id)
        d.mkdirs()
        val s = PhoneScan(d)
        s.created = now
        s.name = "Scan " + SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(now))
        s.state = PhoneScan.SCANNING
        s.save()
        return s
    }

    fun delete(id: String) {
        val s = get(id) ?: return
        s.dir.deleteRecursively()
    }

    /** A scan left half-made when the app closed is kept as saved (its views are all on disk). */
    fun tidy() {
        for (s in list()) {
            when {
                s.state == PhoneScan.SCANNING && s.views == 0 -> s.dir.deleteRecursively()
                s.state == PhoneScan.SCANNING -> s.setState(PhoneScan.SAVED)
                s.state == PhoneScan.SENDING -> s.setState(PhoneScan.SAVED)
            }
        }
    }
}

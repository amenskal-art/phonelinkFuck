package com.iqscanner.link

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * The phone's own way into IQScanner Cloud (cloud/phone_api.py on the PC's side): a
 * scan made without a PC is uploaded, built by the same 3D engine as the PC's builds,
 * and its 3D model comes back here for the viewer.  The address comes from the PC when
 * the phone links (CLOUD); the key the phone makes itself from the pairing key.
 */
class CloudApi(base: String, private val key: String, private val timeoutMs: Int = 30000) {

    private val base = base.trimEnd('/')

    /** A call the cloud refused (its own words), or no connection (code 0). */
    class Failure(message: String, val code: Int) : IOException(message)

    class Status(val state: String, val stage: String, val pct: Double, val msg: String, val views: Int,
                 val bytes: Long)

    fun create(views: Int, name: String, clean: Boolean): String {
        val body = JSONObject().put("views", views).put("name", name).put("clean", clean).toString()
        val o = JSONObject(String(call("POST", "/v1/scans", body.toByteArray(Charsets.UTF_8), "application/json"),
            Charsets.UTF_8))
        return o.optString("id").ifEmpty { throw Failure("The cloud gave the scan no name.", 500) }
    }

    fun putView(id: String, name: String, data: ByteArray) {
        val type = if (name.endsWith(".png")) "image/png" else "image/jpeg"
        call("PUT", "/v1/scans/$id/views/$name", data, type)
    }

    fun build(id: String) {
        call("POST", "/v1/scans/$id/build", ByteArray(0), "application/json")
    }

    /** The account's figures this month, as the PC last read them (null: none yet). */
    fun usage(): CloudUsage? = try {
        CloudUsage.fromJson(JSONObject(String(call("GET", "/v1/usage", null, null), Charsets.UTF_8)))
    } catch (e: Failure) {
        if (e.code == 404) null else throw e
    }

    fun status(id: String): Status {
        val o = JSONObject(String(call("GET", "/v1/scans/$id", null, null), Charsets.UTF_8))
        return Status(o.optString("state"), o.optString("stage"), o.optDouble("pct", 0.0), o.optString("msg"),
            o.optInt("views", 0), o.optLong("bytes", 0L))
    }

    fun download(id: String, dest: File, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val c = open("GET", "/v1/scans/$id/cloud", null)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw failure(code, c.errorStream)
            val total = c.contentLengthLong
            val tmp = File(dest.path + ".part")
            c.inputStream.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var got = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        onProgress(got, total)
                    }
                }
            }
            if (!tmp.renameTo(dest)) {
                dest.delete()
                if (!tmp.renameTo(dest)) throw IOException("could not keep the 3D model")
            }
        } finally {
            c.disconnect()
        }
    }

    fun delete(id: String) {
        call("DELETE", "/v1/scans/$id", null, null)
    }

    private fun open(method: String, path: String, type: String?): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15000
        c.readTimeout = timeoutMs
        c.setRequestProperty("X-IQS-Key", key)
        c.setRequestProperty("User-Agent", "IQScanner-Link")
        if (type != null) c.setRequestProperty("Content-Type", type)
        return c
    }

    private fun call(method: String, path: String, body: ByteArray?, type: String?): ByteArray {
        val c = open(method, path, type)
        try {
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            if (code !in 200..299) throw failure(code, c.errorStream)
            return c.inputStream.use { it.readBytes() }
        } catch (e: Failure) {
            throw e
        } catch (e: UnknownHostException) {
            throw Failure("No internet connection.", 0)
        } catch (e: SocketTimeoutException) {
            throw Failure("The cloud did not answer in time.", 0)
        } catch (e: IOException) {
            throw Failure("No connection to the cloud (${e.message ?: "network error"}).", 0)
        } finally {
            c.disconnect()
        }
    }

    private fun failure(code: Int, err: InputStream?): Failure {
        val text = try { err?.use { String(it.readBytes(), Charsets.UTF_8) } ?: "" } catch (_: IOException) { "" }
        val detail = try { JSONObject(text).optString("detail") } catch (_: Exception) { "" }
        return Failure(detail.ifEmpty {
            when (code) {
                401 -> "This phone may not use the cloud: link it to the PC once more."
                404 -> "The cloud does not know this scan (any more)."
                else -> "The cloud refused it ($code)."
            }
        }, code)
    }
}

/**
 * Builds one phone scan in the cloud, start to end: upload (going on from where an
 * earlier try stopped), build, wait, download.  Runs on its own thread; `onChange`
 * after every step (the Scans list shows it).
 */
class CloudBuild(private val api: CloudApi, private val scan: PhoneScan, private val onChange: (PhoneScan) -> Unit,
                 private val sleep: (Long) -> Unit = { Thread.sleep(it) }, private val refine: Boolean = true) {

    @Volatile var cancelled = false

    fun run() {
        try {
            if (scan.views < 2) throw CloudApi.Failure("A scan needs at least 2 segments.", 400)
            if (scan.cloudId.isEmpty()) {
                scan.cloudId = api.create(scan.views, scan.name, clean = refine)
                scan.uploaded = 0
                scan.save()
            }
            if (scan.state != PhoneScan.BUILDING) {
                upload()
                if (cancelled) return
                scan.progress = 0f
                scan.setState(PhoneScan.BUILDING, "Waiting for the 3D engine")
                onChange(scan)
                api.build(scan.cloudId)
            }
            await()
        } catch (e: CloudApi.Failure) {
            if (e.code == 404 && scan.cloudId.isNotEmpty()) {          // the cloud forgot it: a fresh start next time
                scan.cloudId = ""
                scan.uploaded = 0
            }
            scan.setState(PhoneScan.ERROR, e.message ?: "The cloud build failed.")
            onChange(scan)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            scan.setState(PhoneScan.ERROR, e.message ?: "The cloud build failed.")
            onChange(scan)
        }
    }

    private fun upload() {
        scan.setState(PhoneScan.UPLOADING, "Uploading the scan")
        onChange(scan)
        for (i in scan.uploaded + 1..scan.views) {
            if (cancelled) return
            val f = scan.engineFile(i)
            val data = if (f.isFile) f.readBytes() else scan.viewFile(i).readBytes()
            val name = if (f.isFile) "view_%04d.png".format(java.util.Locale.ROOT, i)
            else "view_%04d.jpg".format(java.util.Locale.ROOT, i)
            api.putView(scan.cloudId, name, data)
            scan.uploaded = i
            scan.progress = i.toFloat() / scan.views
            scan.message = "Uploading · $i of ${scan.views} segments"
            scan.save()
            onChange(scan)
        }
    }

    private fun await() {
        val t0 = System.currentTimeMillis()
        while (!cancelled) {
            val st = api.status(scan.cloudId)
            when (st.state) {
                "ready" -> {
                    scan.message = "Receiving the 3D model"
                    onChange(scan)
                    api.download(scan.cloudId, scan.cloudFile) { got, total ->
                        if (total > 0) {
                            scan.progress = got.toFloat() / total
                            onChange(scan)
                        }
                    }
                    PointCloud.parse(scan.cloudFile.readBytes())        // (a damaged file is an error here)
                    try { api.delete(scan.cloudId) } catch (_: Exception) { }
                    scan.progress = 1f
                    scan.setState(PhoneScan.READY, "")
                    onChange(scan)
                    return
                }
                "error" -> throw CloudApi.Failure(st.msg.ifEmpty { "The cloud build failed." }, 500)
                else -> {
                    scan.progress = st.pct.toFloat()
                    scan.message = st.msg.ifEmpty { "Building in 3D" }
                    onChange(scan)
                }
            }
            if (System.currentTimeMillis() - t0 > MAX_WAIT_MS) throw CloudApi.Failure("The cloud build took too long.", 504)
            sleep(POLL_MS)
        }
    }

    companion object {
        const val POLL_MS = 3000L
        const val MAX_WAIT_MS = 45 * 60 * 1000L
    }
}


/**
 * The cloud account this month, as the PC reads it (and keeps in the cloud for a phone
 * without the PC at hand): what was used, what the free credits covered, what is to pay,
 * and what is left of the plan's free credits.  `t`: when it was read (epoch ms).
 */
class CloudUsage(val used: Double, val credits: Double?, val toPay: Double?, val left: Double?, val allowance: Double?,
                 val t: Long) {

    /** "$0.72 used · $29.28 left" (and "· to pay $1.20" once credits are used up). */
    fun text(): String = buildString {
        append(money(used)).append(" used")
        if (toPay != null && toPay > 0.005) append(" · ").append(money(toPay)).append(" to pay")
        else if (left != null) append(" · ").append(money(left)).append(" left")
    }

    fun toJson(): JSONObject = JSONObject().put("used", used).put("credits", credits ?: JSONObject.NULL)
        .put("to_pay", toPay ?: JSONObject.NULL).put("left", left ?: JSONObject.NULL)
        .put("allowance", allowance ?: JSONObject.NULL).put("t", t / 1000.0)

    companion object {
        fun money(v: Double): String = "$" + String.format(java.util.Locale.ROOT, "%.2f", v)

        private fun opt(o: JSONObject, k: String): Double? =
            if (!o.has(k) || o.isNull(k)) null else o.optDouble(k, Double.NaN).takeIf { !it.isNaN() }

        /** From the PC's settings ("usage") or the cloud (GET /v1/usage); `t` in seconds there. */
        fun fromJson(o: JSONObject?, now: Long = System.currentTimeMillis()): CloudUsage? {
            if (o == null || !o.has("used")) return null
            val used = opt(o, "used") ?: return null
            val t = opt(o, "t")?.let { (it * 1000).toLong() } ?: now
            return CloudUsage(used, opt(o, "credits"), opt(o, "to_pay"), opt(o, "left"), opt(o, "allowance"), t)
        }

        fun fromString(s: String?): CloudUsage? = try {
            if (s.isNullOrEmpty()) null else fromJson(JSONObject(s))
        } catch (_: Exception) {
            null
        }
    }
}


/**
 * The build card on the main screen for a scan built from the phone in the cloud (1.1.9.3:
 * Build 3D works without the PC): the same look as a PC build's steps, from the scan's
 * state.  Rows: (state todo|busy|ok|error, label, detail).
 */
object PhoneBuildCard {
    val STEPS = listOf("save" to "Saving the scan", "send" to "Uploading to IQScanner Cloud",
        "model" to "Reconstructing in 3D", "download" to "Receiving the 3D model", "ready" to "Ready on this phone")

    /** `saving`: the scan's last segments are still being written (before it is saved). */
    fun rows(state: String, message: String, views: Int, uploaded: Int, saving: Boolean): List<Triple<String, String, String>> {
        // the step running now (0..4), and whether it failed there
        val receiving = state == PhoneScan.BUILDING && message.startsWith("Receiving")
        val at = when {
            saving -> 0
            state == PhoneScan.READY -> 5
            state == PhoneScan.UPLOADING -> 1
            state == PhoneScan.BUILDING -> if (receiving) 3 else 2
            state == PhoneScan.ERROR -> if (uploaded < views) 1 else 2
            else -> 1                                   // saved, waiting for the cloud
        }
        val failed = state == PhoneScan.ERROR
        return STEPS.mapIndexed { i, (_, label) ->
            when {
                i < at -> Triple("ok", label, when (i) {
                    1 -> "$views segments uploaded"
                    else -> ""
                })
                i == at && failed -> Triple("error", label, message.ifEmpty { "The cloud build failed." })
                i == at -> Triple("busy", label, when {
                    i == 0 -> "$views segments"
                    i == 1 && state != PhoneScan.UPLOADING -> message.ifEmpty { "Waiting for the cloud" }
                    else -> message
                })
                else -> Triple("todo", label, "")
            }
        }
    }
}

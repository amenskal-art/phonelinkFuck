package com.iqscanner.link

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Scans made on the phone alone: kept on the phone, sent to the PC, read by the viewer. */
class PhoneScansTest {

    private fun tmp(): File = Files.createTempDirectory("iqs-scans").toFile()

    @Test
    fun aScanIsKeptViewByViewAndSurvivesARestart() {
        val dir = tmp()
        val scans = PhoneScans(dir)
        val s = scans.create(1_700_000_000_000L)
        assertEquals(PhoneScan.SCANNING, s.state)
        assertEquals(1, s.addView(byteArrayOf(1, 2, 3), byteArrayOf(9), "0.1,0,0,0,0,-1,0,1,0"))
        assertEquals(2, s.addView(byteArrayOf(4, 5), null, null))
        assertEquals("0.1,0,0,0,0,-1,0,1,0", s.pose(1))
        assertNull(s.pose(2))
        assertTrue(s.engineFile(1).isFile && !s.engineFile(2).isFile)
        // the app closed half-way: the scan is kept as saved, an empty one goes
        val empty = scans.create(1_700_000_100_000L)
        PhoneScans(dir).tidy()
        val again = PhoneScans(dir).list()
        assertEquals(listOf(s.id), again.map { it.id })
        assertEquals(PhoneScan.SAVED, again[0].state)
        assertEquals(2, again[0].views)
        assertNull(scans.get(empty.id))
        assertNull(scans.get("../../etc"))
        scans.delete(s.id)
        assertTrue(scans.list().isEmpty())
    }

    @Test
    fun aScanGoesToThePcAtMostThreeViewsAhead() {
        val scans = PhoneScans(tmp())
        val s = scans.create()
        repeat(7) { s.addView(ByteArray(100) { b -> (b + it).toByte() }, null, "$it,0,0,0,0,-1,0,1,0") }
        s.setState(PhoneScan.SAVED)
        val sent = ArrayList<Pair<Int, JSONObject>>()
        var sender: ScanSender? = null
        var maxAhead = 0
        val acked = HashSet<Int>()
        sender = ScanSender(s, { kind, meta, _ ->
            sent.add(kind to meta)
            if (kind == Proto.SCAN_VIEW) {
                val i = meta.optInt("index")
                maxAhead = maxOf(maxAhead, sent.count { it.first == Proto.SCAN_VIEW } - acked.size)
                // the PC confirms each view a moment later
                Thread {
                    Thread.sleep(20)
                    synchronized(acked) { acked.add(i) }
                    sender!!.ack(i)
                }.start()
            }
            true
        }, { true }, { })
        assertTrue(sender.run())
        val views = sent.filter { it.first == Proto.SCAN_VIEW }.map { it.second }
        assertEquals((1..7).toList(), views.map { it.optInt("index") })
        assertEquals(7, views[0].optInt("of"))
        assertEquals(3.0, views[3].optJSONArray("pose")!!.optDouble(0), 1e-9)
        assertTrue("views ahead of the PC: $maxAhead", maxAhead <= ScanSender.WINDOW)
        val last = sent.last()
        assertEquals(Proto.COMMAND, last.first)
        assertEquals("scan_sent", last.second.optString("cmd"))
        assertEquals(PhoneScan.SENT, scans.get(s.id)!!.state)
    }

    @Test
    fun aDroppedLinkKeepsTheScanToSendAgain() {
        val scans = PhoneScans(tmp())
        val s = scans.create()
        repeat(5) { s.addView(ByteArray(10), null, null) }
        var linked = true
        var n = 0
        val ok = ScanSender(s, { kind, _, _ -> if (kind == Proto.SCAN_VIEW && ++n == 2) linked = false; true },
            { linked }, { }).run()
        assertFalse(ok)
        val again = scans.get(s.id)!!
        assertEquals(PhoneScan.SAVED, again.state)
        assertTrue(again.message.contains("send it again"))
    }

    @Test
    fun theViewerReadsTheScansPointCloud() {
        // as cloud/phone_api.py pack_cloud writes it: centre (1, 2, 3), two points
        val n = 2
        val b = ByteBuffer.allocate(28 + n * 15).order(ByteOrder.LITTLE_ENDIAN)
        b.put("IQPC".toByteArray()).putInt(1).putInt(n).putFloat(1f).putFloat(2f).putFloat(3f).putFloat(2.5f)
        b.putFloat(1f).putFloat(2f).putFloat(3f)            // at the centre
        b.putFloat(2f).putFloat(4f).putFloat(6f)            // right, down, ahead of it
        b.put(byteArrayOf(10, 20, 30, 40, 50, 60))
        val pc = PointCloud.parse(b.array())
        assertEquals(2, pc.count)
        assertEquals(2.5f, pc.radius)
        val p = FloatArray(6).also { pc.positions.get(it) }
        val want = floatArrayOf(0f, 0f, 0f, 1f, -2f, -3f)              // centred, y up, z towards the viewer
        for (i in want.indices) assertEquals(want[i], p[i], 1e-6f)
        assertEquals(40.toByte(), pc.colors.get(3))
        try {
            PointCloud.parse(b.array().copyOf(40))
            error("a cut-short file was read")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun cloudUsageReadsThePcsFiguresAndSaysThemShortly() {
        val u = CloudUsage.fromJson(org.json.JSONObject("{\"used\": 0.72, \"credits\": 0.72, \"to_pay\": 0.0, " +
            "\"left\": 29.28, \"allowance\": 30, \"t\": 1765000000}"))!!
        org.junit.Assert.assertEquals("$0.72 used · $29.28 left", u.text())
        org.junit.Assert.assertEquals(1765000000000L, u.t)
        val back = CloudUsage.fromString(u.toJson().toString())!!
        org.junit.Assert.assertEquals(u.text(), back.text())
        val paying = CloudUsage.fromJson(org.json.JSONObject("{\"used\": 31.2, \"credits\": 30, \"to_pay\": 1.2, " +
            "\"left\": 0}"))!!
        org.junit.Assert.assertEquals("$31.20 used · $1.20 to pay", paying.text())
        org.junit.Assert.assertNull(CloudUsage.fromJson(org.json.JSONObject("{}")))
        org.junit.Assert.assertNull(CloudUsage.fromString("not json"))
    }
}


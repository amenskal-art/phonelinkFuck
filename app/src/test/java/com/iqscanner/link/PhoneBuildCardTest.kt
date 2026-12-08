package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneBuildCardTest {
    private fun states(r: List<Triple<String, String, String>>) = r.joinToString(" ") { it.first }

    @Test
    fun followsTheScanFromSavingToReady() {
        assertEquals("busy todo todo todo todo", states(PhoneBuildCard.rows(PhoneScan.SCANNING, "", 12, 0, saving = true)))
        val wait = PhoneBuildCard.rows(PhoneScan.SAVED, "Waiting for the cloud", 12, 0, saving = false)
        assertEquals("ok busy todo todo todo", states(wait))
        assertEquals("Waiting for the cloud", wait[1].third)
        val up = PhoneBuildCard.rows(PhoneScan.UPLOADING, "Uploading · 3 of 12 segments", 12, 3, saving = false)
        assertEquals("ok busy todo todo todo", states(up))
        assertEquals("Uploading · 3 of 12 segments", up[1].third)
        val model = PhoneBuildCard.rows(PhoneScan.BUILDING, "Waiting for the 3D engine", 12, 12, saving = false)
        assertEquals("ok ok busy todo todo", states(model))
        assertEquals("12 segments uploaded", model[1].third)
        assertEquals("ok ok ok busy todo",
            states(PhoneBuildCard.rows(PhoneScan.BUILDING, "Receiving the 3D model", 12, 12, saving = false)))
        assertEquals("ok ok ok ok ok", states(PhoneBuildCard.rows(PhoneScan.READY, "", 12, 12, saving = false)))
    }

    @Test
    fun aFailureShowsWhereItStopped() {
        val up = PhoneBuildCard.rows(PhoneScan.ERROR, "No connection", 12, 4, saving = false)
        assertEquals("ok error todo todo todo", states(up))
        assertEquals("No connection", up[1].third)
        assertEquals("ok ok error todo todo", states(PhoneBuildCard.rows(PhoneScan.ERROR, "", 12, 12, saving = false)))
    }
}

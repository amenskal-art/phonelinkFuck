package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Scanner names in IQScanner's words: the same rules as the PC (scanner/devices.py). */
class LabelTest {
    @Test
    fun namesAreThreeDScannerWordsOnly() {
        val cases = mapOf(
            "webcamproduct" to "3D Scanner",
            "4K AI Camera" to "4K 3D Scanner",
            "AI Webcam" to "3D Scanner",
            "HD AI-Powered Webcam" to "HD 3D Scanner",
            "AI Smart Camera" to "3D Scanner",
            "A.I. 4K Camera" to "4K 3D Scanner",
            "4K Ultra HD Camera (AI)" to "4K 3D Scanner",
            "Aiptek Camera" to "3D Scanner",
            "AIDA Imaging" to "3D Scanner",
            "USB 2.0 Camera" to "3D Scanner",
            "Logitech BRIO" to "3D Scanner",
            "HD Pro Webcam C920" to "HD 3D Scanner",
            "Full HD 1080P Webcam" to "Full HD 3D Scanner",
            "2K QHD cam" to "2K 3D Scanner",
            "HDMI Capture Device" to "3D Scanner",
            "UHD Model X" to "4K 3D Scanner",
            "IQ 3D Scanner (simulated)" to "3D Scanner",
            "" to "3D Scanner")
        val banned = listOf("cam", "web", "ai", "a.i.", "model", "product", "imag", "photo", "captur", "usb")
        for ((name, want) in cases) {
            val got = ScannerId.scannerLabel(name)
            assertEquals(name, want, got)
            assertEquals(name, want, ScannerId.scannerLabel(got))      // the PC labels it again: the same
            for (w in got.split(" ")) for (b in banned) assertFalse(got, w.lowercase().contains(b))
        }
    }

    @Test
    fun aSavedLockIsDescribedInTodaysWords() {
        val id = ScannerId("0c45", "6366", "SN1", "4K AI Scanner")
        assertEquals("4K 3D Scanner · 0C45:6366 · S/N SN1", id.describe())
        assertEquals("3D Scanner · 1BCF:2C99", ScannerId("1bcf", "2c99", "", "webcamproduct").describe())
    }
}

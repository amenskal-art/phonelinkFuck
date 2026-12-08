package com.iqscanner.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream

/** The protocol must match the PC's scanner/phone_link.py byte for byte (values from it). */
class ProtocolTest {
    private val key = ByteArray(20) { (it + 1).toByte() }

    @Test
    fun base32_matches_the_pc() {
        assertEquals("AEBAGBAFAYDQQCIKBMGA2DQPCAIREEYU", Base32.encode(key))
        assertArrayEquals(key, Base32.decode("AEBAGBAFAYDQQCIKBMGA2DQPCAIREEYU"))
        assertArrayEquals(key, Base32.decode("aebagbafaydqqcikbmga2dqpcaireeyu===="))
        assertNull(Base32.decode("not base32!"))
    }

    @Test
    fun proof_of_the_key_matches_the_pc() {
        assertEquals("e5e238bbf7262e01e0056ff09ae06fac215fc126e1530843021cd1821197f1ec",
            Proto.mac(key, "abc123", "phone-1"))
        assertEquals("07bde003f089e6b6", Proto.keyId(key))
    }

    @Test
    fun framing_matches_the_pc() {
        assertEquals("200000000b7b227669657773223a337d", Proto.pack(Proto.STATUS, "{\"views\":3}").toHex())
        assertEquals("1000000010000000097b22736571223a317dffd8ff",
            Proto.pack(Proto.LIVE, "{\"seq\":1}", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())).toHex())
        val both = Proto.pack(Proto.STATUS, "{\"views\":3}") +
            Proto.pack(Proto.VIEW, "{\"index\":2}", byteArrayOf(1, 2, 3))
        val inp = DataInputStream(ByteArrayInputStream(both))
        val a = Proto.read(inp)
        assertEquals(Proto.STATUS, a.kind)
        assertEquals("{\"views\":3}", a.json)
        assertNull(a.blob)
        val b = Proto.read(inp)
        assertEquals(Proto.VIEW, b.kind)
        assertEquals("{\"index\":2}", b.json)
        assertArrayEquals(byteArrayOf(1, 2, 3), b.blob)
        // the PC's confirmation of a live frame shown (IQScanner 1.1.5), as it sends it
        val ack = Proto.read(DataInputStream(ByteArrayInputStream("13000000097b22736571223a377d".fromHex())))
        assertEquals(Proto.LIVE_ACK, ack.kind)
        assertEquals("{\"seq\":7}", ack.json)
        assertTrue("live_ack" in Proto.FEATURES && "room" in Proto.FEATURES)
    }

    private fun String.fromHex() = ByteArray(length / 2) { substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test
    fun the_cloud_key_matches_the_pc() {
        // tests/test_phone_scans.py: cloud_key(bytes(range(20)))
        assertEquals("mnsjitzrob6zyoozpwaia3vjdsdvdr5q", Proto.cloudKey(ByteArray(20) { it.toByte() }))
        assertTrue(Proto.isBinary(Proto.SCAN_VIEW) && Proto.isBinary(Proto.POINTS) && !Proto.isBinary(Proto.SCANS))
        assertTrue("phone_scans" in Proto.FEATURES && "controls2" in Proto.FEATURES)
    }

    @Test
    fun the_pcs_code_is_read() {
        val p = Pairing.parse("iqscanner://link?v=1&h=192.168.1.20,10.0.0.5&p=47820&k=AEBAGBAFAYDQQCIKBMGA2DQPCAIREEYU&n=Workshop%20PC")
        assertNotNull(p)
        p!!
        assertEquals(listOf("192.168.1.20", "10.0.0.5"), p.hosts)
        assertEquals(47820, p.port)
        assertArrayEquals(key, p.key)
        assertEquals("Workshop PC", p.pcName)
        val again = Pairing.decode(p.withHost("10.0.0.5", 47821).encode())!!
        assertEquals(listOf("10.0.0.5", "192.168.1.20"), again.hosts)
        assertEquals(47821, again.port)
        assertEquals("Workshop PC", again.pcName)
        assertNull(Pairing.parse("https://example.com/?v=1"))
        assertNull(Pairing.parse("iqscanner://link?v=2&h=1.2.3.4&p=1&k=AEBAGBAFAYDQQCIKBMGA2DQPCAIREEYU"))
        assertNull(Pairing.parse("iqscanner://link?v=1&h=1.2.3.4&p=1&k=AEBA"))         // key too short
    }

    @Test
    fun the_developer_password_is_the_pcs() {
        assertTrue(DevPassword.check("Amenisthebest20021"))
        assertFalse(DevPassword.check("amenisthebest20021"))
        assertFalse(DevPassword.check(""))
    }
}

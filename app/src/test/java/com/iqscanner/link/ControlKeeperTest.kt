package com.iqscanner.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scanner's settings on the phone (ControlKeeper): few USB requests, the PC's values
 * kept as asked, a report only when something changed, and a watchdog that never fights
 * the scanner without end.  (1.1.7: a report after every change, the PC answering each
 * report with changes, flooded the scanner until its picture froze.)
 */
class ControlKeeperTest {

    /** A UVC scanner: counts the USB requests; can round values to its steps or drift back to auto. */
    class FakeScanner : SettingsDevice {
        val state = linkedMapOf("exposure" to (212 to true), "white_balance" to (4600 to true), "brightness" to (0 to false))
        var lists = 0
        var reads = 0
        var sets = 0
        var driftToAuto: String? = null
        var step = 1

        override fun list(): List<ControlItem> {
            lists++
            return listOf(
                ControlItem("exposure", 1, 5000, 156, state["exposure"]!!.first, true, state["exposure"]!!.second, "100us"),
                ControlItem("white_balance", 2800, 6500, 4600, state["white_balance"]!!.first, true,
                    state["white_balance"]!!.second),
                ControlItem("brightness", -64, 64, 0, state["brightness"]!!.first, false, false))
        }

        override fun read(key: String): Pair<Int, Boolean>? {
            reads++
            val s = state[key] ?: return null
            if (driftToAuto == key && !s.second) state[key] = s.first to true
            return state[key]
        }

        override fun set(key: String, value: Int?, auto: Boolean?) {
            sets++
            val (v, a) = state[key] ?: return
            if (auto == true) {
                state[key] = v to true
                return
            }
            val nv = if (value != null) (value / step) * step else v
            state[key] = nv to false
        }
    }

    class MemStore : LockStore {
        val m = HashMap<String, MutableMap<String, ControlLock>>()
        override fun load(scanner: String): MutableMap<String, ControlLock> = LinkedHashMap(m[scanner] ?: emptyMap())
        override fun save(scanner: String, locks: Map<String, ControlLock>) {
            m[scanner] = LinkedHashMap(locks)
        }
    }

    private var now = 1_000_000L
    private val store = MemStore()
    private val keeper = ControlKeeper(store) { now }

    @Test
    fun keptValuesGoBackOnOpeningAndAQuietMinuteCostsFewRequests() {
        store.m["s1"] = mutableMapOf("exposure" to ControlLock(false, 300))
        val dev = FakeScanner()
        keeper.opened(dev, "s1")
        assertEquals(300 to false, dev.state["exposure"])
        assertEquals(1, dev.lists)
        val first = keeper.report(force = true)!!
        assertEquals(1, first.cam)
        assertEquals(300, first.items.first { it.key == "exposure" }.value)
        val before = dev.reads + dev.sets + dev.lists
        var reports = 0
        repeat(60) {
            now += 1000
            if (keeper.tick() != null) reports++
        }
        val used = dev.reads + dev.sets + dev.lists - before
        assertEquals("nothing changed: nothing reported", 0, reports)
        assertEquals(1, dev.lists)
        // the locked one every 3 s (20) + all three every 15 s (12): never a flood
        assertTrue("USB requests in a quiet minute: $used", used <= 36)
    }

    @Test
    fun aChangeIsKeptAsAskedAndReportedOnce() {
        val dev = FakeScanner().also { it.step = 10 }
        keeper.opened(dev, "s1")
        assertNotNull(keeper.report(force = false))               // the first report
        now += 1000
        keeper.set("exposure", 333, null)                         // the scanner rounds it to 330
        assertEquals(ControlLock(false, 330), store.m["s1"]!!["exposure"])
        val r = keeper.report(force = false)!!
        assertEquals(330 to false, r.items.first { it.key == "exposure" }.let { it.value to it.auto })
        assertNull("the same again: no report", keeper.report(force = false))
        now += 1000
        keeper.set("white_balance", null, true)
        assertEquals(ControlLock(true, null), store.m["s1"]!!["white_balance"])
    }

    @Test
    fun autoOffKeepsTheValueTheScannerHas() {
        val dev = FakeScanner()
        keeper.opened(dev, "s1")
        keeper.set("exposure", null, false)                       // 'Lock now' on the phone's scanner
        assertEquals(212 to false, dev.state["exposure"])
        assertEquals(ControlLock(false, 212), store.m["s1"]!!["exposure"])
    }

    @Test
    fun theWatchdogPutsBackButNeverFightsWithoutEnd() {
        val dev = FakeScanner()
        keeper.opened(dev, "s1")
        keeper.set("exposure", 300, null)
        now += 1000
        keeper.tick()
        assertEquals("not right after a change", 0, keeper.reapplied)
        dev.state["exposure"] = 300 to true                       // the scanner went back to auto by itself
        now += ControlKeeper.QUIET_MS
        keeper.tick()
        assertEquals(1, keeper.reapplied)
        assertEquals(300 to false, dev.state["exposure"])
        dev.driftToAuto = "exposure"                              // ... and now it does so every time
        repeat(30) {
            now += 1000
            keeper.tick()
        }
        assertEquals(ControlKeeper.FIGHT_LIMIT, keeper.reapplied)
        val sets = dev.sets
        repeat(20) {                                              // left alone for FIGHT_PAUSE_MS
            now += 1000
            keeper.tick()
        }
        assertEquals(sets, dev.sets)
        repeat(120) {                                             // then tried again, as few times
            now += 1000
            keeper.tick()
        }
        assertTrue(keeper.reapplied <= 3 * ControlKeeper.FIGHT_LIMIT)
    }

    @Test
    fun aNewOpeningIsANewCamAndForgetClearsTheValues() {
        val dev = FakeScanner()
        keeper.opened(dev, "s1")
        keeper.set("exposure", 300, null)
        keeper.closed()
        assertNull(keeper.tick())
        keeper.opened(FakeScanner(), "s1")
        assertEquals(2, keeper.report(force = true)!!.cam)
        keeper.forget(null)
        assertTrue(store.m["s1"]!!.isEmpty())
    }

    // ------------------------------------------------------------ 1.1.9: the phone's own Lock now
    /** A scanner whose automatic exposure chose 420 but reports its default (156) while automatic. */
    private fun staleScanner() = FakeScanner().also { it.state["exposure"] = 156 to true }

    @Test
    fun lockNowOnThePhoneKeepsThePictureEvenWhenTheScannerReportsAStaleExposure() {
        val dev = staleScanner()
        keeper.opened(dev, "s1")
        // the light follows the exposure actually used: 420 while automatic, then the set value
        val light = { if (dev.state["exposure"]!!.second) 0.42 else dev.state["exposure"]!!.first / 1000.0 }
        val (done, kept) = keeper.lockNow(light) { }
        assertTrue(done.contains("exposure") && done.contains("white_balance"))
        assertTrue(kept.isEmpty())
        val (v, auto) = dev.state["exposure"]!!
        assertTrue("manual now", !auto)
        assertTrue("searched to the light it had: $v", v in 350..504)
        assertEquals(ControlLock(false, v), store.m["s1"]!!["exposure"])
        assertEquals(false, store.m["s1"]!!["white_balance"]!!.auto)
    }

    @Test
    fun anExposureThatCantBeHeldGoesBackToAutomatic() {
        val dev = staleScanner()
        keeper.opened(dev, "s1")
        // a scanner whose picture never follows the value set
        val light = { if (dev.state["exposure"]!!.second) 0.42 else 0.05 }
        val (done, kept) = keeper.lockNow(light) { }
        assertEquals(listOf("exposure"), kept)
        assertTrue(done.contains("white_balance"))
        assertEquals(true, dev.state["exposure"]!!.second)
        assertEquals(ControlLock(true, null), store.m["s1"]!!["exposure"])
        // Automatic again for the rest; a setting back to the scanner's own default
        val back = keeper.unlockAuto()
        assertEquals(listOf("white_balance"), back)
        assertEquals(true, dev.state["white_balance"]!!.second)
        keeper.set("brightness", 20, false)
        keeper.reset("brightness")
        assertEquals(0 to false, dev.state["brightness"])
        assertNull(store.m["s1"]!!["brightness"])
    }

    @Test
    fun theSoundsAreShortCleanAndNeverClip() {
        for (k in SoundSynth.Kind.values()) {
            val pcm = SoundSynth.make(k)
            val secs = pcm.size.toDouble() / SoundSynth.RATE
            assertTrue("$k lasts $secs s", secs in 0.08..0.9)
            val peak = pcm.maxOf { kotlin.math.abs(it.toInt()) }
            assertTrue("$k peaks at $peak", peak in 19000..21500)          // -4 dBFS
            assertEquals("$k ends quietly", 0, pcm.takeLast(20).count { kotlin.math.abs(it.toInt()) > 3000 })
        }
    }
}


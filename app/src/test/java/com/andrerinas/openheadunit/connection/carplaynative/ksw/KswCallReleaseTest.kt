// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.content.Intent
import com.andrerinas.openheadunit.utils.AppLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * 0.27: the real [KswCallRelease] on Robolectric's main looper, with its main-thread dispatch, its broadcast receiver and
 * its off-thread confirmation; only what it reads from the unit ([KswCallRelease.Facts]) is made up, and the confirmation
 * thread is played by [runAsked]. The addresses are made up. What the unit's Bluetooth and the phones then do is for the car.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class KswCallReleaseTest {
    private val own = "021122334455"
    private val other = "021122334466"

    private var calling: Boolean? = false
    private var hfpConnected: Boolean? = null
    private var status: Int? = null
    private var linked: String? = own
    private var leased: String? = own
    private var heldBack = false
    private var iphones = setOf<String>()
    private var lineOpens = true
    private var sends = 0
    private var stillFineSaidNo = 0
    private val sentRequests = ArrayList<Pair<String?, Boolean>>()
    private val sentScopes = ArrayList<Pair<String?, KswCallRelease.ReleaseScope>>()

    private val asked = ArrayList<Runnable>()
    private val logs = ArrayList<String>()
    private val previousLogger = AppLog.LOGGER

    private val app: Application = RuntimeEnvironment.getApplication()
    private val release = KswCallRelease(app, object : KswCallRelease.Facts {
        override fun calling() = calling
        override fun hfpConnected() = hfpConnected
        override fun callStatus() = status
        override fun linked() = linked
        override fun leased(carPlay: Boolean) = leased
        override fun heldBack(carPlay: Boolean) = heldBack
        override fun iphone(address: String) = address in iphones
        override fun send(stillFine: () -> Boolean): Boolean? = send(null, false, stillFine)
        override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
            if (!stillFine()) { stillFineSaidNo++; return null }
            sends++
            sentRequests += target to (scope != KswCallRelease.ReleaseScope.CALLS_ONLY)
            sentScopes += target to scope
            return lineOpens
        }
        override fun send(target: String?, dropMedia: Boolean, stillFine: () -> Boolean): Boolean? =
            send(target, if (dropMedia) KswCallRelease.ReleaseScope.FULL_DEVICE else KswCallRelease.ReleaseScope.CALLS_ONLY, stillFine)
    }, Executor { asked += it })

    init {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) { logs += msg }
        }
    }

    @After fun after() {
        release.end()
        idle(0)
        AppLog.LOGGER = previousLogger
    }

    private fun idle(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    @Test
    fun `a reported return replaces the repeat and duplicate notifications do not move the deadline`() {
        begin()
        live(5_000)
        idle(4_650)
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_CONNECTED))
        idle(299)
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_CONNECTED))
        idle(2_700)
        runAsked()
        assertEquals(1, sends)
        idle(1)
        runAsked()
        assertEquals(2, sends)
        live(15_000)
        assertEquals(2, sends)
    }

    @Test
    fun `a silent return retains the original scheduled fallback`() {
        begin()
        live(19_000)
        assertEquals(1, sends)
        live(1_000)
        assertEquals(2, sends)
    }

    @Test
    fun `a replacement link during lookup cannot use the previous phones confirmation`() {
        begin()
        idle(5_000)
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_CONNECTED))
        idle(0)
        runAsked()
        assertEquals(0, sends)
        linked = other
        live(30_000)
        assertEquals(0, sends)
    }

    @Test
    fun `an early call broadcast blocks the imminent check and an end cannot bypass busy status`() {
        begin()
        idle(4_999)
        app.sendBroadcast(Intent(KswCallRelease.CALL_ON))
        app.sendBroadcast(Intent(KswCallRelease.CALL_OFF))
        idle(1)
        runAsked()
        assertEquals(0, sends)
        status = 4
        live(4_000)
        assertEquals(0, sends)
        status = 7
        live(1_000)
        assertEquals(1, sends)
    }

    @Test
    fun `vendor call arrives 130 ms before release while settings and broadcast lag`() {
        begin()
        idle(4_870)
        status = 4
        idle(130)
        runAsked()
        assertEquals(0, sends)
        status = 6
        live(12_000)
        assertEquals("active even if the broadcast was lost", 0, sends)
        status = 7
        live(2_000)
        assertEquals("hang-up can persist until disconnect", 1, sends)
        live(16_000)
        assertEquals("the protected first attempt keeps its repeat", 2, sends)
    }

    @Test
    fun `lost call update after a positive signal needs fresh idle evidence`() {
        begin()
        status = 4
        live(5_000)
        status = null
        live(6_000)
        assertEquals(0, sends)
        status = 0
        calling = null
        live(2_000)
        assertEquals(0, sends)
        calling = false
        live(2_000)
        assertEquals(1, sends)
    }

    @Test
    fun `a call broadcast during identity lookup vetoes that answer even with stale idle settings`() {
        begin()
        idle(5_000)
        repeat(2) { app.sendBroadcast(Intent(KswCallRelease.CALL_ON)) }
        idle(0)
        runAsked()
        assertEquals(0, sends)
        calling = true
        live(8_000)
        assertEquals(0, sends)
        calling = false
        status = 0
        live(3_000)
        assertEquals("fresh idle recovers a missing end broadcast", 1, sends)
    }

    @Test
    fun `a vendor hold does not cross a session replacement`() {
        begin()
        idle(5_000)
        status = 4
        live(1_000)
        release.end()
        idle(0)
        status = null
        begin()
        live(5_000)
        assertEquals("a new session can run on legacy firmware", 1, sends)
    }

    /** The confirmation thread answers what was asked so far; its answers are posted to the main thread. */
    private fun runAsked() { val now = asked.toList(); asked.clear(); now.forEach { it.run() }; idle(0) }

    /** [ms] in steps of a second, the confirmation thread answering at once. */
    private fun live(ms: Long) { var left = ms; while (left > 0) { idle(1_000); runAsked(); left -= 1_000 } }

    private fun begin(carPlay: Boolean = false, peer: String? = null) { release.begin(carPlay, peer); idle(0) }

    @Test
    fun `the session's own phone on the link is let go of, a moment after the session began`() {
        begin()
        live(CallReleasePolicy.FIRST_MS - 1_000)
        assertEquals(0, sends)
        live(1_000)
        assertEquals(1, sends)
        assertTrue(logs.any { "calls let go of by this unit's Bluetooth: asked" in it })
    }

    @Test
    fun `nothing is let go of while the unit's call status is unavailable`() {
        calling = null
        begin()
        live(60_000)
        assertEquals(0, sends)
        assertTrue("not even asked which phone the link has", asked.isEmpty())
        assertEquals(1, logs.count { "call status is unavailable" in it })
        calling = false
        live(1_000)
        assertEquals(1, sends)
    }

    @Test
    fun `another phone on the link is not let go of, within a few tries`() {
        linked = other
        begin()
        var confirms = 0
        repeat(120) { idle(1_000); confirms += asked.size; runAsked() }
        assertEquals(0, sends)
        assertTrue("bounded: $confirms", confirms in 1..5)
        assertTrue(logs.any { "another phone than this session's" in it })
    }

    @Test
    fun `an unidentified link with no session phone never emits an untargeted disconnect (RC5-06)`() {
        linked = null
        leased = null
        calling = false
        begin()
        live(60_000)
        assertEquals("never disconnect an unidentified phone", 0, sends)
        assertTrue(logs.any { "skipping untargeted release" in it })
        // Once the session phone is identified, targeted release proceeds immediately on the next session.
        release.end(); idle(0)
        leased = own
        begin()
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(1, sends)
        assertEquals(listOf(own to KswCallRelease.ReleaseScope.CALLS_ONLY), sentScopes)
    }

    @Test
    fun `Android Auto without a module lease is confirmed by its handshake's phone`() {
        leased = null
        begin(peer = "02:11:22:33:44:55")
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(1, sends)
        release.end(); idle(0)
        // A handshake phone that is not the linked one is another phone.
        begin(peer = other)
        live(60_000)
        assertEquals(1, sends)
    }

    @Test
    fun `without a lease or a handshake phone, both CarPlay and AA refuse phone-type identity guesses`() {
        leased = null
        // A known iPhone alone does not establish ownership of this CarPlay session.
        iphones = setOf(own)
        begin(carPlay = true)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(0, sends)
        release.end(); idle(0)
        // Android Auto with an iPhone on the link: another phone.
        begin(carPlay = false)
        live(60_000)
        assertEquals(0, sends)
        assertTrue(logs.any { "another phone than this session's" in it })
        release.end(); idle(0)
        // RC10-04: Android Auto with own == null and an unidentified Android phone on HFP must NEVER guess/disconnect it.
        iphones = emptySet()
        begin(carPlay = false)
        live(60_000)
        assertEquals("AA must never disconnect an unidentified Android phone on HFP", 0, sends)
        assertTrue(logs.any { "skipping untargeted release" in it })
        release.end(); idle(0)
        // CarPlay with an Android phone on the link: another phone.
        begin(carPlay = true)
        live(60_000)
        assertEquals(0, sends)
    }

    @Test
    fun `a confirmation that comes back after the session ended or was replaced does nothing`() {
        begin()
        idle(CallReleasePolicy.FIRST_MS)
        val late = asked.toList()
        asked.clear()
        assertEquals(1, late.size)
        release.end(); idle(0)
        begin()
        late.forEach { it.run() }
        idle(0)
        assertEquals("the old session's answer sends nothing", 0, sends)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals("the new session's own release", 1, sends)
    }

    @Test
    fun `a call that starts while the link is confirmed is never cut off`() {
        begin()
        idle(CallReleasePolicy.FIRST_MS)
        calling = true
        runAsked()
        assertEquals(0, sends)
        assertEquals(1, stillFineSaidNo)
        live(30_000)
        assertEquals("held for as long as the call lasts", 0, sends)
        calling = false
        live(2_000)
        assertEquals(1, sends)
    }

    @Test
    fun `an iPhone on the module holds Android Auto's release back, also when it arrives during the confirmation`() {
        begin()
        idle(CallReleasePolicy.FIRST_MS)
        heldBack = true
        runAsked()
        assertEquals(0, sends)
        live(10_000)
        assertEquals(0, sends)
        heldBack = false
        live(2_000)
        assertEquals(1, sends)
    }

    @Test
    fun `a confirmation that never answers is given up and counts as not sent`() {
        begin()
        idle(CallReleasePolicy.FIRST_MS)
        val hung = asked.toList()
        asked.clear()
        idle(KswCallRelease.CONFIRM_LIMIT_MS)
        assertTrue(logs.any { "did not say in time" in it })
        idle(CallReleasePolicy.TICK_MS)
        assertEquals("asked again", 1, asked.size)
        hung.forEach { it.run() }
        idle(0)
        assertEquals("the hung answer counts for nothing", 0, sends)
        runAsked()
        assertEquals(1, sends)
    }

    @Test
    fun `the unit's hands-free news lets the session phone go again, confirmed, at most three times in five minutes`() {
        begin()
        live(CallReleasePolicy.FIRST_MS + CallReleasePolicy.REPEAT_MS + 1_000)
        assertEquals("the first release and its repeat", 2, sends)
        repeat(5) {
            app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_CONNECTED))
            idle(0)
            live(CallReleasePolicy.RETURN_MS + 1_000)
        }
        assertEquals(2 + CallReleasePolicy.MAX_RETURNS, sends)
        assertEquals(5, logs.count { "connected a phone's calls again" in it })
        // A broadcast for another phone's link is not confirmed.
        live(CallReleasePolicy.HANDS_FREE_WINDOW_MS)
        linked = other
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_CONNECTED))
        idle(0)
        live(30_000)
        assertEquals(2 + CallReleasePolicy.MAX_RETURNS, sends)
    }

    @Test
    fun `after the session nothing is listened to or sent`() {
        begin()
        live(CallReleasePolicy.FIRST_MS + CallReleasePolicy.REPEAT_MS + 1_000)
        release.end(); idle(0)
        val before = sends
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_CONNECTED))
        idle(0)
        live(30_000)
        assertEquals(before, sends)
        assertEquals(0, logs.count { "connected a phone's calls again" in it })
    }

    @Test
    fun `a line that does not open is tried again a few times only`() {
        lineOpens = false
        begin()
        live(120_000)
        assertTrue("bounded: $sends", sends in 2..5)
    }

    /** 0.30 (I-5): the call of the 0.29 parked test, as the unit's Bluetooth reported it. */
    @Test
    fun `a call on the unit is logged from its start to its end, waits for its end, and nothing in it names the phone`() {
        begin()
        live(CallReleasePolicy.FIRST_MS + 1_000)
        val before = sends
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_CONNECTED).putExtra("number", "5550100"))
        idle(800)
        calling = true
        app.sendBroadcast(Intent(KswCallRelease.CALL_ON).putExtra("number", "5550100"))
        idle(0)
        live(10_000)
        assertEquals("never during the call", before, sends)
        calling = false
        app.sendBroadcast(Intent(KswCallRelease.CALL_OFF))
        idle(0)
        live(CallReleasePolicy.REPEAT_MS)
        assertEquals("let go of after the call, on its schedule", before + 1, sends)
        val call = logs.filter { "call 1" in it }
        assertEquals(3, call.size)
        assertTrue(call[0], "on this unit's hands-free link" in call[0] && "800 ms after" in call[0] && "not known here" in call[0])
        assertTrue(call[1], "not let go of while it lasts" in call[1])
        assertTrue(call[2], "ended after" in call[2])
        assertTrue(logs.none { "5550100" in it || own in it })
        assertTrue("no claim of where the sound is", logs.none { "BMW" in it || "in the car" in it })
    }

    @Test
    fun `call news outside a session or for a call it did not see start is not followed`() {
        app.sendBroadcast(Intent(KswCallRelease.CALL_ON))
        idle(0)
        assertTrue(logs.none { "call 1" in it })
        begin()
        app.sendBroadcast(Intent(KswCallRelease.CALL_OFF))
        idle(0)
        assertEquals(1, logs.count { "began before this session followed it" in it })
        assertEquals(0, sends)
    }

    @Test
    fun `the timeline counts each call once and starts again with each session`() {
        val lines = ArrayList<String>()
        val timeline = CallTimeline { lines += it }
        timeline.begin()
        timeline.call(1_000)
        timeline.call(1_500)
        timeline.held()
        timeline.held()
        timeline.hungUp(9_000)
        timeline.call(20_000)
        timeline.hungUp(21_000)
        assertEquals(5, lines.size)
        assertTrue(lines[2], "call 1 ended after 8000 ms" in lines[2])
        assertTrue(lines[3], "call 2 of the session" in lines[3])
        timeline.begin()
        timeline.call(0)
        assertTrue(lines.last(), "call 1 of the session" in lines.last())
    }

    @Test
    fun `heldBack logs once when delaying a due release and releases once cleared`() {
        heldBack = true
        begin()
        live(CallReleasePolicy.FIRST_MS + 5_000)
        assertEquals(0, sends)
        assertEquals(1, logs.count { "hands-free release is held back" in it })
        heldBack = false
        live(2_000)
        assertEquals(1, sends)
    }

    @Test
    fun `CarPlay drops calls and media targeted to the confirmed session phone`() {
        begin(carPlay = true)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(listOf(own to true), sentRequests)
        assertTrue(logs.any { "serial write accepted; profile state pending vendor) (calls + media)" in it })
    }

    @Test
    fun `Android Auto drops calls only targeted to the confirmed session phone`() {
        begin(carPlay = false)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(listOf(own to false), sentRequests)
        assertTrue(logs.any { "calls let go of by this unit's Bluetooth: asked" in it })
        assertTrue(logs.none { "(calls + media)" in it })
    }

    @Test
    fun `CarPlay never sends any disconnect without a confirmed target address`() {
        linked = null
        leased = null
        begin(carPlay = true)
        live(CallReleasePolicy.FIRST_MS)
        assertTrue(sentRequests.isEmpty())
        assertTrue(logs.any { "skipping untargeted release" in it })
    }

    @Test
    fun `CarPlay does not disconnect a second phone that connects after the session phone left`() {
        begin(carPlay = true)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(1, sends)
        linked = other
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_CONNECTED))
        idle(0)
        live(30_000)
        assertEquals("second phone must never be disconnected", 1, sends)
        assertTrue(logs.any { "another phone than this session's" in it })
    }

    @Test
    fun `Android Auto with Audio Sink off drops calls and media while keeping SPP intact`() {
        release.begin(carPlay = false, peer = null, releaseMedia = true)
        idle(0)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(listOf(own to KswCallRelease.ReleaseScope.CALLS_AND_MEDIA), sentScopes)
        assertTrue(logs.any { "serial write accepted; profile state pending vendor) (calls + media, SPP kept)" in it })
    }

    @Test
    fun `CarPlay uses full device disconnect scope for confirmed session phone`() {
        begin(carPlay = true)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(listOf(own to KswCallRelease.ReleaseScope.FULL_DEVICE), sentScopes)
    }

    @Test
    fun `RC9 CarPlay-to-AA WPP-over-TCP switch with stale iPhone connectedAddr and A2DP-only releases verified Android phone`() {
        // Reproduces RC9 Run 2 09:32:36: iPhone disconnected after CarPlay (ksw_bluetooth=0),
        // wits_pms connectedAddr still holds the stale iPhone MAC, Android joined via WPP-over-TCP
        // (no RFCOMM module lease) with verified peer identity, and Audio Sink is OFF.
        leased = null
        hfpConnected = false
        linked = other // stale disconnected iPhone address in wits_pms
        iphones = setOf(other)
        release.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
        idle(0)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(listOf(own to KswCallRelease.ReleaseScope.CALLS_AND_MEDIA), sentScopes)
        assertTrue(logs.none { "another phone than this session's" in it })
    }

    @Test
    fun `stale connectedAddr with no verified session peer never triggers release when HFP is idle`() {
        leased = null
        hfpConnected = false
        linked = other // stale Android phone in wits_pms, not actively connected
        iphones = emptySet()
        release.begin(carPlay = false, peer = null, releaseMedia = true)
        idle(0)
        live(60_000)
        assertEquals("fail-safe: must not guess from stale connectedAddr", 0, sends)
        assertTrue(logs.any { "skipping untargeted release" in it })
    }

    @Test
    fun `two phones simultaneously present - another phone on live HFP is untouched while verified AA phone drops A2DP only`() {
        leased = null
        hfpConnected = true
        linked = other // second phone actively on HFP
        iphones = setOf(other)
        release.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
        idle(0)
        live(CallReleasePolicy.FIRST_MS)
        assertEquals(
            "must send targeted MEDIA_ONLY for verified AA phone without touching other phone's HFP",
            listOf(own to KswCallRelease.ReleaseScope.MEDIA_ONLY),
            sentScopes,
        )
        assertTrue(logs.any { "media only; other phone kept on HFP" in it })
    }

    @Test
    fun `Audio Sink ON does not send MEDIA_ONLY when another phone is actively on HFP`() {
        leased = null
        hfpConnected = true
        linked = other
        release.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = false)
        idle(0)
        live(60_000)
        assertEquals("Audio Sink ON must not touch BT when another phone holds HFP", 0, sends)
    }

    @Test
    fun `HFP appearing between identity validation and write aborts HFP-touching send and reconfirms`() {
        leased = null
        hfpConnected = false
        linked = other // stale before lookup
        release.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
        idle(0)
        idle(CallReleasePolicy.FIRST_MS)
        // Worker runs while hfpConnected == false -> queues confirmed() on main.
        val queued = asked.toList()
        asked.clear()
        assertEquals(1, queued.size)
        // Before confirmed() executes stillFine() at the serial gate, another phone connects HFP.
        hfpConnected = true
        queued.forEach { it.run() }
        // Because worker ran after hfpConnected flipped, linked=other -> MEDIA_ONLY for own, never SE!
        idle(0)
        assertEquals(listOf(own to KswCallRelease.ReleaseScope.MEDIA_ONLY), sentScopes)
    }

    @Test
    fun `HFP appearing right after worker snapshot aborts CALLS_AND_MEDIA inside stillFine gate`() {
        leased = null
        hfpConnected = false
        linked = other
        // Use a custom release where hfpConnected flips to true inside the send gate after lookup finished.
        var flipped = false
        var gateBlocked = 0
        val scopedSends = ArrayList<Pair<String?, KswCallRelease.ReleaseScope>>()
        val queued = ArrayList<Runnable>()
        val gated = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = flipped
            override fun linked() = other
            override fun leased(carPlay: Boolean) = null
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                flipped = true // Simulate HFP connecting right as we reach the serial gate
                if (!stillFine()) { gateBlocked++; return null }
                scopedSends += target to scope
                return true
            }
        }, Executor { queued += it })
        try {
            gated.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
            idle(CallReleasePolicy.FIRST_MS)
            queued.removeAt(0).run()
            idle(0)
            assertEquals("stillFine gate must block CALLS_AND_MEDIA when HFP appeared mid-flight", 1, gateBlocked)
            assertTrue("no HFP-touching command may go out", scopedSends.isEmpty())
        } finally {
            gated.end()
            idle(0)
        }
    }

    @Test
    fun `unsolicited HANDS_FREE_DISCONNECTED triggers bounded media release without self-echo or loop`() {
        leased = null
        hfpConnected = false
        linked = null
        release.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
        idle(0)
        // Initial (5s) + repeat (15s) = 2 sends
        live(CallReleasePolicy.FIRST_MS + CallReleasePolicy.REPEAT_MS + 1_000)
        assertEquals(2, sends)
        // Broadcast right after our own release (within OWN_RELEASE_QUIET_MS) is ignored (zero self-echo).
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_DISCONNECTED))
        idle(0)
        live(KswCallRelease.OWN_RELEASE_QUIET_MS)
        assertEquals("self-echo must not trigger another release", 2, sends)
        // Unsolicited gocsdk 3 s A2DP->HFP failure bounces later are bounded to MAX_RETURNS in window.
        repeat(6) {
            app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_DISCONNECTED))
            idle(0)
            live(CallReleasePolicy.RETURN_MS + KswCallRelease.OWN_RELEASE_QUIET_MS + 1_000)
        }
        assertEquals("bounded to initial + repeat + MAX_RETURNS", 2 + CallReleasePolicy.MAX_RETURNS, sends)
        assertTrue(sentScopes.all { it == (own to KswCallRelease.ReleaseScope.CALLS_AND_MEDIA) })

        // After session ends, broadcasts do nothing (auto-connect fully restored).
        release.end()
        idle(0)
        app.sendBroadcast(Intent(KswCallRelease.HANDS_FREE_DISCONNECTED))
        idle(0)
        live(30_000)
        assertEquals(2 + CallReleasePolicy.MAX_RETURNS, sends)
    }

    @Test
    fun `late verified peer via updatePeer unlocks release after initial retries exhausted and cannot be overwritten`() {
        leased = null
        hfpConnected = false
        linked = null
        release.begin(carPlay = false, peer = null, releaseMedia = true)
        idle(0)
        live(60_000)
        assertEquals("no sends without verified identity", 0, sends)
        // Verified peer arrives later from GAL 0x8001 BluetoothPairingRequest.
        release.updatePeer("02:11:22:33:44:55")
        idle(0)
        runAsked()
        assertEquals(listOf(own to KswCallRelease.ReleaseScope.CALLS_AND_MEDIA), sentScopes)
        // A second updatePeer with a different address must not replace the confirmed session peer.
        release.updatePeer("02:11:22:33:44:66")
        idle(0)
        live(CallReleasePolicy.REPEAT_MS + 1_000)
        assertTrue(sentScopes.all { it.first == own })
    }
}

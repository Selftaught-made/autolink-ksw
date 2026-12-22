// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.content.Context
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 0.27: the real [KswCallBack]'s look serving the WiFi button's queued call, with the real [KswHandover] as the service
 * makes it. There is no unit's Bluetooth line on the JVM, so a call that gets as far as the line is "not sent" here;
 * whether the unit sends it is for the car. The addresses are made up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class KswCallBackButtonTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private var busy = false
    private val logs = ArrayList<String>()
    private val previousLogger = AppLog.LOGGER
    private var keptOut: Long? = null
    private var forOther = false

    private val calls = KswCallBack(app, object : KswCallBack.Host {
        override fun busy() = busy.also { if (it) handover.sessionLive() }
        override fun live(): KswSession? = null
        override fun stopped() = true
        override fun stoppedByUser() = true
        override fun arriving() = false
        override fun mayStartAndroidAuto() = false
        override fun onOtherPhone() = false
        override fun androidAutoUp() = true
        override fun onAndroidAutoDown() = false
    })

    private val handover: KswHandover = KswHandover(SystemClock::elapsedRealtime, object : KswHandover.Port {
        override fun call(iphone: Boolean, done: (Boolean) -> Unit) = calls.callOther(iphone, done)
        override fun cancelCall() = calls.cancelOther()
        override fun knows(iphone: Boolean) = calls.lastOf(iphone) != null
        override fun keepStoppedIphoneOut(ms: Long) { keptOut = ms.takeIf { it > 0 } }
        override fun forOtherPhone(on: Boolean) { forOther = on }
        override fun startAndroidAuto() = Unit
        override fun startCarPlayOnModule() = true
        override fun startClosedCarPlay() = Unit
    })

    init {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) { logs += msg }
        }
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit()
            .putString("phones", "021122334455,021122334466")
            .putStringSet("iphones", setOf("021122334466"))
            .commit()
        android.provider.Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
    }

    @After fun after() { calls.stop(); AppLog.LOGGER = previousLogger }

    private fun look() = KswCallBack::class.java.getDeclaredMethod("look", Long::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(calls, SystemClock.elapsedRealtime())

    private fun press() = handover.press(KswHandover.Seen(false, true, false, stoppedByUser = true, lastWasCarPlay = true))

    @Test
    fun `a call that does not get through the unit's line undoes the handover`() {
        assertTrue(press())
        assertEquals(KswHandover.State.QUEUED, handover.state)
        assertTrue(forOther)
        look()
        assertTrue(logs.any { "calls the last Android phone for the WiFi button: the line does not open" in it })
        assertEquals(KswHandover.State.NONE, handover.state)
        assertEquals(null, keptOut)
        assertFalse(forOther)
    }

    @Test
    fun `an unavailable call status is not a free line, so nothing is sent and the handover is undone`() {
        android.provider.Settings.System.putString(app.contentResolver, KswCallCover.CALLING, null)
        press()
        look()
        assertTrue(logs.any { "not sent (a call is on or its status is unavailable" in it })
        assertEquals(KswHandover.State.NONE, handover.state)
        assertFalse(forOther)
    }

    @Test
    fun `a call on the unit stops the button's call`() {
        android.provider.Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 1)
        press()
        look()
        assertTrue(logs.any { "not sent (a call is on" in it })
        assertEquals(KswHandover.State.NONE, handover.state)
    }

    @Test
    fun `a session that came before the call-back's look is never called over`() {
        press()
        busy = true
        look()
        assertTrue(logs.none { "for the WiFi button" in it })
        assertEquals(KswHandover.State.NONE, handover.state)
        assertFalse(forOther)
    }

    @Test
    fun `a session the call-back sees only as it serves the call stops the call`() {
        press()
        // The look's first busy() still says no; the one right before the call says yes.
        var asks = 0
        val gated = KswCallBack(app, object : KswCallBack.Host {
            override fun busy() = (++asks > 1).also { if (it) handover.sessionLive() }
            override fun live(): KswSession? = null
            override fun stopped() = true
            override fun stoppedByUser() = true
            override fun arriving() = false
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        })
        val answers = ArrayList<Boolean>()
        assertTrue(gated.callOther(iphone = false) { answers += it })
        KswCallBack::class.java.getDeclaredMethod("look", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(gated, SystemClock.elapsedRealtime())
        assertEquals(listOf(false), answers)
        assertTrue(logs.any { "is not called: a session is live" in it })
        gated.stop()
    }

    @Test
    fun `stopping the call-back answers a queued call as not sent`() {
        press()
        calls.stop()
        assertEquals(KswHandover.State.NONE, handover.state)
        assertFalse(calls.callOther(iphone = false) { })
    }

    @Test
    fun `a press that lands after the call-back took the request stops its call`() {
        // The look's first busy() is before the take; the second is right before the write. The press comes between.
        var asks = 0
        lateinit var mid: KswHandover
        val raced = KswCallBack(app, object : KswCallBack.Host {
            override fun busy(): Boolean {
                if (++asks == 2) mid.press(KswHandover.Seen(false, true, false, stoppedByUser = true, lastWasCarPlay = true))
                return false
            }
            override fun live(): KswSession? = null
            override fun stopped() = true
            override fun stoppedByUser() = true
            override fun arriving() = false
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        })
        var carPlay = 0
        mid = KswHandover(SystemClock::elapsedRealtime, object : KswHandover.Port {
            override fun call(iphone: Boolean, done: (Boolean) -> Unit) = raced.callOther(iphone, done)
            override fun cancelCall() = raced.cancelOther()
            override fun knows(iphone: Boolean) = raced.lastOf(iphone) != null
            override fun keepStoppedIphoneOut(ms: Long) = Unit
            override fun forOtherPhone(on: Boolean) = Unit
            override fun startAndroidAuto() = Unit
            override fun startCarPlayOnModule(): Boolean { carPlay++; return true }
            override fun startClosedCarPlay() = Unit
        })
        assertTrue(mid.press(KswHandover.Seen(false, true, false, stoppedByUser = true, lastWasCarPlay = true)))
        KswCallBack::class.java.getDeclaredMethod("look", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(raced, SystemClock.elapsedRealtime())
        assertEquals("the second press went back to CarPlay", 1, carPlay)
        assertTrue(logs.any { "is not called: the request was given up" in it })
        assertTrue("nothing reached the line", logs.none { "the line does not open" in it })
        assertEquals(KswHandover.State.NONE, mid.state)
        raced.stop()
    }

    @Test
    fun `confirmed Android Auto session evicts a poisoned Android address from remembered iPhones`() {
        val androidAddr = "02AA00000001"
        val iphoneAddr = "02DD00000003"
        val prefs = app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("phones", "$androidAddr,$iphoneAddr")
            .putStringSet("iphones", setOf(androidAddr, iphoneAddr))
            .commit()

        val note = KswCallBack::class.java.getDeclaredMethod("note", String::class.java, KswSession::class.java)
            .apply { isAccessible = true }
        note.invoke(calls, androidAddr, KswSession.ANDROID_AUTO)

        val remaining = prefs.getStringSet("iphones", emptySet()).orEmpty()
        assertFalse("confirmed Android phone must be removed from iphones", androidAddr in remaining)
        assertTrue("real iPhone must remain in iphones", iphoneAddr in remaining)
        assertEquals(androidAddr, calls.lastOf(iphone = false))
        assertEquals(iphoneAddr, calls.lastOf(iphone = true))
    }
}

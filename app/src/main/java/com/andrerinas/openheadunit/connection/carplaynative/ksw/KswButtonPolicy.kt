// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

/**
 * 0.26: what the WiFi button starts on a KSW unit where both kinds of phone have been used. The car test of 0.25 (2026-12-17)
 * showed the button bringing back the very iPhone whose CarPlay the user had just stopped, again and again, while the
 * Android phone could not get in: the module still held the iPhone, so the button always chose CarPlay.
 *
 * The rule: after the user stopped one projection, the button is for the other kind of phone, if one of that kind had a
 * session on this unit before; the unit's Bluetooth is then asked once to connect it, which hangs up on the stopped one
 * at the unit's side (the phone's own Bluetooth stays on). A second press before that phone's session came brings the
 * stopped one back, so the button never locks anybody out. Without the other kind, or with nothing stopped, the button
 * does what it did in 0.25. Pure state on a caller-supplied clock; synchronized, as sessions are seen on the call-back thread.
 */
internal class KswButtonPolicy(private val clock: () -> Long) {
    enum class Choice {
        /** Leave it: an iPhone is in CarPlay or on its way into it over the module. */
        LEAVE,
        /** CarPlay for the iPhone on the module (0.25). */
        CARPLAY_ON_MODULE,
        /** Android Auto on the module, calling the last phone as before (0.25). */
        ANDROID_AUTO,
        /** Call the last Android phone, start Android Auto, and keep the stopped iPhone out of CarPlay a while. */
        CALL_ANDROID_PHONE,
        /** Call the last iPhone and let CarPlay listen; Android Auto stays stopped. */
        CALL_IPHONE,
    }

    private var handover: Choice? = null
    private var handoverAt = 0L

    /**
     * @param carPlayServing an iPhone is in CarPlay or on its way into it over the module
     * @param iphoneOnModule the module announces an iPhone
     * @param androidAutoLive an Android Auto session is live or connecting
     * @param stoppedByUser the user stopped the last session, and nothing was asked for since
     * @param lastWasCarPlay which projection ran last; null before the first
     * @param androidPhoneKnown an Android phone had a session on this unit
     * @param iphoneKnown an iPhone had a session on this unit
     */
    @Synchronized
    fun choose(
        carPlayServing: Boolean,
        iphoneOnModule: Boolean,
        androidAutoLive: Boolean,
        stoppedByUser: Boolean,
        lastWasCarPlay: Boolean?,
        androidPhoneKnown: Boolean,
        iphoneKnown: Boolean,
    ): Choice {
        if (carPlayServing) return Choice.LEAVE
        if (androidAutoLive) { handover = null; return Choice.ANDROID_AUTO }
        val pending = handover?.takeIf { clock() - handoverAt < HANDOVER_MS }
        handover = null
        val choice = when (pending) {
            // A second press while the other phone did not come: the stopped one again.
            Choice.CALL_ANDROID_PHONE -> if (iphoneOnModule) Choice.CARPLAY_ON_MODULE else if (iphoneKnown) Choice.CALL_IPHONE else Choice.ANDROID_AUTO
            Choice.CALL_IPHONE -> if (androidPhoneKnown) Choice.CALL_ANDROID_PHONE else Choice.ANDROID_AUTO
            else -> when {
                stoppedByUser && lastWasCarPlay == true && androidPhoneKnown -> Choice.CALL_ANDROID_PHONE
                iphoneOnModule -> Choice.CARPLAY_ON_MODULE
                stoppedByUser && lastWasCarPlay == false && iphoneKnown -> Choice.CALL_IPHONE
                else -> Choice.ANDROID_AUTO
            }
        }
        // A press that answers a pending handover settles it: the next press starts from scratch.
        if (pending == null && (choice == Choice.CALL_ANDROID_PHONE || choice == Choice.CALL_IPHONE)) {
            handover = choice
            handoverAt = clock()
        }
        return choice
    }

    /** A session is live: whatever the button asked for came, or the user chose otherwise. */
    @Synchronized
    fun sessionLive() { handover = null }

    /** 0.27: the call the handover asked for did not go out, or was given up: the next press starts from scratch. */
    @Synchronized
    fun cancel() { handover = null }

    /** 0.27: the call went out: the handover's time counts from now, not from the press. */
    @Synchronized
    fun sent() { if (handover != null) handoverAt = clock() }

    /** The handover waiting for its phone, for the log and tests. */
    @Synchronized
    fun pending(): Choice? = handover?.takeIf { clock() - handoverAt < HANDOVER_MS }

    companion object {
        /** Long enough for a phone to be called, connect and start its session (about 11 s in the car test). */
        const val HANDOVER_MS = 60_000L
    }
}

/** The stopped iPhone is kept out of CarPlay until [until] ([KswButtonPolicy.Choice.CALL_ANDROID_PHONE]). */
internal object StoppedIphone {
    fun keptOut(now: Long, until: Long): Boolean = now < until
}

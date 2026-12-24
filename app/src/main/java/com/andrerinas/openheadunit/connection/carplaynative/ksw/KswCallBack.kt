// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ExternalBtPolicy
import java.io.File

/**
 * When the unit's Bluetooth calls the last phone. By itself it does that only while the unit starts, and a phone that
 * comes back later often waits to be tapped. Only the last phone, so that a drop never hands the car to someone else's.
 *
 * Each call costs: a phone that is not there keeps the unit busy for five to eight seconds, in which another one hardly
 * gets in, and the command restarts the unit's Bluetooth when it comes while that is starting or connecting. So the calls
 * are few, never close together, and never made while a phone is on its way in. The command hangs up on every phone
 * first, so nothing is called while one is connected, except once for a phone that stays on Bluetooth without a session:
 * its CarPlay link can be refused as the unit starts. Not thread-safe.
 */
class CallBackPolicy {
    enum class Call { LAST, CONNECTED }

    private var idleSince: Long? = null
    private var onPhoneSince: Long? = null
    private var arrivingSince: Long? = null
    private var quietUntil = Long.MIN_VALUE
    private var lastCallAt: Long? = null
    private var lastManualCallAt: Long? = null
    private var lastManualCallAddress: String? = null
    private var lastManualCallResolved: Boolean = true
    private val lastManualCallByAddress = HashMap<String, Long>()
    private var tries = 0
    private var freed = false
    private var hadSession = false
    private var asked = false
    private var firstMs = SOON_MS
    /** The state before the last call that [due] gave, for [notMade]; and how often that was used since the drop. */
    private var before: Triple<Int, Long?, Boolean>? = null
    private var notMade = 0
    /**
     * 0.30 (I-2): calls to the last phone in a row that no phone's hands-free link answered. The unit's chip says
     * nothing else to this app (its "connect pending" is only in its own log); a phone connecting is the one sign that
     * a call worked. Each call starts by hanging up every phone, so into a unit whose Bluetooth hangs they only add load.
     */
    private var unanswered = 0

    /** 0.30: the calls stand still after [MAX_UNANSWERED] unanswered ones, until a phone connects or the user asks. */
    val holding: Boolean get() = unanswered >= MAX_UNANSWERED

    /** The call that [due] gave could not be sent: it may come again, at most [MAX_NOT_MADE] times after one drop. */
    fun notMade() {
        val (t, last, f) = before ?: return
        before = null
        // A call that did not go out was not left unanswered.
        if (unanswered > 0) unanswered--
        if (notMade >= MAX_NOT_MADE) return
        notMade++
        tries = t
        lastCallAt = last
        freed = f
    }

    /** A call was made for the WiFi button or Executive tap: later calls keep their distance from it (CR7-03 / F4). */
    fun called(now: Long, manual: Boolean = false, address: String? = null) {
        lastCallAt = now
        if (manual) {
            lastManualCallAt = now
            lastManualCallAddress = address
            lastManualCallResolved = false
            if (address != null) lastManualCallByAddress[address] = now
        }
    }

    /** F4: marks the most recent manual call as having produced a result (DT or HFP connected >= 2 s after the call). */
    fun noteManualCallResult(now: Long) {
        if (lastManualCallResolved) return
        val sentAt = lastManualCallAt ?: return
        if (now - sentAt >= OTHER_PHONE_RESULT_MIN_MS) {
            lastManualCallResolved = true
        }
    }

    internal fun manualCallSentAt(): Long? = lastManualCallAt
    internal fun isManualCallPendingResult(): Boolean = !lastManualCallResolved && lastManualCallAt != null

    /**
     * CR7-03 / F4: remaining delay (ms) before a subsequent manual call to [address] may go out.
     * - Same phone: 15 s ([MANUAL_GAP_MS]), including early DT redial.
     * - Different phone: wait until the earlier call has a result (>= 2 s), at most 6 s ([OTHER_PHONE_MAX_WAIT_MS]).
     */
    fun manualDialDelayMs(now: Long, address: String? = null): Long {
        if (address == null) {
            val last = lastManualCallAt ?: return 0L
            return (last + MANUAL_GAP_MS - now).coerceAtLeast(0L)
        }
        val sameLast = lastManualCallByAddress[address]
        val sameDelay = if (sameLast != null) (sameLast + MANUAL_GAP_MS - now).coerceAtLeast(0L) else 0L
        val otherDelay = if (lastManualCallAddress != null && lastManualCallAddress != address && !lastManualCallResolved) {
            val last = lastManualCallAt ?: 0L
            (last + OTHER_PHONE_MAX_WAIT_MS - now).coerceAtLeast(0L)
        } else 0L
        return maxOf(sameDelay, otherDelay)
    }

    /** The user asked for the phone: the calls begin anew, and the first one comes soon. */
    fun anew() {
        idleSince = null
        asked = true
        // One more call per ask, not a fresh row: opening the app again and again into a stuck unit stays bounded.
        unanswered = minOf(unanswered, MAX_UNANSWERED - 1)
    }

    /** The unit's Bluetooth restarted. It calls the last phone by itself then, and a call from here would crash it again. */
    fun restarted(now: Long) { quietUntil = now + QUIET_MS }

    /**
     * Remaining delay (ms) before an automatic Executive dial may go out under [START_MS],
     * [QUIET_MS], and [GAP_MS]; returns `0L` once all three guards allow dialing (CR1-04).
     */
    fun autoDialDelayMs(now: Long): Long {
        var earliest = START_MS
        if (quietUntil > earliest) earliest = quietUntil
        val last = lastCallAt
        if (last != null) {
            val afterGap = last + GAP_MS
            if (afterGap > earliest) earliest = afterGap
        }
        return (earliest - now).coerceAtLeast(0L)
    }

    /**
     * The call that is due now, or null. Ask about once a second.
     *
     * @param busy a session is live or starting; after it the calls begin anew
     * @param stopped the user ended it, so nobody is called until the next session or until they ask again
     * @param calling a phone call runs, which is never disturbed
     * @param onPhone a phone is connected to the unit's Bluetooth with its calls
     * @param arriving a phone opened its projection channel or joined the network, but has no session yet
     */
    fun due(now: Long, busy: Boolean, stopped: Boolean, calling: Boolean, onPhone: Boolean, arriving: Boolean = false): Call? {
        if (busy) {
            hadSession = true
            unanswered = 0
            asked = false
        }
        if (busy || stopped) {
            idleSince = null
            return null
        }
        val since = idleSince ?: begin(now)
        val comingIn = if (arriving) now - (arrivingSince ?: now.also { arrivingSince = it }) < ARRIVING_MS else false
        if (!arriving) arrivingSince = null
        if (calling) {
            onPhoneSince = null
            return null
        }
        val free = !comingIn && now >= quietUntil && lastCallAt.let { it == null || now - it >= GAP_MS }
        if (onPhone) {
            unanswered = 0
            val on = onPhoneSince ?: now.also { onPhoneSince = it }
            if (freed || now - on < STUCK_MS || !free) return null
            before = Triple(tries, lastCallAt, freed)
            freed = true
            lastCallAt = now
            return Call.CONNECTED
        }
        val on = onPhoneSince
        onPhoneSince = null
        if (on != null && now - on >= STUCK_MS) {
            // It was here for a while and left: that is a new drop. It is not freed a second time, or that would go round.
            idleSince = now
            tries = 0
            firstMs = AT_MS[0]
            return null
        }
        // START_MS guards device boot uptime (now = SystemClock.elapsedRealtime() < 40s),
        // not 40s from whenever the app process happened to start after boot.
        val from = maxOf(since, START_MS)
        if (tries >= AT_MS.size || now < from + at(tries) || !free || holding) return null
        unanswered++
        before = Triple(tries, lastCallAt, freed)
        // Calls that could not be made in time are left out, not made up for.
        while (tries < AT_MS.size && now >= from + at(tries)) tries++
        lastCallAt = now
        return Call.LAST
    }

    private fun begin(now: Long): Long {
        idleSince = now
        onPhoneSince = null
        arrivingSince = null
        tries = 0
        freed = false
        notMade = 0
        firstMs = if (asked || !hadSession) SOON_MS else AT_MS[0]
        asked = false
        return now
    }

    private fun at(call: Int) = if (call == 0) firstMs else AT_MS[call]

    companion object {
        const val TICK_MS = 1_000L
        /** The unit restarts its Bluetooth as it starts, and the command crashes it until that is done. */
        const val START_MS = 40_000L
        const val STUCK_MS = 40_000L
        /** The first call when the user asked for it, or after the unit started. A phone that is near is often faster. */
        const val SOON_MS = 5_000L
        /** After a drop. The first leaves time for a phone that comes by itself, and for the other one when they swap. */
        val AT_MS = longArrayOf(15_000, 40_000, 80_000, 180_000, 300_000)
        const val GAP_MS = 20_000L
        /** CR7-03 / F4: minimum spacing between two manual Bluetooth calls to the same phone (including the early DT redial). */
        const val MANUAL_GAP_MS = 15_000L
        /** F4: minimum elapsed time after a manual call before DT or HFP counts as its result (skips immediate hang-up DT). */
        const val OTHER_PHONE_RESULT_MIN_MS = 2_000L
        /** F4: maximum wait for a different phone's earlier manual call result before dialing. */
        const val OTHER_PHONE_MAX_WAIT_MS = 6_000L
        /** After a restart the unit's Bluetooth is up in 4 to 6 s and calls the last phone itself after 7 and 24 s. */
        const val QUIET_MS = 35_000L
        /** How long a phone may take from its first sign to a session before it counts as stuck. */
        const val ARRIVING_MS = 30_000L
        const val MAX_NOT_MADE = 2
        /** 0.30: unanswered calls to the last phone before they stand still (was 5 by the schedule alone). */
        const val MAX_UNANSWERED = 3
    }
}

/**
 * After the user stopped a session, whether a phone that connects now should get one. The one they stopped should not: it
 * stays on Bluetooth, or comes back by itself. Another one was brought in on purpose. Not thread-safe.
 */
class OtherPhonePolicy {
    private var known: Set<String>? = null
    private var seen: String? = null
    private var seenAt = 0L

    /**
     * True once for each phone that connects after the stop and stays. Ask about once a second.
     *
     * @param stopped the user ended the last session or the search, and nothing came since
     * @param may Android Auto could be started now
     * @param last the last phone with a session
     * @param address the phone on the unit's Bluetooth, or the last one there
     * @param onPhone a phone is connected to the unit's Bluetooth with its calls
     */
    fun due(now: Long, stopped: Boolean, may: Boolean, last: String?, address: () -> String?, onPhone: Boolean): Boolean {
        if (!stopped) {
            known = null
            seen = null
            tried.clear()
            refused = 0
            return false
        }
        val before = known ?: setOfNotNull(last, address()).also { known = it }
        val phone = if (may && onPhone) address()?.takeIf { it !in before } else null
        if (phone == null || phone != seen) {
            seen = phone
            seenAt = now
            return false
        }
        if (now - seenAt < STAY_MS) return false
        // Asked for, not yet done: if it is still here with no session a while later, it is asked for once more.
        val (at, count) = tried[phone] ?: (Long.MIN_VALUE to 0)
        if (count > 0 && (count >= MAX_TRIES || now - at < AGAIN_MS)) return false
        tried[phone] = now to count + 1
        return true
    }

    private val tried = HashMap<String, Pair<Long, Int>>()
    private var refused = 0

    /** The service did not take the start that [due] asked for: that try does not count, at most [MAX_TRIES] times. */
    fun notAccepted(now: Long) {
        val phone = seen ?: return
        val (at, count) = tried[phone] ?: return
        if (refused >= MAX_TRIES || count == 0) return
        refused++
        tried[phone] = at to count - 1
        // It has to stay a while again, so that a service that refuses is not asked each second.
        seenAt = now
    }

    companion object {
        /** An iPhone that is here for the first time says so within moments, and is CarPlay's. */
        const val STAY_MS = 4_000L
        const val AGAIN_MS = 30_000L
        const val MAX_TRIES = 2
    }
}

/**
 * Android Auto's side goes down with a stop and with the settings screen, and nothing brings it back when CarPlay or the
 * settings end without one. A phone that connects then finds nobody. Not thread-safe.
 */
class AndroidAutoDownPolicy {
    private var wasUp = false
    private var since: Long? = null
    private var sent = 0
    private var sentAt = 0L

    /**
     * True when Android Auto should be started again. If it is still down a minute later, that start did not take, and it
     * is asked for again, at most [MAX_TIMES] times in all until it was up.
     *
     * @param up its side runs; before the first time that is the app's own start
     * @param waiting no session is live or starting, and nobody stopped the last one
     */
    fun due(now: Long, up: Boolean, waiting: Boolean): Boolean {
        if (up) wasUp = true
        if (up || !waiting) {
            since = null
            sent = 0
            refused = 0
            return false
        }
        val from = since ?: now.also { since = it }
        if (!wasUp || now - from < WAIT_MS || sent >= MAX_TIMES || (sent > 0 && now - sentAt < AGAIN_MS)) return false
        sent++
        sentAt = now
        return true
    }

    private var refused = 0

    /** The service did not take the start that [due] asked for: it does not count, at most [MAX_TIMES] times; asked again after [WAIT_MS]. */
    fun notAccepted(now: Long) {
        if (sent == 0 || refused >= MAX_TIMES) return
        refused++
        sent--
        since = now
    }

    companion object {
        const val WAIT_MS = 5_000L
        const val AGAIN_MS = 60_000L
        const val MAX_TIMES = 3
    }
}

/** Whether the user ended what ran last, so that nobody is called and only another phone gets a session. */
object KswStop {
    /**
     * @param searchCancelled the search was ended with the X, and no CarPlay session came since
     * @param forOtherPhone Android Auto waits for another phone than the stopped one
     * @param askedFor the user asked for a session since, which no earlier stop outlives
     * @param lastWasCarPlay which of the two ran last, as only its own stop counts; null before the first
     * @param exited Android Auto was stopped here
     * @param endedByHand it was ended here with the network left up for the phone
     * @param phoneExited it was ended on the phone
     * @param carPlayStopped CarPlay was closed
     */
    fun byUser(
        searchCancelled: Boolean, forOtherPhone: Boolean, askedFor: Boolean, lastWasCarPlay: Boolean?,
        exited: Boolean, endedByHand: Boolean, phoneExited: Boolean, carPlayStopped: Boolean,
    ): Boolean {
        if (searchCancelled || forOtherPhone) return true
        if (askedFor) return false
        val androidAuto = exited || endedByHand || phoneExited
        return when (lastWasCarPlay) {
            true -> carPlayStopped
            false -> androidAuto
            null -> androidAuto || carPlayStopped
        }
    }
}

enum class KswSession { ANDROID_AUTO, CARPLAY }

/** The two phones that had a session last, the latest first, as twelve hexadecimal digits each. The second is never called. */
object RecentPhones {
    private val ADDRESS = Regex("[0-9A-F]{12}")

    fun parse(stored: String?): List<String> = stored.orEmpty().split(',').filter(ADDRESS::matches).take(2)

    fun format(phones: List<String>): String = phones.joinToString(",")

    /** [raw] as twelve digits, or null when it is no address. */
    fun address(raw: String?): String? =
        raw?.replace(":", "")?.uppercase()?.takeIf { ADDRESS.matches(it) && it != "000000000000" }

    fun used(phones: List<String>, address: String): List<String> = (listOf(address) + (phones - address)).take(2)

    /**
     * Whose session this is, or null when that is not known. The unit's status can still name the phone from before.
     *
     * @param status the phone the unit's status names
     * @param leased the phone the module gave this session's lease to: sure, when there is one
     * @param iphones the phones that were announced as iPhones
     */
    fun inSession(session: KswSession, status: String?, leased: String?, iphones: Set<String>): String? =
        when {
            leased != null -> leased
            // The unit's status may still name the phone before: it is no proof of whose CarPlay this is.
            session == KswSession.CARPLAY -> null
            // Android Auto without the module: the status, once it names an Android phone. Never a guess: unknown is asked again later.
            status != null && status !in iphones -> status
            else -> null
        }

    /** The iPhones kept: the new one, and of the others only those among the last phones once there are too many. */
    fun keptIphones(known: Set<String>, iphone: String, phones: List<String>): Set<String> =
        (known + iphone).let { all -> if (all.size <= MAX_IPHONES) all else known.filter { it in phones }.toSet() + iphone }

    const val MAX_IPHONES = 8

    /** Whom to call, or null. A [connected] phone that never was in a session is left alone. */
    fun target(call: CallBackPolicy.Call, phones: List<String>, connected: String?): String? = when (call) {
        CallBackPolicy.Call.LAST -> phones.firstOrNull()
        CallBackPolicy.Call.CONNECTED -> connected?.takeIf { it in phones }
    }
}

/**
 * Runs [CallBackPolicy] and [OtherPhonePolicy] on its own thread. The addresses stay in this app and are never logged.
 */
class KswCallBack(context: Context, private val host: Host) {
    /** Result of [callAddressWithResult], logged without the address and forwarded to the launcher (CR7-02). */
    enum class CallAddressResult {
        QUEUED,
        ALREADY_ON_MODULE,
        REFUSED,
        /** The unit's own Bluetooth is switched off; the request waits for it. */
        BLUETOOTH_OFF,
    }

    interface Host {
        /** A session is live or starting. */
        fun busy(): Boolean
        /**
         * Lock-free, side-effect-free busy snapshot evaluated inside [KswBluetoothLine]'s `serialLock`
         * pre-write boundary (R4-03 / Round 5). Must NOT acquire locks or mutate handover state.
         */
        fun isBusyReadOnly(): Boolean = busy()
        /** The session that is live, which makes its phone the last one. */
        fun live(): KswSession?
        /** Verified Bluetooth address for the live Android Auto session (e.g. WPP-over-TCP or GAL), if known. */
        fun sessionPhone(): String? = null
        /** The user ended the last session or the wireless connection, or nobody listens to the module. */
        fun stopped(): Boolean
        /** Only the first of these two reasons. */
        fun stoppedByUser(): Boolean
        /** A phone is on its way to a session. */
        fun arriving(): Boolean
        /** Android Auto could be started for a phone that just connected. */
        fun mayStartAndroidAuto(): Boolean
        /** A phone other than the one that was stopped connected; on this object's thread. */
        /** False when the service did not take the request. */
        fun onOtherPhone(): Boolean
        /** Android Auto's side runs and answers a phone. */
        fun androidAutoUp(): Boolean
        /** It should run and does not; on this object's thread. */
        /** False when the service did not take the request. */
        fun onAndroidAutoDown(): Boolean
    }

    private val resolver = context.applicationContext.contentResolver
    private val prefs = context.applicationContext.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE)
    private val policy = CallBackPolicy()
    private val other = OtherPhonePolicy()
    private val down = AndroidAutoDownPolicy()
    private var session: KswSession? = null
    private var sessionSince = 0L
    private var noted = false
    private var notedFromLease = false
    /** The phone the module had given the session's lease to when the session began. */
    private var leasedAtStart: String? = null
    private val gate = KswGate()
    private var socketMadeAt: Long? = null
    private var observedModuleRestartGen: Long = KswModule.controlRestartGeneration
    private var observedStatusRestartGen: Long = KswStatus.binderRestartGeneration
    @Volatile internal var socketMadeAtProviderForTest: (() -> Long)? = null
    @Volatile internal var wallClockMsForTest: (() -> Long)? = null
    @Volatile private var asked = false
    private var faultLogged = false
    private val wakeLock = Object()
    private var wakeSeq = 0L
    private fun wake() = synchronized(wakeLock) {
        wakeSeq++
        wakeLock.notifyAll()
    }
    private val iphoneAnnounceWake: () -> Unit = { wake() }
    @Volatile private var lastDisconnectEventGen: Long = 0L
    @Volatile private var lastDisconnectEventAtMs: Long = Long.MIN_VALUE
    private var manualResultObservedDisconnectGen: Long = 0L
    private val disconnectWake: () -> Unit = {
        lastDisconnectEventGen = KswModule.disconnectGeneration
        lastDisconnectEventAtMs = elapsedNow()
        wake()
    }
    @Volatile internal var elapsedClockMsForTest: (() -> Long)? = null
    private fun elapsedNow(): Long = elapsedClockMsForTest?.invoke() ?: SystemClock.elapsedRealtime()

    private data class AutoRestartRetry(
        val address: String,
        val iphone: Boolean,
        val retirement: KswCallRetirementToken,
        val onRestartRetryQueued: (() -> Unit)?,
        val done: (Boolean) -> Unit,
    )
    private val autoRestartLock = Any()
    private var pendingAutoRestartRetry: AutoRestartRetry? = null

    /** CR7-03 / F5: single owner for the bounded early second manual call after a >= 2 s `DT` (respecting 15 s gap). */
    private data class PendingDtRedial(
        val address: String,
        val iphone: Boolean,
        val retirement: KswCallRetirementToken,
        val sentAtMs: Long,
        var observedDisconnectGen: Long,
        var dtReady: Boolean = false,
        var deferredIdleLogged: Boolean = false,
        val onResult: ((CallAddressResult) -> Unit)?,
    )
    private val dtRedialLock = Any()
    private var pendingDtRedial: PendingDtRedial? = null

    private fun clearPendingAutoRestartRetry(onlyToken: KswCallRetirementToken? = null) {
        synchronized(autoRestartLock) {
            if (onlyToken == null || pendingAutoRestartRetry?.retirement === onlyToken) {
                pendingAutoRestartRetry = null
            }
        }
    }

    private fun clearPendingDtRedial(reason: String, onlyToken: KswCallRetirementToken? = null) {
        val dropped: PendingDtRedial? = synchronized(dtRedialLock) {
            val cur = pendingDtRedial
            if (cur != null && (onlyToken == null || cur.retirement === onlyToken)) {
                pendingDtRedial = null
                cur
            } else null
        }
        if (dropped != null) {
            val kind = if (dropped.iphone) "iPhone" else "Android phone"
            AppLog.i("CarPlayKsw: pending DT follow-up ($kind) dropped: $reason")
        }
    }

    private val thread = Thread({
        try {
            var backoffTick = false
            var seenWakeSeq = synchronized(wakeLock) { wakeSeq }
            while (!closed) {
                synchronized(wakeLock) {
                    val woke = wakeSeq != seenWakeSeq
                    if (!closed && !woke && (backoffTick || (!buttonCalls.isWaiting && !asked))) {
                        val waitMs = if (buttonCalls.isWaitingForPresence) PRESENCE_POLL_MS else CallBackPolicy.TICK_MS
                        wakeLock.wait(waitMs)
                    }
                    seenWakeSeq = wakeSeq
                }
                if (closed) break
                backoffTick = false
                if (!gate.isOpen) {
                    backoffTick = true
                    continue
                }
                try { backoffTick = look(SystemClock.elapsedRealtime()) } catch (e: RuntimeException) {
                    // A phone that is not called back is no reason to end the app and the session in it.
                    if (!faultLogged) AppLog.e("CarPlayKsw: calling the last phone failed: ${e.javaClass.simpleName} at ${e.stackTrace.firstOrNull()}")
                    faultLogged = true
                    backoffTick = true
                }
            }
        } catch (_: InterruptedException) {
            // Closed.
        }
    }, "carplay-ksw-call").apply { isDaemon = true }

    fun start() {
        KswStatus.ensureCallStatusPolling()
        KswBluetoothLine.registerCallingResolver(this, resolver)
        KswModule.addIphoneAnnouncementListener(iphoneAnnounceWake)
        KswModule.addDisconnectListener(disconnectWake)
        thread.start()
    }

    /** No call goes out after this, also from a look that is under way. */
    fun stop() {
        gate.close()
        closed = true
        clearPendingAutoRestartRetry()
        clearPendingDtRedial("callback stopped")
        KswModule.removeIphoneAnnouncementListener(iphoneAnnounceWake)
        KswModule.removeDisconnectListener(disconnectWake)
        KswBluetoothLine.unregisterCallingResolver(this)
        wake()
        thread.interrupt()
        // A button call still queued did not go out.
        buttonCalls.close()
    }

    @Volatile private var closed = false

    /** The user opened the app or pressed the WiFi button, so the last phone is called again although all calls were made. */
    fun askAgain() {
        asked = true
        wake()
    }

    private val buttonCalls = ButtonCalls()

    /** The last phone of that kind that had a session here, or null. Preserves usage recency for iPhones (RC5-25). */
    fun lastOf(iphone: Boolean): String? {
        val iphones = iphones()
        return phones().firstOrNull { (it in iphones) == iphone }
            ?: if (iphone) recentIphones().firstOrNull { it in iphones } ?: iphones.sorted().firstOrNull() else null
    }

    /**
     * 0.26: the WiFi button asked for the other kind of phone than the one the user stopped ([KswButtonPolicy]). The
     * unit's Bluetooth calls the last one of that kind once, on this object's thread, never during a call and never while
     * it starts. False when no such phone is known or this was stopped. 0.27: queued only; [done] is told once, on this
     * object's thread (or the caller's, for a request superseded or given up), whether the call went out.
     */
    fun callOther(iphone: Boolean, done: (Boolean) -> Unit): Boolean =
        callOther(iphone, retirement = null, done = done)

    fun callOther(iphone: Boolean, retirement: KswCallRetirementToken?, done: (Boolean) -> Unit): Boolean {
        if (retirement?.isRetired == true) return false
        val address = lastOf(iphone) ?: return false
        clearPendingAutoRestartRetry()
        clearPendingDtRedial("superseded by callOther")
        return buttonCalls.offer(ButtonCalls.Request(address, iphone, retirement = retirement, done = done))
            .also { if (it) wake() }
    }

    private fun isAlreadyActive(address: String, iphone: Boolean): Boolean = if (iphone) {
        RecentPhones.address(KswModule.activeIphoneAddress) == address
    } else {
        RecentPhones.address(KswModule.activeAndroidAddress) == address
    }

    /** CR7-02: remembers once this unit has re-announced a connected phone after `AT#IR`. */
    private fun isAtIrUnitConfirmed(): Boolean {
        if (prefs.getBoolean(AT_IR_CONFIRMED, false)) return true
        if (KswModule.atIrReannounceObserved) {
            prefs.edit().putBoolean(AT_IR_CONFIRMED, true).apply()
            return true
        }
        return false
    }

    /**
     * CR7-02 / O9: on a unit that has never re-announced a connected phone after `AT#IR`,
     * silence means "gone" ONLY when hands-free is confirmed disconnected (`DISCONNECTED`).
     * While HFP is connected or unreadable, do not risk dialing a really-connected phone.
     */
    private fun isUnconfirmedAtIrWhileHfpConnected(request: ButtonCalls.Request): Boolean =
        request.confirmIphonePresence &&
            !isAtIrUnitConfirmed() &&
            KswSettingsCallCache.readHfp(resolver) != KswSettingsCallCache.HfpRead.DISCONNECTED

    /** CR7-02 / CR8-08: uses fresh announcement confirmation; persists AT_IR_CONFIRMED ONLY when KswModule observed a genuine AT#IR reply. */
    private fun isConfirmedActive(request: ButtonCalls.Request): Boolean =
        if (request.confirmIphonePresence) {
            val confirmed = KswModule.hasNewIphoneAnnouncement(request.address, request.confirmBaselineSeq)
            if (confirmed) isAtIrUnitConfirmed()
            confirmed
        } else {
            isAlreadyActive(request.address, request.iphone)
        }

    /** CR4-03: for automatic requests, treat an active module link like an HFP link to wait on. */
    private fun automaticLink(request: ButtonCalls.Request): KswSettingsCallCache.HfpRead =
        if (isAlreadyActive(request.address, request.iphone)) KswSettingsCallCache.HfpRead.CONNECTED
        else KswSettingsCallCache.readHfp(resolver)

    /**
     * Executive launcher explicit driver switch on KSW: asks the unit's Bluetooth module to dial
     * the chosen [rawAddress] unless that exact phone is already active on the module.
     * Uses the same call-safe, non-busy [buttonCalls] queue as [callOther].
     *
     * R4-07: when [retirement] is supplied, retiring it blocks enqueue, queue take, dispatch,
     * and the serial arbiter's pre-write claim boundary even if an IO start job races cancellation.
     */
    fun callAddress(
        rawAddress: String,
        iphone: Boolean,
        retirement: KswCallRetirementToken? = null,
        automatic: Boolean = false,
        done: (Boolean) -> Unit = {},
    ): Boolean = callAddress(
        rawAddress = rawAddress,
        iphone = iphone,
        retirement = retirement,
        automatic = automatic,
        onRestartRetryQueued = null,
        done = done,
    )

    internal fun callAddress(
        rawAddress: String,
        iphone: Boolean,
        retirement: KswCallRetirementToken?,
        automatic: Boolean,
        onRestartRetryQueued: (() -> Unit)?,
        done: (Boolean) -> Unit,
    ): Boolean = callAddressWithResult(
        rawAddress = rawAddress,
        iphone = iphone,
        retirement = retirement,
        automatic = automatic,
        onRestartRetryQueued = onRestartRetryQueued,
        onResult = null,
        done = done,
    ) == CallAddressResult.QUEUED

    /**
     * CR7-02: returns an explicit [CallAddressResult], logs it without the address, and for a manual tap on
     * an iPhone believed connected waits up to [IPHONE_PRESENCE_WAIT_MS] for a NEW `AT#IR` announcement before calling.
     */
    internal fun callAddressWithResult(
        rawAddress: String,
        iphone: Boolean,
        retirement: KswCallRetirementToken? = null,
        automatic: Boolean = false,
        onRestartRetryQueued: (() -> Unit)? = null,
        initialDelayMs: Long = 0L,
        onResult: ((CallAddressResult) -> Unit)? = null,
        done: (Boolean) -> Unit = {},
    ): CallAddressResult {
        val kind = if (iphone) "iPhone" else "Android phone"
        if (retirement?.isRetired == true) {
            AppLog.i("CarPlayKsw: callAddress($kind): REFUSED (retired)")
            return CallAddressResult.REFUSED
        }
        val address = RecentPhones.address(rawAddress)
        if (address == null) {
            AppLog.i("CarPlayKsw: callAddress($kind): REFUSED (invalid address)")
            return CallAddressResult.REFUSED
        }
        var confirmIphonePresence = false
        var confirmBaselineSeq = 0L
        if (!automatic) {
            if (!iphone) {
                if (isAlreadyActive(address, iphone = false)) {
                    AppLog.i("CarPlayKsw: callAddress($kind): ALREADY_ON_MODULE")
                    return CallAddressResult.ALREADY_ON_MODULE
                }
            } else {
                val nowMs = elapsedNow()
                val recentProbe = KswModule.recentIphoneProbeFor(address, nowMs)
                if (recentProbe != null) {
                    if (KswModule.hasNewIphoneAnnouncement(address, recentProbe.first)) {
                        isAtIrUnitConfirmed()
                        AppLog.i("CarPlayKsw: callAddress($kind): ALREADY_ON_MODULE")
                        return CallAddressResult.ALREADY_ON_MODULE
                    }
                    confirmIphonePresence = true
                    confirmBaselineSeq = recentProbe.first
                } else if (isAlreadyActive(address, iphone = true)) {
                    confirmIphonePresence = true
                    confirmBaselineSeq = KswModule.iphoneAnnouncementGeneration
                    val hfpConnected = KswSettingsCallCache.readHfp(resolver) == KswSettingsCallCache.HfpRead.CONNECTED
                    KswModule.requestIphonePresenceProbe(hfpConnected = hfpConnected)
                }
            }
        }
        clearPendingAutoRestartRetry()
        clearPendingDtRedial("superseded by newer call request")
        val offered = buttonCalls.offer(
            ButtonCalls.Request(
                address = address,
                iphone = iphone,
                skipIfActive = !automatic,
                retirement = retirement,
                deferWhileStarting = retirement != null,
                automatic = automatic,
                allowRestartRetry = automatic && retirement != null,
                allowDtRedial = !automatic && retirement != null,
                onRestartRetryQueued = onRestartRetryQueued,
                confirmIphonePresence = confirmIphonePresence,
                confirmBaselineSeq = confirmBaselineSeq,
                initialDelayMs = initialDelayMs,
                onResult = onResult,
                done = done,
            )
        )
        if (!offered) {
            AppLog.i("CarPlayKsw: callAddress($kind): REFUSED (closed)")
            return CallAddressResult.REFUSED
        }
        AppLog.i(
            "CarPlayKsw: callAddress($kind): QUEUED" +
                if (confirmIphonePresence) " (verifying module presence)" else ""
        )
        // Deliver QUEUED synchronously BEFORE wake() so an async ALREADY_ON_MODULE callback can never be overwritten.
        onResult?.invoke(CallAddressResult.QUEUED)
        wake()
        return CallAddressResult.QUEUED
    }

    /** R4-07: atomically retires [token] and drops any matching queued request without disturbing newer requests. */
    fun retireCall(token: KswCallRetirementToken) {
        token.retire()
        clearPendingAutoRestartRetry(onlyToken = token)
        clearPendingDtRedial("attempt token retired", onlyToken = token)
        buttonCalls.retireToken(token)
        wake()
    }

    /** 0.27: the queued call for the WiFi button is given up (a session came, or another press). */
    fun cancelOther() {
        clearPendingAutoRestartRetry()
        clearPendingDtRedial("cancelled")
        buttonCalls.cancel()
        wake()
    }

    /** Returns true when a request was deferred (requeued) so the thread sleeps before polling again (CR2-01). */
    internal fun callForButton(now: Long): Boolean {
        val request = buttonCalls.take() ?: return false
        val kind = if (request.iphone) "iPhone" else "Android phone"
        var allowStuckLinkDial = false
        // CR1-04, CR1-08, CR2-01, CR2-02, CR7-02, CR7-03: check final vetoes (busy, retired, DT-arriving, confirmed active) first;
        // defer for manual iPhone AT#IR presence check (<= 1s), automatic START/QUIET/GAP/arriving/HFP-link guards, or BT startup.
        if (!host.busy() && !request.retired && !(request.isDtRedial && host.arriving()) &&
            !(request.skipIfActive && isConfirmedActive(request))
        ) {
            if (bluetoothOff()) {
                if (request.retirement != null) {
                    if (!request.toldBluetoothOff) {
                        request.toldBluetoothOff = true
                        AppLog.w("CarPlayKsw: the $kind is not called: this unit's own Bluetooth is switched off")
                        request.onResult?.invoke(CallAddressResult.BLUETOOTH_OFF)
                    }
                    if (buttonCalls.requeueIfCurrent(request)) return true
                }
                AppLog.w("CarPlayKsw: the $kind is given up: this unit's own Bluetooth is switched off")
                buttonCalls.answer(request, false)
                return false
            }
            if (request.toldBluetoothOff) {
                request.toldBluetoothOff = false
                request.onResult?.invoke(CallAddressResult.QUEUED)
            }
            if (justDisconnected(now) && buttonCalls.requeueIfCurrent(request)) return true
            if (request.initialDelayMs > 0L && idle()) {
                val earliest = request.notBeforeMs ?: (now + request.initialDelayMs).also { request.notBeforeMs = it }
                if (now < earliest) {
                    if (buttonCalls.requeueIfCurrent(request)) return true
                }
            }
            if (request.confirmIphonePresence) {
                val deadline = request.confirmDeadlineMs ?: (now + IPHONE_PRESENCE_WAIT_MS).also { request.confirmDeadlineMs = it }
                if (now < deadline && idle()) {
                    if (buttonCalls.requeueIfCurrent(request)) return true
                }
            }
            if (!isUnconfirmedAtIrWhileHfpConnected(request)) {
                if (!request.automatic && policy.manualDialDelayMs(now, request.address) > 0L && idle()) {
                    if (buttonCalls.requeueIfCurrent(request)) return true
                }
                if (request.automatic) {
                    if (policy.autoDialDelayMs(now) > 0L) {
                        if (request.linkedSinceMs != null && automaticLink(request) == KswSettingsCallCache.HfpRead.DISCONNECTED) {
                            request.linkedSinceMs = null
                        }
                        if (buttonCalls.requeueIfCurrent(request)) return true
                    }
                    if (host.arriving()) {
                        request.linkedSinceMs = null
                        if (buttonCalls.requeueIfCurrent(request)) return true
                    }
                    when (automaticLink(request)) {
                        KswSettingsCallCache.HfpRead.DISCONNECTED -> {
                            request.linkedSinceMs = null
                        }
                        KswSettingsCallCache.HfpRead.CONNECTED -> {
                            val since = request.linkedSinceMs ?: now.also { request.linkedSinceMs = it }
                            if (request.stuckFreed || now - since < CallBackPolicy.STUCK_MS) {
                                if (buttonCalls.requeueIfCurrent(request)) return true
                            }
                            allowStuckLinkDial = true
                        }
                        KswSettingsCallCache.HfpRead.NOT_FOUND,
                        KswSettingsCallCache.HfpRead.UNAVAILABLE -> {
                            request.linkedSinceMs = null
                            if (buttonCalls.requeueIfCurrent(request)) return true
                        }
                    }
                }
                if (KswBluetoothLine.startingCheck() && request.deferWhileStarting) {
                    if (buttonCalls.requeueIfCurrent(request)) return true
                }
            }
        }
        var requeued = false
        val sent = when {
            // A session that came meanwhile is never disturbed by the unit's Bluetooth calling a phone over it.
            host.busy() -> null.also { AppLog.i("CarPlayKsw: the last $kind is not called: a session is live") }
            // 0.28 / R4-07: given up since it was taken (another press, session, or retirement token);
            // re-evaluated atomically with claim() right before UART write inside KswBluetoothLine.
            request.retired -> null.also { AppLog.i("CarPlayKsw: the last $kind is not called: the request was given up") }
            request.isDtRedial && host.arriving() ->
                null.also { AppLog.i("CarPlayKsw: DT follow-up for $kind skipped: a phone is arriving") }
            request.skipIfActive && isConfirmedActive(request) ->
                null.also {
                    AppLog.i("CarPlayKsw: the target $kind is not called: already active on the module")
                    request.onResult?.invoke(CallAddressResult.ALREADY_ON_MODULE)
                }
            isUnconfirmedAtIrWhileHfpConnected(request) ->
                null.also {
                    KswModule.clearIphonePresenceProbe()
                    AppLog.i("CarPlayKsw: the target $kind is not called: unit has not confirmed AT#IR support while hands-free is connected")
                    request.onResult?.invoke(CallAddressResult.ALREADY_ON_MODULE)
                }
            KswBluetoothLine.startingCheck() -> null.also { AppLog.i("CarPlayKsw: the last $kind is not called: this unit's Bluetooth is starting") }
            else -> {
                var activeTargetVeto = false
                var unconfirmedAtIrVeto = false
                var startingVeto = false
                var autoDeferVeto = false
                var autoLinkedVeto = false
                var busyVeto = false
                val outcome = KswBluetoothLine.sendIf(
                    command = KswBluetoothLine.CALL_PHONE + request.address,
                    beforeWrite = {
                        if (closed || !gate.isOpen) return@sendIf false
                        if (request.retired) return@sendIf false
                        if (request.isDtRedial && host.arriving()) return@sendIf false
                        if (host.isBusyReadOnly()) {
                            busyVeto = true
                            return@sendIf false
                        }
                        if (request.skipIfActive && isConfirmedActive(request)) {
                            activeTargetVeto = true
                            return@sendIf false
                        }
                        if (isUnconfirmedAtIrWhileHfpConnected(request)) {
                            unconfirmedAtIrVeto = true
                            return@sendIf false
                        }
                        if (KswBluetoothLine.startingCheck() || justDisconnected(elapsedNow())) {
                            startingVeto = true
                            return@sendIf false
                        }
                        if (request.automatic) {
                            if (host.arriving()) {
                                autoDeferVeto = true
                                return@sendIf false
                            }
                            val hfpNow = automaticLink(request)
                            val hfpOk = hfpNow == KswSettingsCallCache.HfpRead.DISCONNECTED ||
                                (hfpNow == KswSettingsCallCache.HfpRead.CONNECTED && allowStuckLinkDial)
                            if (!hfpOk) {
                                autoDeferVeto = true
                                autoLinkedVeto = hfpNow == KswSettingsCallCache.HfpRead.CONNECTED
                                return@sendIf false
                            }
                        }
                        if (!idle()) {
                            if (request.automatic) autoDeferVeto = true
                            return@sendIf false
                        }
                        true
                    },
                    claim = { request.claim() },
                )
                if (outcome == SerialSendOutcome.VETOED && !request.retired &&
                    ((startingVeto && request.deferWhileStarting) || autoDeferVeto)
                ) {
                    if (autoLinkedVeto && request.linkedSinceMs == null) {
                        request.linkedSinceMs = now
                    }
                    requeued = buttonCalls.requeueIfCurrent(request)
                }
                val result: Boolean? = when (outcome) {
                    SerialSendOutcome.VETOED -> null
                    SerialSendOutcome.SENT -> true
                    SerialSendOutcome.FAILED_NONE_WRITTEN, SerialSendOutcome.FAILED_PARTIAL -> false
                }
                when {
                    requeued -> Unit
                    result == null && activeTargetVeto -> {
                        AppLog.i("CarPlayKsw: the target $kind is not called: already active on the module")
                        request.onResult?.invoke(CallAddressResult.ALREADY_ON_MODULE)
                    }
                    result == null && unconfirmedAtIrVeto -> {
                        AppLog.i("CarPlayKsw: the target $kind is not called: unit has not confirmed AT#IR support while hands-free is connected")
                        request.onResult?.invoke(CallAddressResult.ALREADY_ON_MODULE)
                    }
                    result == null && startingVeto ->
                        AppLog.i("CarPlayKsw: the last $kind is not called: this unit's Bluetooth is starting")
                    result == null && busyVeto ->
                        AppLog.i("CarPlayKsw: the last $kind is not called: a session is live")
                    else -> AppLog.i(
                        "CarPlayKsw: this unit's Bluetooth calls the last $kind for the WiFi button: ${when (result) {
                            null -> if (request.retired) "not sent (the request was given up)" else "not sent (a call is on or its status is unavailable, or a session/stop intervened)"
                            true -> "asked"
                            false -> "the line does not open"
                        }}"
                    )
                }
                result
            }
        }
        if (requeued) return true
        if (sent == true) {
            // Clear any in-flight AT#IR probe before the phone connects from AT#CC so its IS10 never false-confirms AT#IR.
            KswModule.clearIphoneProbe()
            policy.called(now, manual = !request.automatic, address = request.address)
            if (!request.automatic) {
                manualResultObservedDisconnectGen = KswModule.disconnectGeneration
            }
            if (request.automatic && allowStuckLinkDial) {
                request.stuckFreed = true
            }
            if (!request.iphone) KswModule.clearIphone()
            val tok = request.retirement
            if (request.allowRestartRetry && tok != null && !tok.isRetired) {
                synchronized(autoRestartLock) {
                    pendingAutoRestartRetry = AutoRestartRetry(
                        address = request.address,
                        iphone = request.iphone,
                        retirement = tok,
                        onRestartRetryQueued = request.onRestartRetryQueued,
                        done = request.done,
                    )
                }
            }
            if (request.allowDtRedial && tok != null && !tok.isRetired) {
                synchronized(dtRedialLock) {
                    pendingDtRedial = PendingDtRedial(
                        address = request.address,
                        iphone = request.iphone,
                        retirement = tok,
                        sentAtMs = now,
                        observedDisconnectGen = KswModule.disconnectGeneration,
                        onResult = request.onResult,
                    )
                }
            }
        }
        buttonCalls.answer(request, sent == true)
        return false
    }

    private fun look(now: Long): Boolean {
        if (!gate.isOpen) return false
        // First, as it also says whose stop counts.
        val isBusy = host.busy()
        val isArriving = host.arriving()
        if (isBusy || isArriving) {
            clearPendingAutoRestartRetry()
            clearPendingDtRedial(if (isBusy) "session busy" else "phone arriving")
        }
        noteIphone()
        noteSession(now)
        noteRestart(now)
        checkManualCallResult(now)
        checkPendingDtRedial(now)
        if (asked) {
            asked = false
            policy.anew()
        }
        if (buttonCalls.isWaiting) return callForButton(now)
        val onPhone = KswSettingsCallCache.readHfp(resolver) == KswSettingsCallCache.HfpRead.CONNECTED
        if (other.due(now, host.stoppedByUser(), host.mayStartAndroidAuto(), phones().firstOrNull(), { KswPhoneStatus.address()?.takeIf { it !in iphones() } }, onPhone)) {
            AppLog.i("CarPlayKsw: another phone connected after the stop, so Android Auto starts for it")
            if (gate.pass { host.onOtherPhone() } == false) other.notAccepted(now)
            return false
        }
        if (down.due(now, host.androidAutoUp(), !host.busy() && !host.stopped() && host.mayStartAndroidAuto())) {
            AppLog.i("CarPlayKsw: nobody stopped Android Auto and it is down, so it starts again")
            if (gate.pass { host.onAndroidAutoDown() } == false) down.notAccepted(now)
        }
        val callingNow = KswSettingsCallCache.readCalling(resolver) != KswSettingsCallCache.CallingRead.CLEAR ||
            KswStatus.vendorCallState(requireWhenAbsent = KswStatus.isVendorCallStatusRequired()) != KswStatus.VendorCallState.CLEAR
        val call = policy.due(now, host.busy(), host.stopped(), callingNow, onPhone, host.arriving()) ?: return false
        val address = RecentPhones.target(call, phones(), if (call == CallBackPolicy.Call.CONNECTED) KswPhoneStatus.address() else null)
        // Looked at again, as a phone may have arrived since. A call not made this way does not count.
        if (address == null || host.busy() || host.stopped() || (call != CallBackPolicy.Call.CONNECTED && KswSettingsCallCache.readHfp(resolver) == KswSettingsCallCache.HfpRead.CONNECTED)) {
            policy.notMade()
            return false
        }
        if (bluetoothOff() || justDisconnected(now)) {
            policy.notMade()
            return false
        }
        // R4-03: evaluate call-idle, stop, startup, and session checks inside KswBluetoothLine's pre-write boundary
        // AFTER acquiring serialLock and waiting the minimum gap (never holding KswGate across serialLock).
        val outcome = KswBluetoothLine.sendIf(
            command = KswBluetoothLine.CALL_PHONE + address,
            beforeWrite = {
                !closed && gate.isOpen && !host.isBusyReadOnly() && !host.stopped() &&
                    !KswBluetoothLine.startingCheck() && idle()
            },
        )
        if (outcome == SerialSendOutcome.VETOED) {
            policy.notMade()
            return false
        }
        val sent = outcome == SerialSendOutcome.SENT
        AppLog.i("CarPlayKsw: this unit's Bluetooth calls a phone ($call): ${if (sent) "asked" else "the line does not open"}")
        if (sent) {
            if (address !in iphones()) KswModule.clearIphone()
        } else {
            policy.notMade()
        }
        if (policy.holding) {
            AppLog.w("CarPlayKsw: ${CallBackPolicy.MAX_UNANSWERED} calls in a row brought no phone, so nobody is called again until " +
                "a phone connects, a session starts or the user asks (this unit's Bluetooth may be stuck)")
        }
        return false
    }

    /** Writes down whose session this is, a moment after it began: until then the unit's status can name the phone before. */
    private fun noteSession(now: Long) {
        val live = host.live()
        // A swap between two phones of one kind is a new session too: the lease went to another phone.
        val leasedNow = live?.let {
            RecentPhones.address(KswModule.sessionPhone(it == KswSession.CARPLAY))
                ?: if (it == KswSession.ANDROID_AUTO) RecentPhones.address(host.sessionPhone()) else null
        }
        if (KswDeferred.newSession(session, live, leasedAtStart, leasedNow)) {
            // A session too short to be noted is noted at its end, carrying its confirmed session kind (RC5-12).
            val ended = session
            if (ended != null && !noted) leasedAtStart?.let { note(it, ended) }
            session = live
            sessionSince = now
            noted = false
            notedFromLease = false
            leasedAtStart = leasedNow
        }
        if (live == null) return
        val leased = leasedAtStart ?: leasedNow
        if (leased != null && leasedAtStart == null) leasedAtStart = leased
        if (noted) {
            // Allow a verified late lease address to upgrade an earlier status-only note (RC5-13).
            if (!notedFromLease && leased != null) {
                notedFromLease = true
                note(leased, live)
            }
            return
        }
        if (now - sessionSince < NOTE_MS) return
        // Noted only once the phone is known for sure; until then it is asked again at each look.
        val phone = RecentPhones.inSession(live, KswPhoneStatus.address(), leased, iphones()) ?: return
        noted = true
        notedFromLease = leased != null
        note(phone, live)
    }

    private fun note(phone: String, live: KswSession? = null) {
        when (live) {
            KswSession.ANDROID_AUTO -> evictIphone(phone)
            KswSession.CARPLAY -> rememberIphone(phone)
            null -> Unit
        }
        val known = phones()
        val used = RecentPhones.used(known, phone)
        if (used != known) {
            prefs.edit().putString(PHONES, RecentPhones.format(used)).apply()
            AppLog.i("CarPlayKsw: this session's phone is now the last one (${live ?: "a short session"})")
        }
    }

    private fun noteIphone() {
        // Use atomic active-link snapshots so a stale historical address cannot pair with a live connection flag (RC5-14).
        val android = RecentPhones.address(KswModule.activeAndroidAddress)
        if (android != null) evictIphone(android)
        val iphone = RecentPhones.address(KswModule.activeIphoneAddress) ?: return
        if (iphone == android) return
        rememberIphone(iphone)
    }

    private fun rememberIphone(address: String) {
        val known = iphones()
        val updatedSet = if (address !in known) RecentPhones.keptIphones(known, address, phones()) else known
        val recent = recentIphones()
        val updatedRecent = (listOf(address) + (recent - address)).filter { it in updatedSet }.take(RecentPhones.MAX_IPHONES)
        if (updatedSet != known || updatedRecent != recent) {
            prefs.edit()
                .putStringSet(IPHONES, updatedSet)
                .putString(IPHONES_RECENT, updatedRecent.joinToString(","))
                .apply()
        }
    }

    private fun evictIphone(address: String) {
        val known = iphones()
        val recent = recentIphones()
        if (address in known || address in recent) {
            prefs.edit()
                .putStringSet(IPHONES, known - address)
                .putString(IPHONES_RECENT, (recent - address).joinToString(","))
                .apply()
            if (address in known) AppLog.i("CarPlayKsw: removed confirmed Android phone from remembered iPhones")
        }
    }

    private fun recentIphones(): List<String> =
        prefs.getString(IPHONES_RECENT, null).orEmpty().split(',').mapNotNull(RecentPhones::address)

    /** The unit's Bluetooth makes its socket anew each time it starts. */
    private fun noteRestart(now: Long) {
        val madeAt = socketMadeAtProviderForTest?.invoke()
            ?: File(ExternalBtPolicy.ZJ_SOCKET_PATHS.first()).lastModified()
        val before = socketMadeAt
        socketMadeAt = madeAt
        val moduleGen = KswModule.controlRestartGeneration
        val statusGen = KswStatus.binderRestartGeneration
        val generationChanged = before != null &&
            (moduleGen != observedModuleRestartGen || statusGen != observedStatusRestartGen)
        observedModuleRestartGen = moduleGen
        observedStatusRestartGen = statusGen
        if (before == null) {
            if (madeAt == 0L) {
                AppLog.w("CarPlayKsw: restarts of this unit's Bluetooth cannot be seen")
                return
            }
            val wallNow = wallClockMsForTest?.invoke() ?: System.currentTimeMillis()
            val ageMs = wallNow - madeAt
            if (ageMs in 0 until CallBackPolicy.QUIET_MS) {
                // Warm launch immediately after a vendor BT restart: preserve the remaining quiet window.
                policy.restarted(now - ageMs)
                AppLog.i("CarPlayKsw: this unit's Bluetooth restarted ${ageMs}ms ago; holding callback for remaining quiet window")
            } else if (ageMs < 0L) {
                // Wall clock jumped backwards relative to socket mtime; stay conservative for one quiet window.
                policy.restarted(now)
                AppLog.i("CarPlayKsw: Bluetooth socket timestamp is ahead of wall clock; holding callback for quiet window")
            }
            return
        }
        val socketChanged = madeAt != before && madeAt > 0L
        if (!socketChanged && !generationChanged) return
        policy.restarted(now)
        AppLog.i("CarPlayKsw: this unit's Bluetooth restarted, so nobody is called for a while")
        // CR2-05: if an automatic Executive dial was just sent before this vendor BT restart and no
        // phone has arrived yet, queue at most ONE follow-up automatic dial bounded by its token.
        val retry = synchronized(autoRestartLock) {
            pendingAutoRestartRetry.also { pendingAutoRestartRetry = null }
        }
        if (retry != null &&
            !retry.retirement.isRetired &&
            !host.busy() &&
            !host.arriving() &&
            !buttonCalls.isWaiting
        ) {
            val queued = buttonCalls.offer(
                ButtonCalls.Request(
                    address = retry.address,
                    iphone = retry.iphone,
                    skipIfActive = false,
                    retirement = retry.retirement,
                    deferWhileStarting = true,
                    automatic = true,
                    allowRestartRetry = false,
                    done = retry.done,
                )
            )
            if (queued) {
                retry.onRestartRetryQueued?.invoke()
                wake()
            }
        }
    }

    /**
     * F4: observes whether the most recent manual call has produced a result (a `DT` or HFP connected seen at
     * least [CallBackPolicy.OTHER_PHONE_RESULT_MIN_MS] after the call, skipping the immediate hang-up `DT`).
     */
    private fun checkManualCallResult(now: Long) {
        if (!policy.isManualCallPendingResult()) return
        val sentAt = policy.manualCallSentAt() ?: return
        val curGen = KswModule.disconnectGeneration
        if (curGen != manualResultObservedDisconnectGen) {
            manualResultObservedDisconnectGen = curGen
            val eventTime = if (lastDisconnectEventGen == curGen) lastDisconnectEventAtMs else now
            if (eventTime - sentAt >= CallBackPolicy.OTHER_PHONE_RESULT_MIN_MS) {
                policy.noteManualCallResult(eventTime)
                return
            }
        }
        if (now - sentAt >= CallBackPolicy.OTHER_PHONE_RESULT_MIN_MS &&
            KswSettingsCallCache.readHfp(resolver) == KswSettingsCallCache.HfpRead.CONNECTED
        ) {
            policy.noteManualCallResult(now)
        }
    }

    /**
     * CR7-03 / F5: single call owner's early second manual call after a module `DT` >= 2 s after the first call.
     * Fires at most once per attempt, only while not arriving, not announced, token live, and call state idle,
     * and still respects [CallBackPolicy.MANUAL_GAP_MS] (15 s).
     * Logs a reason whenever a pending redial is dropped; keeps it pending when the only blocker is `!idle()`.
     */
    private fun checkPendingDtRedial(now: Long) {
        val curGen = KswModule.disconnectGeneration
        var droppedReason: String? = null
        var droppedKind: String? = null
        val candidate: PendingDtRedial? = synchronized(dtRedialLock) {
            val pending = pendingDtRedial ?: return
            if (pending.retirement.isRetired) {
                pendingDtRedial = null
                droppedReason = "attempt token retired"
                droppedKind = if (pending.iphone) "iPhone" else "Android phone"
                return@synchronized null
            }
            if (!pending.dtReady) {
                if (curGen == pending.observedDisconnectGen) return@synchronized null
                pending.observedDisconnectGen = curGen
                val eventTime = if (lastDisconnectEventGen == curGen) lastDisconnectEventAtMs else now
                if (eventTime - pending.sentAtMs < DT_MIN_PAGE_TIMEOUT_MS) return@synchronized null
                if (eventTime - pending.sentAtMs >= UNIT_TIMEOUT_MIN_MS) {
                    pendingDtRedial = null
                    droppedReason = "the unit's Bluetooth timed out and restarts"
                    droppedKind = if (pending.iphone) "iPhone" else "Android phone"
                    return@synchronized null
                }
                pending.dtReady = true
            }
            pending
        }
        if (droppedReason != null) {
            AppLog.i("CarPlayKsw: pending DT follow-up ($droppedKind) dropped: $droppedReason")
            return
        }
        if (candidate == null) return
        val kind = if (candidate.iphone) "iPhone" else "Android phone"
        val dropBecause: String? = when {
            candidate.retirement.isRetired -> "attempt token retired"
            host.busy() -> "session busy"
            host.arriving() -> "phone arriving"
            isAlreadyActive(candidate.address, candidate.iphone) -> "target already active on module"
            buttonCalls.isWaiting -> "another call already queued"
            else -> null
        }
        if (dropBecause != null) {
            clearPendingDtRedial(dropBecause, onlyToken = candidate.retirement)
            return
        }
        if (!idle()) {
            if (!candidate.deferredIdleLogged) {
                candidate.deferredIdleLogged = true
                AppLog.i("CarPlayKsw: pending DT follow-up ($kind) waiting: call status not idle or unavailable")
            }
            return
        }
        val toQueue: PendingDtRedial? = synchronized(dtRedialLock) {
            val cur = pendingDtRedial
            if (cur !== candidate) return@synchronized null
            pendingDtRedial = null
            if (cur.retirement.isRetired) {
                droppedReason = "attempt token retired"
                droppedKind = kind
                return@synchronized null
            }
            cur
        }
        if (droppedReason != null) {
            AppLog.i("CarPlayKsw: pending DT follow-up ($droppedKind) dropped: $droppedReason")
            return
        }
        if (toQueue == null) return
        val queued = buttonCalls.offer(
            ButtonCalls.Request(
                address = toQueue.address,
                iphone = toQueue.iphone,
                skipIfActive = true,
                retirement = toQueue.retirement,
                deferWhileStarting = true,
                automatic = false,
                allowRestartRetry = false,
                allowDtRedial = false,
                isDtRedial = true,
                onResult = toQueue.onResult,
                done = {},
            )
        )
        if (queued) {
            AppLog.i("CarPlayKsw: module DT >= ${DT_MIN_PAGE_TIMEOUT_MS}ms after manual call ($kind); queued single follow-up (min gap ${CallBackPolicy.MANUAL_GAP_MS}ms)")
            wake()
        } else {
            AppLog.i("CarPlayKsw: pending DT follow-up ($kind) dropped: queue refused")
        }
    }

    internal fun lookForTest(now: Long): Boolean = look(now)

    /** What [start] registers, without its thread. [stop] takes it away again. */
    internal fun listenForDisconnectsForTest() = KswModule.addDisconnectListener(disconnectWake)

    /** Only an explicit 0 counts: a unit without this setting, or one that cannot be read, is called as before. */
    private fun bluetoothOff(): Boolean =
        runCatching { Settings.System.getInt(resolver, BT_SWITCH) }.getOrNull() == 0

    /** The unit's Bluetooth may be going down right after a DT; [KswBluetoothLine.startingCheck] takes over once it is back. */
    private fun justDisconnected(now: Long): Boolean {
        val at = lastDisconnectEventAtMs
        return at != Long.MIN_VALUE && now - at in 0 until AFTER_DT_HOLD_MS
    }

    private fun phones() = RecentPhones.parse(prefs.getString(PHONES, null))

    /** At most [RecentPhones.MAX_IPHONES], also when an older version stored more: the recent phones' first. */
    private fun iphones(): Set<String> {
        val all = prefs.getStringSet(IPHONES, null).orEmpty()
        if (all.size <= RecentPhones.MAX_IPHONES) return all.toSet()
        val recent = phones()
        return (recent.filter { it in all } + all.sorted()).distinct().take(RecentPhones.MAX_IPHONES).toSet()
            .also { prefs.edit().putStringSet(IPHONES, it).apply() }
    }

    private fun flag(name: String) = runCatching { Settings.System.getInt(resolver, name, 0) }.getOrDefault(0) != 0

    /**
     * 0.27 / R4-03: right before the unit's Bluetooth is told to call a phone (which hangs up on every phone first):
     * both the unit's `isCalling` setting AND the lock-free vendor `callStatus` tri-state snapshot must say "no call".
     * Unavailable/stale/absent (on KSW) is not "no call", so nothing is sent then.
     * Safe to call under `serialLock` (no blocking Settings provider or Binder IPC on the caller thread).
     */
    private fun idle(): Boolean {
        val settingsClear = KswSettingsCallCache.readCalling(resolver) == KswSettingsCallCache.CallingRead.CLEAR
        return settingsClear &&
            KswStatus.vendorCallState(requireWhenAbsent = KswStatus.isVendorCallStatusRequired()) == KswStatus.VendorCallState.CLEAR
    }

    internal companion object {
        const val PHONES = "phones"
        const val IPHONES = "iphones"
        const val IPHONES_RECENT = "iphones_recent"
        const val AT_IR_CONFIRMED = "at_ir_confirmed"
        const val NOTE_MS = 3_000L
        /** CR7-02: maximum wait for a NEW AT#IR announcement on a manual tap of a believed-connected iPhone. */
        const val IPHONE_PRESENCE_WAIT_MS = 1_000L
        /** CR7-03: minimum delay after the first manual call before a module `DT` counts as a page timeout. */
        const val DT_MIN_PAGE_TIMEOUT_MS = 2_000L
        /** A DT this long after a call is the unit's own 20 s timeout, after which its Bluetooth restarts. */
        const val UNIT_TIMEOUT_MIN_MS = 15_000L
        const val AFTER_DT_HOLD_MS = 1_000L
        /** The unit's own Bluetooth switch (Settings.System), only read. */
        const val BT_SWITCH = "btSwitch"
        private const val PRESENCE_POLL_MS = 100L
        /** Kept by the unit's own Bluetooth app: 1 while a phone is connected with its calls. */
        const val ON_PHONE = "ksw_bluetooth"
    }
}

/** The phone on the unit's Bluetooth, from the unit's own status service ([KswStatus]). */
private object KswPhoneStatus {
    /** The phone on the unit's Bluetooth, or the last one when none is connected. */
    fun address(): String? = RecentPhones.address(KswStatus.string("connectedAddr"))
}

/** The rules of [KswCallBack] and of the service's deferred work about which session or helper a step belongs to. */
internal object KswDeferred {
    /** A deferred step runs only while the service lives and the helper that asked is still the one in place. */
    fun stillAsked(destroying: Boolean, from: Any?, now: Any?): Boolean = !destroying && from != null && from === now

    /** Another kind of session, or one of the same kind whose lease went to another phone, is a new session. */
    fun <K> newSession(was: K?, live: K?, leasedAtStart: String?, leasedNow: String?): Boolean =
        live != was || (live != null && leasedAtStart != null && leasedNow != null && leasedNow != leasedAtStart)
}

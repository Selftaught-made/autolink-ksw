// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCarPlay
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.connection.wifi.MacAddressPolicy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppPeerIdentity
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppPeerIdentityStore
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single authoritative runtime coordinator for the Executive multi-driver launcher.
 *
 * Concurrency & safety invariants (R7, R10, R11, R12, R13):
 * - **Lock-order safe (R11):** [coordinatorLock] ONLY protects pure in-memory policy transitions and
 *   local persistence. Every [TransportBridge] invocation runs STRICTLY OUTSIDE [coordinatorLock],
 *   preventing AB-BA deadlock with `SessionSlot.lock` or `CommManager.transportLifecycleLock`.
 * - **Durable lifecycle epoch (R10 / C4):** Seeds `wakeGeneration` from persisted `holdState` on
 *   same-boot recreation so same-trip process restarts retain manual hold and finite budgets.
 * - **Tri-state call guard (R11):** On KSW units, missing `KswCallCover.CALLING` returns `null`
 *   (unavailable -> conservative block on automatic disruptive actions).
 * - **Durable commit rollback (R13):** If synchronous `store.save(...)` fails, rolls back in-memory
 *   policy config without deleting unreferenced avatars.
 */
class ExecutiveLauncherController internal constructor(
    private val context: Context,
    private val settings: Settings,
    internal val store: ExecutiveProfileStore,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val bootCountProvider: () -> Int = { readBootCount(context) },
    private val activeCallProvider: (() -> Boolean?)? = null,
    private val bluetoothReadyProvider: () -> Pair<String?, String?> = {
        com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule.activeAndroidAddress to
            com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule.activeIphoneAddress
    },
) {
    data class LiveProjectionSnapshot(
        val protocol: ProjectionProtocol,
        val verifiedAddress: String?,
        val transportToken: String?,
        val profileId: String? = null,
    )

    interface TransportBridge {
        fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long)
        fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long)
        fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason)
        fun disconnectCarPlay(operationId: Long, reason: DisconnectReason)
        fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol)
        /** CR7-06: retires only the Bluetooth call token when entering silent wait, keeping listener/network up. */
        fun retireAttemptCall(attemptId: Long, protocol: ProjectionProtocol, targetAddress: String?) {}
        /** CR7-09: brings an already-live projection screen back to the front without dialing or restarting. */
        fun raiseLiveProjection(protocol: ProjectionProtocol) {}
        fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol)
        fun currentLiveProjection(): Pair<ProjectionProtocol, String?>? = null
        // N6 / N11: owner-scoped overloads with full backward compatibility for existing test fakes.
        fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason, transportToken: String?) =
            disconnectAndroidAuto(operationId, reason)
        fun disconnectCarPlay(operationId: Long, reason: DisconnectReason, transportToken: String?) =
            disconnectCarPlay(operationId, reason)
        fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol, targetAddress: String?) =
            cancelPendingBringUp(operationId, protocol)
        fun currentLiveProjectionSnapshot(): LiveProjectionSnapshot? =
            currentLiveProjection()?.let { LiveProjectionSnapshot(it.first, it.second, null, null) }
    }

    constructor(context: Context, settings: Settings) : this(
        context = context.applicationContext,
        settings = settings,
        store = ExecutiveProfileStore(context.applicationContext),
    )

    private val coordinatorLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isKswUnit: Boolean by lazy { isKswDevice(context) }
    private var attemptWatchdog: Runnable? = null
    private var attemptCapDeadlineMs: Long = 0L
    private var reservationWatchdog: Runnable? = null
    private var recoveryTimer: Runnable? = null
    private var stabilityResetTimer: Runnable? = null
    private var bluetoothReadyPoll: Runnable? = null
    private var lastSyncedAndroidBt: String? = null
    private var lastSyncedIphoneBt: String? = null
    private var lastAutoStartLogReason: String? = null
    private var persistGeneration: Long = 0L
    @Volatile
    private var latestPersistTicket: ExecutiveProfileStore.PersistTicket? = null
    /** N10: lock-free FIFO queue + drainer serializing TransportBridge dispatch strictly OUTSIDE [coordinatorLock]. */
    private val pendingTransportQueue = ConcurrentLinkedQueue<ExecutiveLauncherPolicy.Effect>()
    private val drainingTransportQueue = AtomicBoolean(false)

    private fun currentCallActive(): Boolean? =
        if (activeCallProvider != null) activeCallProvider.invoke() else readUnitCallActive(context, isKswUnit)

    @Volatile
    private var bridge: TransportBridge? = null
    private val retiringServiceBridges = mutableSetOf<TransportBridge>()
    private var bridgeReady = false

    private val initialLoadedConfig = store.load()
    private val initialBootCount = bootCountProvider()
    // R10 / C4: restore persisted wakeGeneration on same-boot process recreation so manual hold is never lost!
    private val wakeGeneration = AtomicLong(
        if (initialBootCount == initialLoadedConfig.holdState.holdBootCount) {
            initialLoadedConfig.holdState.holdWakeGeneration
        } else {
            0L
        }
    )

    internal val policy: ExecutiveLauncherPolicy = ExecutiveLauncherPolicy(
        initialConfig = initialLoadedConfig,
        initialEpoch = LifecycleEpoch(bootCount = initialBootCount, wakeGeneration = wakeGeneration.get()),
        featureEnabledProvider = { settings.executiveLauncherEnabled },
    )

    data class EnrollmentCandidate(
        val attemptId: Long,
        val profileId: String,
        val driverName: String,
        val address: String,
        val wppDeviceId: String?,
        val carPlayPairingId: String?,
        internal val unverifiedWppIdentity: WppPeerIdentity? = null,
        internal val wppIdentityStore: WppPeerIdentityStore? = null,
    )

    private val _enrollmentCandidate = MutableStateFlow<EnrollmentCandidate?>(null)
    val enrollmentCandidate = _enrollmentCandidate.asStateFlow()

    /**
     * Presents a newly authenticated identity for explicit manual assignment. The requesting
     * transport must decline this admission and can retry only after the user confirms the phone.
     */
    internal fun requestEnrollmentConfirmation(
        protocol: ProjectionProtocol,
        address: String?,
        wppDeviceId: String? = null,
        carPlayPairingId: String? = null,
        unverifiedWppIdentity: WppPeerIdentity? = null,
        wppIdentityStore: WppPeerIdentityStore? = null,
    ) = synchronized(coordinatorLock) {
        val mac = MacAddressPolicy.parse(address, allowBare = true) ?: return@synchronized
        val attempt = policy.currentAttempt() ?: return@synchronized
        if (!isEnabled || attempt.trigger != AttemptTrigger.MANUAL || attempt.protocol != protocol ||
            policy.currentReservation() != null || policy.currentRetiring() != null
        ) return@synchronized
        val profile = store.load().profiles.firstOrNull { it.id == attempt.profileId } ?: return@synchronized
        if (unverifiedWppIdentity != null && (protocol != ProjectionProtocol.ANDROID_AUTO ||
                profile.enrollmentState != EnrollmentState.PENDING_PAIRING ||
                unverifiedWppIdentity.bluetoothAddress != mac ||
                unverifiedWppIdentity.deviceId.isNullOrBlank() || wppIdentityStore == null)) return@synchronized
        if (profile.enrollmentState == EnrollmentState.REBIND_REQUIRED ||
            (profile.bluetoothAddress != null && profile.bluetoothAddress != mac) ||
            (protocol == ProjectionProtocol.CARPLAY && carPlayPairingId.isNullOrBlank())
        ) return@synchronized
        if (store.load().profiles.any {
                it.id != profile.id && it.protocol == protocol &&
                    (it.bluetoothAddress == mac || (wppDeviceId != null && it.wppDeviceId == wppDeviceId) ||
                        (carPlayPairingId != null && it.carPlayPairingId == carPlayPairingId))
            }
        ) return@synchronized
        if (_enrollmentCandidate.value?.attemptId == attempt.attemptId) return@synchronized
        _enrollmentCandidate.value = EnrollmentCandidate(
            attempt.attemptId, profile.id, profile.driverName, mac, wppDeviceId, carPlayPairingId,
            unverifiedWppIdentity, wppIdentityStore,
        )
        // Give the driver time to find the Bluetooth address on their phone.
        armAttemptWatchdogLocked(attempt.attemptId, profile.driverName, timeoutMs = 120_000L)
    }

    /** Confirmation associates a verified controller with a tile; usable projection still earns enrollment/Last. */
    fun confirmEnrollment(candidate: EnrollmentCandidate, independentlyReadAddress: String? = null): Result<Unit> {
        val result = synchronized(coordinatorLock) {
            runCatching {
                check(_enrollmentCandidate.value == candidate && isEnabled &&
                    policy.currentAttempt()?.attemptId == candidate.attemptId &&
                    currentCallActive() == false && policy.currentReservation() == null
                ) { "This connection attempt has expired. Tap the driver again." }
                val existing = store.load().profiles.firstOrNull { it.id == candidate.profileId }
                    ?: error("Driver was removed")
                val unverifiedIdentity = candidate.unverifiedWppIdentity
                if (unverifiedIdentity != null) {
                    check(MacAddressPolicy.parse(independentlyReadAddress, allowBare = true) == candidate.address) {
                        "Enter the Bluetooth address shown on your phone."
                    }
                    check(candidate.wppIdentityStore?.recordVerified(unverifiedIdentity, candidate.address) == true) {
                        "The phone identity conflicts with an existing binding."
                    }
                }
                val checkpoint = policy.captureCheckpoint()
                val myGen = ++persistGeneration
                val ticket = store.enqueueUpsertProfile(
                    existing.copy(
                        bluetoothAddress = candidate.address,
                        wppDeviceId = candidate.wppDeviceId ?: existing.wppDeviceId,
                        carPlayPairingId = candidate.carPlayPairingId ?: existing.carPlayPairingId,
                        enrollmentState = EnrollmentState.PENDING_PAIRING,
                    ),
                ) { res ->
                    onAsyncPersistResult(myGen, checkpoint, keepStateOnPersistError = false, result = res)
                }
                latestPersistTicket = ticket
                publishSnapshotLocked(policy.onConfigLoaded(ticket.normalizedConfig).snapshot)
                _enrollmentCandidate.value = null
            }
        }
        if (result.isSuccess) onUserCancel()
        return result
    }

    fun dismissEnrollment(candidate: EnrollmentCandidate) {
        val matched = synchronized(coordinatorLock) {
            if (_enrollmentCandidate.value != candidate) false
            else { _enrollmentCandidate.value = null; true }
        }
        if (matched) onUserCancel()
    }

    private val _snapshot = MutableStateFlow(policy.snapshot())
    val snapshot: StateFlow<LauncherSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var suppressBackgroundAutoCallbackCached: Boolean =
        policy.shouldSuppressBackgroundAutoCallbackIgnoringFeatureFlag()

    private fun refreshBackgroundSuppressFlagLocked() {
        suppressBackgroundAutoCallbackCached =
            retiringServiceBridges.isNotEmpty() || policy.shouldSuppressBackgroundAutoCallbackIgnoringFeatureFlag()
    }

    private fun publishSnapshotLocked(snapshot: LauncherSnapshot) {
        _snapshot.value = snapshot
        refreshBackgroundSuppressFlagLocked()
    }

    val isEnabled: Boolean
        get() = settings.executiveLauncherEnabled

    fun attachBridge(transportBridge: TransportBridge) {
        synchronized(coordinatorLock) {
            bridge = transportBridge
            bridgeReady = false
            publishSnapshotLocked(policy.snapshot())
        }
    }

    internal fun beginServiceRetirement(transportBridge: TransportBridge) {
        synchronized(coordinatorLock) {
            retiringServiceBridges.add(transportBridge)
            if (bridge === transportBridge) {
                bridge = null
                bridgeReady = false
            }
            cancelAttemptWatchdogLocked()
            cancelReservationWatchdogLocked()
            cancelRecoveryTimerLocked()
            cancelStabilityResetTimerLocked()
            stopBluetoothReadyPollLocked()
            _enrollmentCandidate.value = null
            refreshBackgroundSuppressFlagLocked()
        }
    }

    internal fun completeServiceRetirement(transportBridge: TransportBridge) {
        val effects = synchronized(coordinatorLock) {
            if (!retiringServiceBridges.remove(transportBridge) || retiringServiceBridges.isNotEmpty()) return
            publishSnapshotLocked(policy.onServiceRetired().snapshot)
            if (isEnabled && bridgeReady && bridge != null) {
                runPolicyTransactionLocked { policy.evaluateAutoStart(clockMs(), currentCallActive()) }
            } else emptyList()
        }
        dispatchTransportEffects(effects)
    }

    /** Safe runtime feature toggle transition reconciling live legacy projections (R12 / N11 / D5). */
    fun onFeatureEnabledChanged(enabled: Boolean) {
        val live = if (enabled) bridge?.currentLiveProjectionSnapshot() else null
        val effects = synchronized(coordinatorLock) {
            if (!enabled) {
                cancelAttemptWatchdogLocked()
                cancelReservationWatchdogLocked()
                cancelRecoveryTimerLocked()
                cancelStabilityResetTimerLocked()
                stopBluetoothReadyPollLocked()
            } else {
                syncBluetoothReadyLocked()
                if (bridgeReady && retiringServiceBridges.isEmpty()) startBluetoothReadyPollLocked()
            }
            runPolicyTransactionLocked {
                policy.onFeatureEnabledChanged(
                    enabled = enabled,
                    nowMs = clockMs(),
                    existingLiveProtocol = live?.protocol,
                    existingLiveAddress = live?.verifiedAddress,
                    existingLiveTransportToken = live?.transportToken,
                    existingLiveProfileId = live?.profileId,
                )
            }
        }
        dispatchTransportEffects(effects)
    }

    /** N11: resolves the active adopted legacy sessionToken matching a real transportToken (for terminal cleanup). */
    fun sessionTokenForTransport(transportToken: String): Long? = synchronized(coordinatorLock) {
        policy.currentSession()?.takeIf { it.transportToken == transportToken }?.sessionToken
            ?: policy.currentRetiring()?.takeIf { it.transportToken == transportToken }?.sessionToken
    }

    /** N10: returns true only while [attemptId] is still the live active Executive attempt. */
    fun isAttemptActive(attemptId: Long): Boolean = synchronized(coordinatorLock) {
        isEnabled && retiringServiceBridges.isEmpty() && policy.currentAttempt()?.attemptId == attemptId
    }

    /**
     * Keeps the exact reservation valid through CommManager's non-suspending claim/publication.
     * Lock order is transport lifecycle then coordinator; transport effects are dispatched outside the coordinator lock.
     */
    internal fun withReservationForPublication(reservationId: Long, transportToken: String, action: () -> Unit): Boolean =
        synchronized(coordinatorLock) {
            val reservation = policy.currentReservation()
            if (!isEnabled || retiringServiceBridges.isNotEmpty() || reservation?.reservationId != reservationId ||
                reservation.transportToken != transportToken || policy.currentRetiring() != null ||
                currentCallActive() != false ||
                (reservation.isPassive && clockMs() - reservation.createdAtMs >= ExecutiveLauncherPolicy.PASSIVE_RESERVATION_TIMEOUT_MS)
            ) return@synchronized false
            action()
            true
        }

    internal fun retiringOperation(operationId: Long): RetiringOperation? = synchronized(coordinatorLock) {
        policy.currentRetiring()?.takeIf { it.operationId == operationId }
    }

    internal fun isRetiringOperation(operationId: Long): Boolean = retiringOperation(operationId) != null

    /** Awaits all previously queued background durability writes. Call strictly off-Main and outside [coordinatorLock]. */
    internal fun awaitPendingPersistence(timeoutMs: Long = PERSIST_EXIT_WAIT_MS): Boolean {
        val ticket = latestPersistTicket ?: return true
        return ticket.await(timeoutMs) != null
    }

    internal fun onTransportRetired(transportToken: String) {
        val effects = synchronized(coordinatorLock) {
            if (retiringServiceBridges.isNotEmpty()) return
            val retirement = policy.currentRetiring()?.takeIf { it.transportToken == transportToken }
                ?: return
            // CarPlay attempt retirements complete strictly after activeStart?.job?.join() in AapService.
            if (retirement.attemptId != null && retirement.protocol == ProjectionProtocol.CARPLAY) return
            runPolicyTransactionLocked { policy.onTeardownCompleted(retirement.operationId, clockMs(), currentCallActive()) }
        }
        dispatchTransportEffects(effects)
    }

    /** N10 / R4-04: non-blocking live tri-state call check exposed so transport bridge can revalidate after suspension. */
    fun isUnitCallActive(): Boolean? = currentCallActive()

    fun refreshSnapshot() {
        synchronized(coordinatorLock) {
            if (isEnabled) {
                val (android, iphone) = bluetoothReadyProvider()
                lastSyncedAndroidBt = android
                lastSyncedIphoneBt = iphone
                publishSnapshotLocked(policy.onBluetoothReadyChanged(android, iphone).snapshot)
            } else {
                publishSnapshotLocked(policy.snapshot())
            }
        }
    }

    /** Updates live KSW Bluetooth-ready device addresses without clearing hold or hijacking the screen. */
    fun updateBluetoothReadyAddresses(androidAddress: String?, iphoneAddress: String?) {
        synchronized(coordinatorLock) {
            if (!isEnabled) return
            lastSyncedAndroidBt = androidAddress
            lastSyncedIphoneBt = iphoneAddress
            publishSnapshotLocked(policy.onBluetoothReadyChanged(androidAddress, iphoneAddress).snapshot)
        }
    }

    internal val ignitionTracker: KswIgnitionTracker = KswIgnitionTracker(
        context = context,
        clockMs = clockMs,
        bootCountProvider = bootCountProvider,
    )
    internal var onIgnitionOffNetworkTeardown: (() -> Unit)? = null
    /** CR8-02: restores listening-only transport/network bring-up after ignition return across all 5 modes. */
    internal var onIgnitionReturnListeners: (() -> Unit)? = null
    /** CR8-04: protected by [coordinatorLock]; records an `offAtMs` superseded by a winning session commit. */
    private var supersededHandledOffAtMs: Long = 0L

    fun onServiceReady() {
        val effects = synchronized(coordinatorLock) {
            bridgeReady = true
            if (!isEnabled || retiringServiceBridges.isNotEmpty()) return
            syncBluetoothReadyLocked()
            startBluetoothReadyPollLocked()
            val callActive = currentCallActive()
            val skipReason = policy.autoStartSkipReason(callActive)
            val out = runPolicyTransactionLocked { policy.evaluateAutoStart(clockMs(), callActive) }
            logAutoStartOutcomeLocked(out, skipReason)
            out
        }
        dispatchTransportEffects(effects)
        if (isEnabled) {
            ignitionTracker.reconcileOnStart { offAt -> handleIgnitionOffConfirmed(offAt) }
        }
    }

    /** CR7-08 / CR8-03: separate receiver entry point for `com.wits.ksw.ACC_OFF` (no-op when driver tiles are off). */
    fun onKswAccOff() {
        if (!isEnabled) return
        ignitionTracker.onAccOff { offAt -> handleIgnitionOffConfirmed(offAt) }
    }

    /** CR7-08 / CR8-02 / CR8-03: separate receiver entry point for `com.wits.ksw.ACC_ON` (no-op when driver tiles are off). */
    fun onKswAccOn() {
        if (!isEnabled) return
        val res = ignitionTracker.onAccOn()
        when (res.decision) {
            KswIgnitionTracker.ReturnDecision.IGNORE -> Unit
            KswIgnitionTracker.ReturnDecision.SHORT_STOP_RETURN -> {
                var remembered = res.rememberedProfileId
                if (res.needEndFor8sFirst) {
                    remembered = handleIgnitionOffConfirmed(res.offAtMs)
                }
                runCatching { onIgnitionReturnListeners?.invoke() }
                val effects = synchronized(coordinatorLock) {
                    if (!isEnabled || retiringServiceBridges.isNotEmpty()) return
                    runPolicyTransactionLocked(keepStateOnPersistError = true) {
                        policy.onIgnitionShortStopReturn(remembered, clockMs(), currentCallActive())
                    }
                }
                dispatchTransportEffects(effects)
            }
            KswIgnitionTracker.ReturnDecision.CAR_START -> {
                if (res.needEndFor8sFirst) {
                    handleIgnitionOffConfirmed(res.offAtMs)
                }
                runCatching { onIgnitionReturnListeners?.invoke() }
                onVerifiedWakeOrBoot(isWakeEvent = true)
            }
        }
    }

    /**
     * CR7-08 / CR8-02 / CR8-10: coordinates today's `SCREEN_ON > 60 s` wake rule with [ignitionTracker]
     * so at most ONE car start runs per off period, deep-sleep unhandled >= 8 s off periods end old
     * session & network FIRST, and listeners are restored after an ignition teardown.
     */
    fun onScreenOnAfterSleep(screenOffStartElapsedMs: Long, screenOffDurationMs: Long): Boolean {
        if (!isEnabled) return false
        val res = ignitionTracker.onScreenOnAfterSleep(screenOffStartElapsedMs, screenOffDurationMs)
        if (res.needEndFor8sFirst) {
            handleIgnitionOffConfirmed(res.offAtMs)
        }
        if (res.shouldStart) {
            if (res.hadOffPeriod || res.needEndFor8sFirst) {
                runCatching { onIgnitionReturnListeners?.invoke() }
            }
            onVerifiedWakeOrBoot(isWakeEvent = true)
        }
        return res.shouldStart
    }

    private fun handleIgnitionOffConfirmed(offAtMs: Long = 0L): String? {
        if (!isEnabled) return null
        var endedDriverId: String? = null
        var aborted = false
        val effects = synchronized(coordinatorLock) {
            if (!isEnabled) {
                aborted = true
                return@synchronized emptyList()
            }
            if (offAtMs > 0L && supersededHandledOffAtMs == offAtMs) {
                // CR8-04: a session commit won coordinatorLock against this stale 8 s callback.
                aborted = true
                return@synchronized emptyList()
            }
            val checkpoint = policy.captureCheckpoint()
            val res = policy.onIgnitionOffConfirmed(clockMs())
            endedDriverId = res.endedDriverProfileId
            processLocalAndCollectTransportLocked(res.output, checkpoint, keepStateOnPersistError = true)
        }
        if (aborted) return null
        ignitionTracker.recordShortStopTarget(endedDriverId)
        dispatchTransportEffects(effects)
        runCatching { onIgnitionOffNetworkTeardown?.invoke() }
        return endedDriverId
    }

    fun onVerifiedWakeOrBoot(isWakeEvent: Boolean = false) {
        val effects = synchronized(coordinatorLock) {
            if (!isEnabled) return
            val boot = bootCountProvider()
            val newWake = if (isWakeEvent) wakeGeneration.incrementAndGet() else wakeGeneration.get()
            val epoch = LifecycleEpoch(bootCount = boot, wakeGeneration = newWake)
            lastAutoStartLogReason = null
            val callActive = currentCallActive()
            val out = runPolicyTransactionLocked { policy.onLifecycleEpoch(epoch, clockMs(), callActive, evaluateAuto = retiringServiceBridges.isEmpty()) }
            if (bridgeReady && retiringServiceBridges.isEmpty()) {
                startBluetoothReadyPollLocked()
                logAutoStartOutcomeLocked(out, policy.autoStartSkipReason(callActive))
            }
            out
        }
        dispatchTransportEffects(effects)
    }

    fun onUserTapProfile(profileId: String) {
        val clearedHandledOff = if (isEnabled) ignitionTracker.clearHandledOffState() else false
        if (clearedHandledOff) {
            // CR9-02: outside coordinatorLock and tracker lock; restore listening-only bring-up
            // once and end ignitionOffTeardownActive so a later ACC_ON will not run it again.
            runCatching { onIgnitionReturnListeners?.invoke() }
        }
        val effects = synchronized(coordinatorLock) {
            if (!isEnabled || retiringServiceBridges.isNotEmpty()) return
            runPolicyTransactionLocked { policy.onUserTapProfile(profileId, clockMs(), currentCallActive()) }
        }
        dispatchTransportEffects(effects)
    }

    fun onUserCancel() {
        val effects = synchronized(coordinatorLock) {
            if (!isEnabled) return
            runPolicyTransactionLocked(keepStateOnPersistError = true) { policy.onUserCancel(clockMs()) }
        }
        dispatchTransportEffects(effects)
    }

    fun onUserDisconnect() {
        val effects = synchronized(coordinatorLock) {
            if (!isEnabled) return
            runPolicyTransactionLocked(keepStateOnPersistError = true) { policy.onUserDisconnect(clockMs(), emitTeardown = true) }
        }
        dispatchTransportEffects(effects)
    }

    /**
     * Called BEFORE teardown when user exits AA or CarPlay projection (R7 / R10 / N6 / D4 / R4-04).
     * Pass [emitTeardown] = `false` when already inside the transport's own exit path so hold is
     * armed durably AND retiring ownership is preserved without dispatching a duplicate recursive stop.
     * Never blocks Main or [coordinatorLock]; off-Main callers await durable hold before acknowledging exit.
     */
    fun onProjectionUserExit(emitTeardown: Boolean = false) {
        var holdTicket: ExecutiveProfileStore.PersistTicket? = null
        val effects = synchronized(coordinatorLock) {
            if (!isEnabled) return
            val tx = runPolicyTransactionLocked(keepStateOnPersistError = true) {
                // A pending attempt without a committed transport needs its own cancellation command.
                policy.onUserDisconnect(clockMs(), emitTeardown = emitTeardown || policy.currentSession() == null)
            }
            holdTicket = latestPersistTicket
            tx
        }
        if (!isOnMainThread()) {
            holdTicket?.await(PERSIST_EXIT_WAIT_MS)
        }
        dispatchTransportEffects(effects)
    }

    fun onTeardownCompleted(operationId: Long) {
        val effects = synchronized(coordinatorLock) {
            if (retiringServiceBridges.isNotEmpty()) return
            runPolicyTransactionLocked { policy.onTeardownCompleted(operationId, clockMs(), currentCallActive()) }
        }
        dispatchTransportEffects(effects)
    }

    fun saveConnectionSettings(mode: ConnectionMode, preferredProfileId: String?) {
        val effects = synchronized(coordinatorLock) {
            runPolicyTransactionLocked { policy.onSaveConnectionSettings(mode, preferredProfileId) }
        }
        dispatchTransportEffects(effects)
    }

    fun upsertProfile(profile: DriverProfile): Result<ExecutiveConfig> =
        upsertProfileInternal(profile, onDurableResult = null)

    /**
     * Editor-facing upsert: invokes [onDurableResult] ONLY once the exact background disk commit
     * succeeds or fails (never optimistically discarding editor draft state before durability).
     */
    internal fun upsertProfileDurable(
        profile: DriverProfile,
        onDurableResult: (Result<ExecutiveConfig>) -> Unit,
    ) {
        val immediate = upsertProfileInternal(profile, onDurableResult = onDurableResult)
        if (immediate.isFailure) {
            onDurableResult(immediate)
        }
    }

    private fun upsertProfileInternal(
        profile: DriverProfile,
        onDurableResult: ((Result<ExecutiveConfig>) -> Unit)?,
    ): Result<ExecutiveConfig> {
        return synchronized(coordinatorLock) {
            runCatching {
                val blocked = policy.removalBlockedReason(profile.id)
                val existing = store.load().profiles.firstOrNull { it.id == profile.id }
                if (blocked != null && existing != null &&
                    (existing.bluetoothAddress != profile.bluetoothAddress ||
                        existing.wppDeviceId != profile.wppDeviceId ||
                        existing.carPlayPairingId != profile.carPlayPairingId ||
                        existing.protocol != profile.protocol ||
                        existing.enrollmentState != profile.enrollmentState)
                ) {
                    throw IllegalStateException(blocked)
                }
                val checkpoint = policy.captureCheckpoint()
                val myGen = ++persistGeneration
                val ticket = store.enqueueUpsertProfile(profile) { res ->
                    onAsyncPersistResult(myGen, checkpoint, keepStateOnPersistError = false, result = res)
                    onDurableResult?.invoke(res)
                }
                latestPersistTicket = ticket
                val out = policy.onConfigLoaded(ticket.normalizedConfig)
                processLocalAndCollectTransportLocked(out, checkpoint = null, keepStateOnPersistError = false)
                ticket.normalizedConfig
            }
        }
    }

    fun removeProfile(profileId: String): Result<ExecutiveConfig> =
        removeProfileInternal(profileId, onDurableResult = null)

    /**
     * Editor-facing removal: invokes [onDurableResult] ONLY once the durable disk commit finishes.
     */
    internal fun removeProfileDurable(
        profileId: String,
        onDurableResult: (Result<ExecutiveConfig>) -> Unit,
    ) {
        val immediate = removeProfileInternal(profileId, onDurableResult = onDurableResult)
        if (immediate.isFailure) {
            onDurableResult(immediate)
        }
    }

    private fun removeProfileInternal(
        profileId: String,
        onDurableResult: ((Result<ExecutiveConfig>) -> Unit)?,
    ): Result<ExecutiveConfig> = synchronized(coordinatorLock) {
        val checkpoint = policy.captureCheckpoint()
        val result = policy.onRemoveProfile(profileId)
        if (!result.allowed) {
            publishSnapshotLocked(result.output.snapshot)
            return@synchronized Result.failure(IllegalStateException(result.errorMessage ?: "Cannot remove profile right now"))
        }
        try {
            processLocalAndCollectTransportLocked(
                out = result.output,
                checkpoint = checkpoint,
                keepStateOnPersistError = false,
                onDurableResult = onDurableResult,
            )
            Result.success(store.load())
        } catch (e: Exception) {
            // R13 / N12: rollback in-memory policy state if preparation fails.
            val rolled = policy.restoreCheckpoint(checkpoint, "Could not save profile removal")
            publishSnapshotLocked(rolled.snapshot)
            Result.failure(e)
        }
    }

    fun removalBlockedReason(profileId: String): String? = synchronized(coordinatorLock) {
        policy.removalBlockedReason(profileId)
    }

    /**
     * N3 / N8: explicit OS Bluetooth unpair/repair invalidation for [address].
     * Transitions ONLY matching profiles to [EnrollmentState.REBIND_REQUIRED] and clears their stale
     * aliases/Last/Preferred references while preserving all unrelated drivers and never deleting tiles.
     */
    fun onPeerPairingInvalidated(address: String): Boolean = synchronized(coordinatorLock) {
        val canonical = MacAddressPolicy.parse(address, allowBare = true) ?: return@synchronized false
        val current = store.load()
        var touched = false
        val updatedProfiles = current.profiles.map { p ->
            if (p.bluetoothAddress == canonical) {
                touched = true
                p.copy(
                    wppDeviceId = null,
                    carPlayPairingId = null,
                    enrollmentState = EnrollmentState.REBIND_REQUIRED,
                )
            } else {
                p
            }
        }
        if (!touched) return@synchronized false
        val invalidatedIds = current.profiles.filter { it.bluetoothAddress == canonical }.map { it.id }.toSet()
        val nextLastId = current.lastConnectedProfileId?.takeIf { it !in invalidatedIds }
        val nextConfig = current.copy(
            profiles = updatedProfiles,
            preferredProfileId = current.preferredProfileId?.takeIf { it !in invalidatedIds },
            lastConnectedProfileId = nextLastId,
            lastConnectedAnchorAddress = if (nextLastId == null) null else current.lastConnectedAnchorAddress,
        )
        runCatching {
            val checkpoint = policy.captureCheckpoint()
            val myGen = ++persistGeneration
            val ticket = store.enqueueSave(nextConfig, publishImmediately = true) { res ->
                onAsyncPersistResult(myGen, checkpoint, keepStateOnPersistError = true, result = res)
            }
            latestPersistTicket = ticket
            val out = policy.onConfigLoaded(ticket.normalizedConfig)
            publishSnapshotLocked(out.snapshot)
        }.isSuccess
    }

    fun tryReserveAdmission(
        transportToken: String,
        protocol: ProjectionProtocol,
        verifiedAddress: String?,
        provenance: IdentityProvenance = if (verifiedAddress != null) IdentityProvenance.CORROBORATED_RFCOMM else IdentityProvenance.UNKNOWN,
        wppDeviceId: String? = null,
        carPlayPairingId: String? = null,
    ): ExecutiveLauncherPolicy.ReservationResult {
        val (res, effects) = synchronized(coordinatorLock) {
            if (!isEnabled) {
                return@synchronized ExecutiveLauncherPolicy.ReservationResult(
                    ExecutiveLauncherPolicy.AdmissionDecision.BYPASS_FEATURE_DISABLED,
                    null,
                    policy.snapshot(),
                ) to emptyList()
            }
            if (retiringServiceBridges.isNotEmpty()) {
                return@synchronized ExecutiveLauncherPolicy.ReservationResult(
                    ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RETIRING, null, policy.snapshot(),
                ) to emptyList()
            }
            val r = policy.tryReserveAdmission(
                transportToken = transportToken,
                protocol = protocol,
                verifiedAddress = verifiedAddress,
                provenance = provenance,
                wppDeviceId = wppDeviceId,
                carPlayPairingId = carPlayPairingId,
                nowMs = clockMs(),
                activeCallOnUnit = currentCallActive(),
            )
            if (r.decision == ExecutiveLauncherPolicy.AdmissionDecision.ALLOW && r.reservation?.isPassive == true) {
                armReservationWatchdogLocked(r.reservation.reservationId)
            }
            val txEffects = if (r.effects.isNotEmpty()) {
                processLocalAndCollectTransportLocked(
                    ExecutiveLauncherPolicy.PolicyOutput(r.snapshot, r.effects),
                    checkpoint = null,
                    keepStateOnPersistError = true,
                )
            } else {
                publishSnapshotLocked(r.snapshot)
                emptyList()
            }
            if (r.decision != ExecutiveLauncherPolicy.AdmissionDecision.ALLOW) {
                AppLog.i("ExecutiveLauncher: incoming $protocol peer rejected (${r.decision})")
            }
            r to txEffects
        }
        dispatchTransportEffects(effects)
        return res
    }

    fun releaseReservation(reservationId: Long?) {
        if (reservationId == null) return
        synchronized(coordinatorLock) {
            if (policy.currentReservation()?.reservationId == reservationId) {
                cancelReservationWatchdogLocked()
            }
            val out = policy.releaseReservation(reservationId)
            publishSnapshotLocked(out.snapshot)
        }
    }

    /**
     * Two-phase lock-free durable commit (N12 / R4-04 / Round 5):
     * 1. Validates reservation, bumps [persistGeneration], and prepares persisted config under
     *    [coordinatorLock] without disk I/O or premature publication of `committedSession` / `Last`.
     * 2. Awaits durable Last persistence on the single-thread writer STRICTLY OUTSIDE [coordinatorLock]
     *    (callers in [com.andrerinas.openheadunit.aap.AapService] invoke this off-Main).
     * 3. Revalidates reservation ownership AND [persistGeneration] under [coordinatorLock]: if a
     *    concurrent config mutation (e.g. `saveConnectionSettings`) arrived during Step 2, loops
     *    back to Step 1 (bounded retries) so BOTH the concurrent mutation AND durable Last survive;
     *    otherwise declares the session committed strictly in-memory.
     */
    fun commitReservation(
        reservationId: Long?,
        verifiedAddress: String?,
        provenance: IdentityProvenance = if (verifiedAddress != null) IdentityProvenance.CORROBORATED_RFCOMM else IdentityProvenance.UNKNOWN,
        wppDeviceId: String? = null,
        carPlayPairingId: String? = null,
    ): Long? {
        if (reservationId == null) return null
        val canonical = verifiedAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        val commitNowMs = clockMs()
        val commitWallMs = wallClockMs()

        for (attempt in 0 until MAX_COMMIT_RETRIES) {
            // Step 1: validate and enqueue durable Last write without holding coordinatorLock during disk I/O.
            var persistTicket: ExecutiveProfileStore.PersistTicket? = null
            var stepGen = 0L
            val preEffects: List<ExecutiveLauncherPolicy.Effect> = synchronized(coordinatorLock) {
                if (!isEnabled || retiringServiceBridges.isNotEmpty()) return null
                val checkpoint = policy.captureCheckpoint()
                val preview = policy.commitReservation(
                    reservationId = reservationId,
                    verifiedAddress = canonical,
                    provenance = provenance,
                    wppDeviceId = wppDeviceId,
                    carPlayPairingId = carPlayPairingId,
                    nowMs = commitNowMs,
                    wallClockMs = commitWallMs,
                    activeCallOnUnit = currentCallActive(),
                )
                val previewTok = preview.snapshot.committedSession?.takeIf { it.reservationId == reservationId }?.sessionToken
                if (previewTok == null) {
                    return@synchronized processLocalAndCollectTransportLocked(
                        preview,
                        checkpoint = null,
                        keepStateOnPersistError = true,
                    )
                }
                val persistConfig = preview.effects
                    .filterIsInstance<ExecutiveLauncherPolicy.Effect.PersistConfig>()
                    .lastOrNull()?.config
                // Restore checkpoint so committedSession & Last are NOT declared until durable write succeeds!
                policy.restoreCheckpoint(checkpoint)
                if (persistConfig != null) {
                    stepGen = ++persistGeneration
                    persistTicket = store.enqueueSave(persistConfig, publishImmediately = false)
                    latestPersistTicket = persistTicket
                }
                emptyList()
            }
            if (persistTicket == null) {
                dispatchTransportEffects(preEffects)
                return null
            }

            // Step 2: await serialized durable write strictly outside coordinatorLock.
            val writeResult = persistTicket!!.await()
            if (writeResult.isFailure) {
                val err = writeResult.exceptionOrNull()
                if (err != null) {
                    AppLog.e("ExecutiveLauncher: durable commit failed; rolling back session commit", err)
                } else {
                    AppLog.e("ExecutiveLauncher: durable commit failed; rolling back session commit")
                }
                synchronized(coordinatorLock) {
                    if (policy.currentReservation()?.reservationId == reservationId) {
                        val cp = policy.captureCheckpoint()
                        publishSnapshotLocked(policy.restoreCheckpoint(cp, "Could not save driver session").snapshot)
                    }
                }
                return null
            }
            val savedConfig = writeResult.getOrThrow()

            // Step 3: re-verify reservation ownership & persistGeneration; merge-retry if concurrent config mutation arrived.
            var retryNeeded = false
            val (token, postEffects) = synchronized(coordinatorLock) {
                if (!isEnabled || retiringServiceBridges.isNotEmpty() ||
                    policy.currentReservation()?.reservationId != reservationId
                ) {
                    // Reservation was cancelled/retired while disk write was in flight; persist current state over it.
                    ++persistGeneration
                    val reconcile = store.enqueueSave(policy.currentConfig(), publishImmediately = true)
                    latestPersistTicket = reconcile
                    return@synchronized null to emptyList()
                }
                if (persistGeneration != stepGen) {
                    // Concurrent config mutation (e.g. saveConnectionSettings/upsertProfile) updated policy
                    // while Step 2 awaited disk. Re-run Step 1 to durably persist merged config + Last!
                    retryNeeded = true
                    return@synchronized null to emptyList()
                }
                val out = policy.commitReservation(
                    reservationId = reservationId,
                    verifiedAddress = canonical,
                    provenance = provenance,
                    wppDeviceId = wppDeviceId,
                    carPlayPairingId = carPlayPairingId,
                    nowMs = commitNowMs,
                    wallClockMs = commitWallMs,
                    activeCallOnUnit = currentCallActive(),
                )
                val tok = out.snapshot.committedSession?.takeIf { it.reservationId == reservationId }?.sessionToken
                if (tok != null) {
                    // CR8-04: record lock-free superseding marker inside coordinatorLock; clear tracker OUTSIDE lock!
                    val pendingOff = ignitionTracker.pendingHandledOffAtMs
                    if (pendingOff > 0L) {
                        supersededHandledOffAtMs = pendingOff
                    }
                    cancelReservationWatchdogLocked()
                    cancelRecoveryTimerLocked()
                    stopBluetoothReadyPollLocked()
                    if (policy.hasUsedTransientRecoveries()) {
                        armStabilityResetTimerLocked(tok)
                    } else {
                        cancelStabilityResetTimerLocked()
                    }
                    val finalSnap = policy.onConfigLoaded(savedConfig).snapshot
                    if (_enrollmentCandidate.value?.attemptId != finalSnap.activeAttempt?.attemptId) {
                        _enrollmentCandidate.value = null
                    }
                    publishSnapshotLocked(finalSnap)
                    tok to emptyList()
                } else {
                    val txEffects = processLocalAndCollectTransportLocked(
                        out,
                        checkpoint = null,
                        keepStateOnPersistError = true,
                    )
                    ++persistGeneration
                    val reconcile = store.enqueueSave(policy.currentConfig(), publishImmediately = true)
                    latestPersistTicket = reconcile
                    null to txEffects
                }
            }
            if (retryNeeded) continue
            if (token != null) {
                val clearedHandledOff = if (isEnabled) ignitionTracker.clearHandledOffState() else false
                if (clearedHandledOff) {
                    // CR9-02: outside coordinatorLock and tracker lock; restore listening-only bring-up
                    // once and end ignitionOffTeardownActive without disturbing the live session.
                    runCatching { onIgnitionReturnListeners?.invoke() }
                }
            }
            dispatchTransportEffects(postEffects)
            return token
        }

        // Exhausted merge retries under sustained concurrent config mutation; reconcile current config safely.
        synchronized(coordinatorLock) {
            ++persistGeneration
            val reconcile = store.enqueueSave(policy.currentConfig(), publishImmediately = true)
            latestPersistTicket = reconcile
        }
        return null
    }

    fun onSessionEnded(sessionToken: Long?, reason: DisconnectReason) {
        if (sessionToken == null) return
        val effects = synchronized(coordinatorLock) {
            if (retiringServiceBridges.isNotEmpty() || (!isEnabled && policy.currentRetiring()?.sessionToken != sessionToken)) return
            runPolicyTransactionLocked(keepStateOnPersistError = true) { policy.onSessionEnded(sessionToken, reason, clockMs(), currentCallActive()) }
        }
        dispatchTransportEffects(effects)
    }

    fun onAttemptStage(attemptId: Long, stageLabel: String) {
        synchronized(coordinatorLock) {
            if (!isEnabled) return
            val out = policy.onAttemptStageChanged(attemptId, stageLabel)
            publishSnapshotLocked(out.snapshot)
        }
    }

    fun onAttemptFailed(attemptId: Long, reason: String) {
        val effects = synchronized(coordinatorLock) {
            if (!isEnabled || retiringServiceBridges.isNotEmpty()) return
            runPolicyTransactionLocked(keepStateOnPersistError = true) { policy.onAttemptFailed(attemptId, reason, clockMs(), currentCallActive()) }
        }
        dispatchTransportEffects(effects)
    }

    /** Lock-free suppression check safe under `KswBluetoothLine`'s `serialLock` (R4-03 / Round 5). */
    fun shouldSuppressBackgroundAutoCallback(): Boolean =
        isEnabled && suppressBackgroundAutoCallbackCached

    /** Fast non-reserving check for early RFCOMM/iAP2 arrival gates (R5 / N4 / N9 / R4-04). */
    fun allowsEarlyArrival(protocol: ProjectionProtocol, verifiedAddress: String?): Boolean = synchronized(coordinatorLock) {
        if (!isEnabled) return@synchronized true
        if (retiringServiceBridges.isNotEmpty()) return@synchronized false
        if (currentCallActive() != false) return@synchronized false
        val live = policy.currentSession()
        val canonical = verifiedAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        if (live != null) {
            return@synchronized live.protocol == protocol && canonical != null && live.verifiedAddress == canonical
        }
        if (policy.currentRetiring() != null) return@synchronized false
        if (policy.currentReservation() != null) return@synchronized false
        val att = policy.currentAttempt()
        if (att != null) {
            if (att.silentWait && att.silentWaitExpiresAtMs != null && clockMs() >= att.silentWaitExpiresAtMs) {
                return@synchronized false
            }
            if (att.protocol != protocol) return@synchronized false
            val target = store.load().profiles.firstOrNull { it.id == att.profileId } ?: return@synchronized false
            if (target.bluetoothAddress != null) {
                return@synchronized canonical != null && target.bluetoothAddress == canonical
            }
            return@synchronized target.enrollmentState == EnrollmentState.PENDING_PAIRING
        }
        if (policy.shouldSuppressBackgroundAutoCallback()) return@synchronized false
        val cfg = store.load()
        return@synchronized when (cfg.mode) {
            ConnectionMode.MANUAL -> false
            ConnectionMode.LAST_CONNECTED -> {
                val anchor = cfg.lastConnectedAnchorAddress ?: return@synchronized false
                val last = cfg.lastConnectedProfileId?.let { id ->
                    cfg.profiles.firstOrNull { it.id == id && it.enrollmentState == EnrollmentState.ENROLLED && it.bluetoothAddress == anchor }
                }
                last != null && last.protocol == protocol && canonical != null && last.bluetoothAddress == canonical
            }
            ConnectionMode.PREFERRED, ConnectionMode.PREFERRED_WITH_FALLBACK -> {
                val pref = cfg.preferredProfileId?.let { id -> cfg.profiles.firstOrNull { it.id == id && it.enrollmentState == EnrollmentState.ENROLLED } }
                pref != null && pref.protocol == protocol && canonical != null && pref.bluetoothAddress == canonical
            }
            ConnectionMode.FIRST_AVAILABLE -> {
                canonical != null && cfg.profiles.any {
                    it.protocol == protocol && it.enrollmentState == EnrollmentState.ENROLLED && it.bluetoothAddress == canonical
                }
            }
        }
    }

    /**
     * Opaque ZJ module carrier admission check (R3-01).
     *
     * When [observedModuleMac] is known from `/dev/zj_bt_serial`, delegates strictly to
     * [allowsEarlyArrival] so wrong phones are refused before WPP. When [observedModuleMac] is
     * null (CarPlay disabled, already-connected phone missed during drain, or `AA_FALLBACK_MS`),
     * an active Android Auto attempt always passes so WPP can run while downstream TCP 5288
     * `tryReserveAdmission` still strictly verifies peer identity. Idle/background checks preserve
     * zero-churn behavior when suppressed or when a shared control line is active with no phone.
     */
    fun allowsOpaqueZjArrival(
        observedModuleMac: String?,
        hasSharedControlLine: Boolean,
    ): Boolean = synchronized(coordinatorLock) {
        if (!isEnabled) return@synchronized true
        val nonBlankMac = observedModuleMac?.takeIf { it.isNotBlank() }
        if (nonBlankMac != null) {
            return@synchronized allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, nonBlankMac)
        }
        if (retiringServiceBridges.isNotEmpty()) return@synchronized false
        if (currentCallActive() != false) return@synchronized false
        if (policy.currentSession() != null) return@synchronized false
        if (policy.currentRetiring() != null) return@synchronized false
        if (policy.currentReservation() != null) return@synchronized false
        val att = policy.currentAttempt()
        if (att != null) {
            // CR7-06: no Android Auto guess (opaque null-MAC arrival) during silent wait, and check elapsed deadline.
            if (att.silentWait) return@synchronized false
            if (att.protocol != ProjectionProtocol.ANDROID_AUTO) return@synchronized false
            return@synchronized store.load().profiles.any { it.id == att.profileId }
        }
        if (policy.shouldSuppressBackgroundAutoCallback()) return@synchronized false
        if (hasSharedControlLine) return@synchronized false
        val cfg = store.load()
        return@synchronized when (cfg.mode) {
            ConnectionMode.MANUAL -> false
            ConnectionMode.LAST_CONNECTED -> {
                val anchor = cfg.lastConnectedAnchorAddress ?: return@synchronized false
                val last = cfg.lastConnectedProfileId?.let { id ->
                    cfg.profiles.firstOrNull {
                        it.id == id && it.enrollmentState == EnrollmentState.ENROLLED && it.bluetoothAddress == anchor
                    }
                }
                last != null && last.protocol == ProjectionProtocol.ANDROID_AUTO
            }
            ConnectionMode.PREFERRED, ConnectionMode.PREFERRED_WITH_FALLBACK -> {
                val pref = cfg.preferredProfileId?.let { id ->
                    cfg.profiles.firstOrNull { it.id == id && it.enrollmentState == EnrollmentState.ENROLLED }
                }
                pref != null && pref.protocol == ProjectionProtocol.ANDROID_AUTO
            }
            ConnectionMode.FIRST_AVAILABLE -> {
                cfg.profiles.any {
                    it.protocol == ProjectionProtocol.ANDROID_AUTO && it.enrollmentState == EnrollmentState.ENROLLED
                }
            }
        }
    }

    /**
     * N12 / R4-04: transactional wrapper around policy mutation + serialized background durable commit.
     * Never blocks [coordinatorLock] or Main on disk I/O; rolls back in-memory state if background
     * persistence fails (unless [keepStateOnPersistError] is true for fail-safe hold transitions).
     */
    private inline fun runPolicyTransactionLocked(
        keepStateOnPersistError: Boolean = false,
        mutation: () -> ExecutiveLauncherPolicy.PolicyOutput,
    ): List<ExecutiveLauncherPolicy.Effect> {
        val checkpoint = policy.captureCheckpoint()
        val out = mutation()
        return try {
            processLocalAndCollectTransportLocked(out, checkpoint, keepStateOnPersistError)
        } catch (e: Exception) {
            AppLog.e("ExecutiveLauncher: policy persistence enqueue failed", e)
            if (!keepStateOnPersistError) {
                val rolled = policy.restoreCheckpoint(checkpoint, "Could not save driver settings")
                publishSnapshotLocked(rolled.snapshot)
                emptyList()
            } else {
                // Keep in-memory safety hold + retiring state, still dispatch any teardown effects!
                publishSnapshotLocked(out.snapshot)
                out.effects.filter {
                    it is ExecutiveLauncherPolicy.Effect.TearDownAttempt ||
                        it is ExecutiveLauncherPolicy.Effect.TearDownReservation ||
                        it is ExecutiveLauncherPolicy.Effect.TearDownSession
                }
            }
        }
    }

    private fun onAsyncPersistResult(
        expectedGen: Long,
        checkpoint: ExecutiveLauncherPolicy.RollbackCheckpoint?,
        keepStateOnPersistError: Boolean,
        result: Result<ExecutiveConfig>,
    ) {
        if (result.isSuccess) return
        val err = result.exceptionOrNull()
        if (err != null) {
            AppLog.e("ExecutiveLauncher: background durable config persist failed", err)
        } else {
            AppLog.e("ExecutiveLauncher: background durable config persist failed")
        }
        if (keepStateOnPersistError || checkpoint == null) return
        val teardownEffects = synchronized(coordinatorLock) {
            if (persistGeneration != expectedGen) {
                emptyList()
            } else {
                // Reconcile ONLY failed configuration fields with last durable config while preserving
                // monotonic runtime ownership (attempts, reservations, sessions, manualHold, watchdogs).
                // If an active attempt/reservation targets a profile invalidated by rollback, emit its teardown.
                val durable = store.lastDurableConfigOrFallback(checkpoint.config)
                val reconciled = policy.reconcileFailedConfigPersist(
                    lastDurableConfig = durable,
                    errorMessage = "Could not save driver settings",
                    nowMs = clockMs(),
                )
                processLocalAndCollectTransportLocked(
                    out = reconciled,
                    checkpoint = null,
                    keepStateOnPersistError = true,
                )
            }
        }
        if (teardownEffects.isNotEmpty()) {
            dispatchTransportEffects(teardownEffects)
        }
    }

    /** Enqueues serialized local persistence & watchdog updates inside [coordinatorLock] without blocking on disk; returns transport effects to dispatch OUTSIDE the lock (R11 / R4-04). */
    private fun processLocalAndCollectTransportLocked(
        out: ExecutiveLauncherPolicy.PolicyOutput,
        checkpoint: ExecutiveLauncherPolicy.RollbackCheckpoint? = null,
        keepStateOnPersistError: Boolean = false,
        onDurableResult: ((Result<ExecutiveConfig>) -> Unit)? = null,
    ): List<ExecutiveLauncherPolicy.Effect> {
        val pendingTransport = ArrayList<ExecutiveLauncherPolicy.Effect>()
        var latestSnapshot = out.snapshot
        if (latestSnapshot.activeAttempt == null) {
            cancelAttemptWatchdogLocked()
        }
        if (latestSnapshot.activeReservation == null) {
            cancelReservationWatchdogLocked()
        }
        if (policy.pendingRecoveryGeneration() == null) {
            cancelRecoveryTimerLocked()
        }
        if (latestSnapshot.committedSession == null) {
            cancelStabilityResetTimerLocked()
            if (isEnabled && bridgeReady && retiringServiceBridges.isEmpty()) {
                startBluetoothReadyPollLocked()
            }
        }
        var persistEffect: ExecutiveLauncherPolicy.Effect.PersistConfig? = null
        var cleanupPhoto: String? = null
        for (effect in out.effects) {
            when (effect) {
                is ExecutiveLauncherPolicy.Effect.PersistConfig -> {
                    persistEffect = effect
                }
                is ExecutiveLauncherPolicy.Effect.CleanupUnreferencedPhoto -> {
                    cleanupPhoto = effect.fileName
                }
                is ExecutiveLauncherPolicy.Effect.StartConnect -> {
                    if (!isEnabled) continue
                    cancelRecoveryTimerLocked()
                    val isAuto = isAutomaticTrigger(effect.attempt.trigger)
                    attemptCapDeadlineMs = if (isAuto) {
                        effect.attempt.startedAtMs + AUTO_ATTEMPT_MAX_CAP_MS
                    } else {
                        0L
                    }
                    val initialTimeout = attemptTimeoutMsLocked(effect.attempt)
                    armAttemptWatchdogLocked(
                        attemptId = effect.attempt.attemptId,
                        driverName = effect.profile.driverName,
                        timeoutMs = initialTimeout,
                        preserveCap = isAuto,
                    )
                    pendingTransport += effect
                }
                is ExecutiveLauncherPolicy.Effect.ScheduleRecovery -> {
                    if (!isEnabled) continue
                    armRecoveryTimerLocked(effect.generation, effect.delayMs)
                }
                is ExecutiveLauncherPolicy.Effect.RetireAttemptCall -> {
                    val waitAtt = latestSnapshot.activeAttempt
                    if (waitAtt != null && waitAtt.silentWait && waitAtt.silentWaitExpiresAtMs != null) {
                        val remaining = (waitAtt.silentWaitExpiresAtMs - clockMs()).coerceAtLeast(0L)
                        val claimOwner = if (waitAtt.protocol == ProjectionProtocol.CARPLAY) {
                            com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.Owner.CARPLAY
                        } else {
                            com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.Owner.ANDROID_AUTO
                        }
                        com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.acquire(
                            claimOwner,
                            com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.ClaimKind.WAITING,
                            remaining,
                        )
                        armSilentWaitWatchdogLocked(waitAtt.attemptId, remaining)
                    }
                    pendingTransport += effect
                }
                is ExecutiveLauncherPolicy.Effect.RaiseLiveProjection -> {
                    pendingTransport += effect
                }
                is ExecutiveLauncherPolicy.Effect.TearDownAttempt,
                is ExecutiveLauncherPolicy.Effect.TearDownReservation,
                is ExecutiveLauncherPolicy.Effect.TearDownSession -> {
                    if (effect is ExecutiveLauncherPolicy.Effect.TearDownAttempt) cancelAttemptWatchdogLocked()
                    if (effect is ExecutiveLauncherPolicy.Effect.TearDownReservation) cancelReservationWatchdogLocked()
                    pendingTransport += effect
                }
            }
        }
        if (persistEffect != null) {
            val myGen = ++persistGeneration
            val ticket = store.enqueueSave(
                config = persistEffect.config,
                publishImmediately = true,
                cleanupPhotoOnSuccess = cleanupPhoto,
            ) { res ->
                onAsyncPersistResult(myGen, checkpoint, keepStateOnPersistError, res)
                onDurableResult?.invoke(res)
            }
            latestPersistTicket = ticket
            // R9: synchronize normalized config back into policy so store & policy never diverge.
            latestSnapshot = policy.onConfigLoaded(ticket.normalizedConfig).snapshot
        } else if (cleanupPhoto != null) {
            val myGen = ++persistGeneration
            val ticket = store.enqueueSave(
                config = policy.currentConfig(),
                publishImmediately = true,
                cleanupPhotoOnSuccess = cleanupPhoto,
            ) { res ->
                onAsyncPersistResult(myGen, checkpoint = null, keepStateOnPersistError = true, result = res)
                onDurableResult?.invoke(res)
            }
            latestPersistTicket = ticket
        } else if (onDurableResult != null) {
            onDurableResult.invoke(Result.success(policy.currentConfig()))
        }
        if (_enrollmentCandidate.value?.attemptId != latestSnapshot.activeAttempt?.attemptId) {
            _enrollmentCandidate.value = null
        }
        publishSnapshotLocked(latestSnapshot)
        return pendingTransport
    }

    /**
     * Dispatches transport side effects STRICTLY OUTSIDE [coordinatorLock] through a lock-free FIFO
     * drainer (prevents AB-BA deadlock AND preserves strict command ordering across threads, R11 / N10).
     */
    private fun dispatchTransportEffects(effects: List<ExecutiveLauncherPolicy.Effect>) {
        pendingTransportQueue.addAll(effects)
        while (drainingTransportQueue.compareAndSet(false, true)) {
            try {
                while (true) {
                    val effect = pendingTransportQueue.poll() ?: break
                    dispatchSingleTransportEffect(effect)
                }
            } finally {
                drainingTransportQueue.set(false)
            }
            if (pendingTransportQueue.isEmpty()) return
        }
    }

    internal fun onStartRefused(attemptId: Long, message: String) {
        val effects = synchronized(coordinatorLock) {
            runPolicyTransactionLocked(keepStateOnPersistError = true) {
                policy.cancelUnstartedAttempt(attemptId, message)
            }
        }
        dispatchTransportEffects(effects)
    }

    internal fun onStartRefusedForCallState(attemptId: Long, activeCallOnUnit: Boolean?) {
        val effects = synchronized(coordinatorLock) {
            runPolicyTransactionLocked(keepStateOnPersistError = true) {
                policy.onStartRefusedForCallState(attemptId, activeCallOnUnit)
            }
        }
        dispatchTransportEffects(effects)
    }

    /**
     * CR2-05 / CR3-01: extends the waiting watchdog to the full remaining cap while an automatic
     * dial waits behind START_MS / QUIET_MS / GAP_MS, HFP link, call guard, or vendor BT restarts,
     * strictly bounded by [AUTO_ATTEMPT_MAX_CAP_MS].
     */
    internal fun onAutomaticAttemptDialQueued(
        attemptId: Long,
    ) = synchronized(coordinatorLock) {
        if (!isEnabled) return@synchronized
        val attempt = policy.currentAttempt() ?: return@synchronized
        if (attempt.attemptId != attemptId || !isAutomaticTrigger(attempt.trigger)) return@synchronized
        val driverName = policy.currentConfig().profiles.firstOrNull { it.id == attempt.profileId }?.driverName ?: "device"
        val deadline = if (attemptCapDeadlineMs > 0L) attemptCapDeadlineMs else attempt.startedAtMs + AUTO_ATTEMPT_MAX_CAP_MS
        val remainingCap = (deadline - clockMs()).coerceAtLeast(0L)
        armAttemptWatchdogLocked(attemptId, driverName, remainingCap, preserveCap = true)
    }

    /**
     * CR2-05 / CR7-03: grants an automatic attempt its full window starting from when the dial actually
     * went out (30 s for first driver in Preferred with fallback, 60 s for other automatic triggers),
     * clamped to [AUTO_ATTEMPT_MAX_CAP_MS] (120 s).
     */
    internal fun onAutomaticAttemptDialSent(attemptId: Long) = synchronized(coordinatorLock) {
        if (!isEnabled) return@synchronized
        val attempt = policy.currentAttempt() ?: return@synchronized
        if (attempt.attemptId != attemptId || !isAutomaticTrigger(attempt.trigger)) return@synchronized
        val driverName = policy.currentConfig().profiles.firstOrNull { it.id == attempt.profileId }?.driverName ?: "device"
        val deadline = if (attemptCapDeadlineMs > 0L) attemptCapDeadlineMs else attempt.startedAtMs + AUTO_ATTEMPT_MAX_CAP_MS
        val remainingCap = (deadline - clockMs()).coerceAtLeast(0L)
        armAttemptWatchdogLocked(attemptId, driverName, minOf(attemptTimeoutMsLocked(attempt), remainingCap), preserveCap = true)
    }

    /** CR7-03: resolves per-trigger attempt limit (60 s manual/auto, 30 s preferred-with-fallback first driver, 30 s recovery clamped to 120 s episode cap). */
    private fun attemptTimeoutMsLocked(attempt: ActiveAttempt): Long = when (attempt.trigger) {
        AttemptTrigger.MANUAL -> MANUAL_ATTEMPT_TIMEOUT_MS
        AttemptTrigger.SAME_PEER_RECOVERY -> {
            val epStart = policy.recoveryEpisodeStartedAtMs
            if (epStart > 0L) {
                val remaining = (epStart + ExecutiveLauncherPolicy.RECOVERY_TOTAL_CAP_MS - clockMs()).coerceAtLeast(0L)
                minOf(RECOVERY_ATTEMPT_TIMEOUT_MS, remaining)
            } else {
                RECOVERY_ATTEMPT_TIMEOUT_MS
            }
        }
        AttemptTrigger.AUTO_PREFERRED ->
            if (policy.currentConfig().mode == ConnectionMode.PREFERRED_WITH_FALLBACK) {
                PREFERRED_FALLBACK_FIRST_TIMEOUT_MS
            } else {
                AUTO_ATTEMPT_TIMEOUT_MS
            }
        AttemptTrigger.AUTO_LAST,
        AttemptTrigger.AUTO_FALLBACK,
        AttemptTrigger.AUTO_FIRST_AVAILABLE -> AUTO_ATTEMPT_TIMEOUT_MS
    }

    /** CR7-02: forwards the Bluetooth dial result to policy so the tile and footer never go silent. */
    internal fun onAttemptDialResult(
        attemptId: Long,
        result: com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack.CallAddressResult,
    ) = synchronized(coordinatorLock) {
        if (!isEnabled) return@synchronized
        val out = policy.onAttemptDialResult(attemptId, result)
        publishSnapshotLocked(out.snapshot)
    }

    private fun isAutomaticTrigger(trigger: AttemptTrigger): Boolean =
        trigger == AttemptTrigger.AUTO_LAST ||
            trigger == AttemptTrigger.AUTO_PREFERRED ||
            trigger == AttemptTrigger.AUTO_FALLBACK

    private fun dispatchSingleTransportEffect(effect: ExecutiveLauncherPolicy.Effect) {
        val activeBridge = synchronized(coordinatorLock) {
            if (retiringServiceBridges.isNotEmpty()) return
            bridge
        }
        when (effect) {
            is ExecutiveLauncherPolicy.Effect.RetireAttemptCall -> {
                activeBridge?.retireAttemptCall(effect.attemptId, effect.protocol, effect.targetAddress)
            }
            is ExecutiveLauncherPolicy.Effect.RaiseLiveProjection -> {
                activeBridge?.raiseLiveProjection(effect.protocol)
            }
            is ExecutiveLauncherPolicy.Effect.TearDownAttempt -> {
                if (!isRetiringOperation(effect.operationId)) return
                if (activeBridge != null) {
                    activeBridge.cancelPendingBringUp(effect.operationId, effect.protocol, effect.targetAddress)
                } else {
                    onTeardownCompleted(effect.operationId)
                }
            }
            is ExecutiveLauncherPolicy.Effect.TearDownReservation -> {
                if (!isRetiringOperation(effect.operationId)) return
                if (activeBridge != null) {
                    activeBridge.releasePendingReservation(effect.operationId, effect.transportToken, effect.protocol)
                } else {
                    onTeardownCompleted(effect.operationId)
                }
            }
            is ExecutiveLauncherPolicy.Effect.TearDownSession -> {
                if (!isRetiringOperation(effect.operationId)) return
                if (activeBridge != null) {
                    when (effect.protocol) {
                        ProjectionProtocol.ANDROID_AUTO ->
                            activeBridge.disconnectAndroidAuto(effect.operationId, effect.reason, effect.transportToken)
                        ProjectionProtocol.CARPLAY ->
                            activeBridge.disconnectCarPlay(effect.operationId, effect.reason, effect.transportToken)
                    }
                } else {
                    onTeardownCompleted(effect.operationId)
                }
            }
            is ExecutiveLauncherPolicy.Effect.StartConnect -> {
                if (!isAttemptActive(effect.attempt.attemptId)) return
                if (activeBridge == null) {
                    synchronized(coordinatorLock) {
                        publishSnapshotLocked(policy.cancelUnstartedAttempt(effect.attempt.attemptId, "Service bridge unavailable").snapshot)
                    }
                    return
                }
                // R11 / N10 / R4-04 / CR2-03: revalidate non-blocking call guard BEFORE dispatch; branch by trigger!
                val callState = currentCallActive()
                if (callState != false) {
                    onStartRefusedForCallState(effect.attempt.attemptId, callState)
                    return
                }
                when (effect.profile.protocol) {
                    ProjectionProtocol.ANDROID_AUTO ->
                        activeBridge.startAndroidAutoForProfile(effect.profile, effect.attempt.attemptId)
                    ProjectionProtocol.CARPLAY ->
                        activeBridge.startCarPlayForProfile(effect.profile, effect.attempt.attemptId)
                }
            }
            is ExecutiveLauncherPolicy.Effect.ScheduleRecovery,
            is ExecutiveLauncherPolicy.Effect.PersistConfig,
            is ExecutiveLauncherPolicy.Effect.CleanupUnreferencedPhoto -> Unit
        }
    }

    private fun armAttemptWatchdogLocked(
        attemptId: Long,
        driverName: String,
        timeoutMs: Long = ATTEMPT_TIMEOUT_MS,
        preserveCap: Boolean = false,
    ) {
        val savedCap = if (preserveCap) attemptCapDeadlineMs else 0L
        cancelAttemptWatchdogLocked()
        if (preserveCap) attemptCapDeadlineMs = savedCap
        val runnable = Runnable {
            val effects = synchronized(coordinatorLock) {
                if (!isEnabled) return@Runnable
                runPolicyTransactionLocked(keepStateOnPersistError = true) {
                    policy.onAttemptFailed(
                        attemptId = attemptId,
                        reason = "Timed out waiting for $driverName",
                        nowMs = clockMs(),
                        activeCallOnUnit = currentCallActive(),
                        isTimeout = true,
                    )
                }
            }
            dispatchTransportEffects(effects)
        }
        attemptWatchdog = runnable
        mainHandler.postDelayed(runnable, timeoutMs.coerceAtLeast(0L))
    }

    /** CR7-06: schedules expiry check for silent wait; elapsedRealtime is still re-checked on every event. */
    private fun armSilentWaitWatchdogLocked(attemptId: Long, remainingMs: Long) {
        cancelAttemptWatchdogLocked()
        val runnable = Runnable {
            val effects = synchronized(coordinatorLock) {
                if (!isEnabled) return@Runnable
                val cur = policy.currentAttempt()
                if (cur == null || cur.attemptId != attemptId || !cur.silentWait) return@Runnable
                runPolicyTransactionLocked(keepStateOnPersistError = true) {
                    policy.expireSilentWaitIfDue(clockMs())
                }
            }
            dispatchTransportEffects(effects)
        }
        attemptWatchdog = runnable
        mainHandler.postDelayed(runnable, remainingMs.coerceAtLeast(0L))
    }

    private fun cancelAttemptWatchdogLocked() {
        attemptWatchdog?.let(mainHandler::removeCallbacks)
        attemptWatchdog = null
        attemptCapDeadlineMs = 0L
    }

    /** N7 / D1 / D2: active watchdog retiring expired passive reservations cleanly. */
    private fun armReservationWatchdogLocked(reservationId: Long) {
        cancelReservationWatchdogLocked()
        val runnable = Runnable {
            val effects = synchronized(coordinatorLock) {
                if (!isEnabled) return@Runnable
                runPolicyTransactionLocked {
                    policy.onReservationTimeout(reservationId, clockMs())
                }
            }
            dispatchTransportEffects(effects)
        }
        reservationWatchdog = runnable
        mainHandler.postDelayed(runnable, ExecutiveLauncherPolicy.PASSIVE_RESERVATION_TIMEOUT_MS)
    }

    private fun cancelReservationWatchdogLocked() {
        reservationWatchdog?.let(mainHandler::removeCallbacks)
        reservationWatchdog = null
    }

    private fun armRecoveryTimerLocked(generation: Long, delayMs: Long) {
        cancelRecoveryTimerLocked()
        val runnable = Runnable {
            val effects = synchronized(coordinatorLock) {
                recoveryTimer = null
                if (!isEnabled || retiringServiceBridges.isNotEmpty()) return@Runnable
                runPolicyTransactionLocked(keepStateOnPersistError = true) {
                    policy.onScheduledRecoveryDue(generation, clockMs(), currentCallActive())
                }
            }
            dispatchTransportEffects(effects)
        }
        recoveryTimer = runnable
        mainHandler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
    }

    private fun cancelRecoveryTimerLocked() {
        recoveryTimer?.let(mainHandler::removeCallbacks)
        recoveryTimer = null
    }

    private fun armStabilityResetTimerLocked(
        sessionToken: Long,
        delayMs: Long = ExecutiveLauncherPolicy.RECOVERY_STABILITY_RESET_MS + STABILITY_TIMER_MARGIN_MS,
    ) {
        cancelStabilityResetTimerLocked()
        val runnable = Runnable {
            synchronized(coordinatorLock) {
                stabilityResetTimer = null
                if (!isEnabled || retiringServiceBridges.isNotEmpty()) return@Runnable
                val now = clockMs()
                runPolicyTransactionLocked {
                    policy.onSessionStabilityCheck(sessionToken, now)
                }
                val live = policy.currentSession()
                if (live != null &&
                    live.sessionToken == sessionToken &&
                    policy.hasUsedTransientRecoveries() &&
                    live.connectedAtMs > 0L &&
                    now >= live.connectedAtMs
                ) {
                    val elapsed = now - live.connectedAtMs
                    if (elapsed < ExecutiveLauncherPolicy.RECOVERY_STABILITY_RESET_MS) {
                        val remaining = (ExecutiveLauncherPolicy.RECOVERY_STABILITY_RESET_MS - elapsed).coerceAtLeast(50L)
                        armStabilityResetTimerLocked(sessionToken, remaining)
                    }
                }
            }
        }
        stabilityResetTimer = runnable
        mainHandler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
    }

    private fun cancelStabilityResetTimerLocked() {
        stabilityResetTimer?.let(mainHandler::removeCallbacks)
        stabilityResetTimer = null
    }

    private fun syncBluetoothReadyLocked() {
        val (android, iphone) = bluetoothReadyProvider()
        if (android != lastSyncedAndroidBt || iphone != lastSyncedIphoneBt) {
            lastSyncedAndroidBt = android
            lastSyncedIphoneBt = iphone
            policy.onBluetoothReadyChanged(android, iphone)
        }
    }

    private fun logAutoStartOutcomeLocked(
        effects: List<ExecutiveLauncherPolicy.Effect>,
        skipReason: String?,
    ) {
        val start = effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().firstOrNull()
        if (start != null) {
            lastAutoStartLogReason = null
            AppLog.i("ExecutiveLauncher: auto-connect started attempt #${start.attempt.attemptId} (${start.attempt.trigger}, protocol=${start.profile.protocol})")
            return
        }
        if (skipReason != null && skipReason != lastAutoStartLogReason) {
            lastAutoStartLogReason = skipReason
            AppLog.i("ExecutiveLauncher: auto-connect skipped ($skipReason)")
        }
    }

    private fun startBluetoothReadyPollLocked() {
        if (bluetoothReadyPoll != null) return
        val runnable = object : Runnable {
            override fun run() {
                val effects = synchronized(coordinatorLock) {
                    if (!isEnabled || !bridgeReady || retiringServiceBridges.isNotEmpty() || policy.currentSession() != null) {
                        bluetoothReadyPoll = null
                        return
                    }
                    val (android, iphone) = bluetoothReadyProvider()
                    if (android != lastSyncedAndroidBt || iphone != lastSyncedIphoneBt) {
                        lastSyncedAndroidBt = android
                        lastSyncedIphoneBt = iphone
                        _snapshot.value = policy.onBluetoothReadyChanged(android, iphone).snapshot
                    }
                    // CR1-05: re-evaluate auto-start on the 2s poll while this epoch has not yet been
                    // evaluated (e.g., initial call status was transiently unavailable or a call was active).
                    val autoEffects = if (policy.needsAutoEvaluation()) {
                        val callActive = currentCallActive()
                        val skipReason = policy.autoStartSkipReason(callActive)
                        val out = runPolicyTransactionLocked { policy.evaluateAutoStart(clockMs(), callActive) }
                        logAutoStartOutcomeLocked(out, skipReason)
                        out
                    } else {
                        emptyList()
                    }
                    mainHandler.postDelayed(this, BLUETOOTH_READY_POLL_MS)
                    autoEffects
                }
                if (effects.isNotEmpty()) {
                    dispatchTransportEffects(effects)
                }
            }
        }
        bluetoothReadyPoll = runnable
        mainHandler.postDelayed(runnable, BLUETOOTH_READY_POLL_MS)
    }

    private fun stopBluetoothReadyPollLocked() {
        bluetoothReadyPoll?.let(mainHandler::removeCallbacks)
        bluetoothReadyPoll = null
    }

    companion object {
        const val ATTEMPT_TIMEOUT_MS = 30_000L
        /** CR7-03: manual tap attempt timeout (60 s). */
        const val MANUAL_ATTEMPT_TIMEOUT_MS = 60_000L
        /** CR7-03: automatic attempt timeout from dial (60 s; first driver in Preferred+fallback stays 30 s). */
        const val AUTO_ATTEMPT_TIMEOUT_MS = 60_000L
        /** CR7-03: overall automatic attempt cap including boot/quiet/link deferral (120 s). */
        const val AUTO_ATTEMPT_MAX_CAP_MS = 120_000L
        /** CR7-03: first driver in Preferred with fallback stays 30 s unchanged. */
        const val PREFERRED_FALLBACK_FIRST_TIMEOUT_MS = 30_000L
        /** CR7-03: per-try timeout for recovery after an unplanned drop (30 s, max 3 tries, 120 s total). */
        const val RECOVERY_ATTEMPT_TIMEOUT_MS = 30_000L
        const val BLUETOOTH_READY_POLL_MS = 2_000L
        internal const val STABILITY_TIMER_MARGIN_MS = 250L
        internal const val PERSIST_EXIT_WAIT_MS = 2_000L
        private const val MAX_COMMIT_RETRIES = 4

        private fun isOnMainThread(): Boolean =
            runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)

        private fun readBootCount(context: Context): Int = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                AndroidSettings.Global.getInt(context.contentResolver, AndroidSettings.Global.BOOT_COUNT, 0)
            } else 0
        } catch (_: Exception) {
            0
        }

        private fun isKswDevice(context: Context): Boolean =
            Build.DISPLAY.orEmpty().contains("ksw", ignoreCase = true) ||
                runCatching { KswCarPlay.available(context) }.getOrDefault(false)

        /**
         * Non-blocking tri-state call read (R11 / R4-04): NEVER invokes synchronous `wits_pms`
         * Binder IPC on the caller's thread or under `coordinatorLock`. Returns `null`
         * (unavailable/stale -> conservative block) on exception, missing `KswCallCover.CALLING`
         * on a KSW unit, or `UNKNOWN_OR_STALE` vendor call status.
         */
        internal fun readUnitCallActive(context: Context, isKsw: Boolean = isKswDevice(context)): Boolean? =
            when (com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache.readCalling(context.contentResolver)) {
                com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache.CallingRead.ACTIVE -> true
                com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache.CallingRead.CLEAR -> {
                    when (KswStatus.vendorCallState(requireWhenAbsent = isKsw || KswStatus.isVendorCallStatusRequired())) {
                        KswStatus.VendorCallState.ACTIVE -> true
                        KswStatus.VendorCallState.CLEAR -> false
                        KswStatus.VendorCallState.UNKNOWN_OR_STALE -> null
                    }
                }
                com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache.CallingRead.NOT_FOUND -> {
                    if (isKsw) {
                        null
                    } else {
                        when (KswStatus.vendorCallState(requireWhenAbsent = false)) {
                            KswStatus.VendorCallState.ACTIVE -> true
                            KswStatus.VendorCallState.CLEAR -> false
                            KswStatus.VendorCallState.UNKNOWN_OR_STALE -> null
                        }
                    }
                }
                com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache.CallingRead.UNAVAILABLE -> null
            }
    }
}

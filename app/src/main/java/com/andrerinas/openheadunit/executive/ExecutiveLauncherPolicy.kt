// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import com.andrerinas.openheadunit.connection.wifi.MacAddressPolicy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance

/**
 * Pure, deterministic multi-driver connection and admission state machine for the Executive launcher.
 *
 * Closes all six independently reproduced policy counterexamples (C1–C6) and R7–R14 invariants:
 * - C1 (R8): Same-token reservation repeat and commit validate compatible authoritative provenance &
 *   identity; contradiction invalidates & clears the reservation with zero Last write.
 * - C2 (R8): Manual tap while a passive reservation is active retires that reservation first via
 *   [RetiringOperation] before starting the manually tapped driver.
 * - C3 (R7): Internal timeout/supersession never arms deliberate-exit hold; only real user exit does.
 * - C4 (R10): Same-boot process recreation restores durable [manualHold], wakeGeneration, and finite
 *   auto/fallback/recovery budgets even when in-memory wake counter resets to 0.
 * - C5 (R10): Saving connection settings (e.g. switching to MANUAL or changing preferred) cancels
 *   any queued automatic fallback on [retiringOperation] that is no longer authorized.
 * - C6 (R9): Strict `LAST_CONNECTED` validates BOTH `lastConnectedProfileId` AND
 *   `lastConnectedAnchorAddress`; re-anchoring a tile to a different phone invalidates Last.
 */
class ExecutiveLauncherPolicy(
    initialConfig: ExecutiveConfig = ExecutiveConfig(),
    initialEpoch: LifecycleEpoch = LifecycleEpoch(bootCount = 0, wakeGeneration = 0L),
    private val featureEnabledProvider: () -> Boolean = { true },
    private val capabilityNotes: Map<ConnectionMode, CapabilitySupport> = DEFAULT_KSW_CAPABILITIES,
) {
    sealed class Effect {
        data class StartConnect(val attempt: ActiveAttempt, val profile: DriverProfile) : Effect()
        /** CR7-09: manual tap on the already-connected tile raises live projection (automatic=false, no dial). */
        data class RaiseLiveProjection(val protocol: ProjectionProtocol) : Effect()
        data class ScheduleRecovery(
            val generation: Long,
            val profileId: String,
            val protocol: ProjectionProtocol,
            val delayMs: Long,
            val attemptNumber: Int,
            val maxAttempts: Int,
        ) : Effect()
        data class RetireAttemptCall(
            val attemptId: Long,
            val protocol: ProjectionProtocol,
            val targetAddress: String? = null,
        ) : Effect()
        data class TearDownAttempt(
            val operationId: Long,
            val attemptId: Long,
            val profileId: String,
            val protocol: ProjectionProtocol,
            val reason: DisconnectReason,
            val targetAddress: String? = null,
        ) : Effect()
        data class TearDownReservation(
            val operationId: Long,
            val reservationId: Long,
            val transportToken: String,
            val protocol: ProjectionProtocol,
            val reason: DisconnectReason,
        ) : Effect()
        data class TearDownSession(
            val operationId: Long,
            val sessionToken: Long,
            val protocol: ProjectionProtocol,
            val reason: DisconnectReason,
            val transportToken: String? = null,
        ) : Effect()
        data class PersistConfig(val config: ExecutiveConfig) : Effect()
        data class CleanupUnreferencedPhoto(val fileName: String) : Effect()
    }

    enum class AdmissionDecision {
        ALLOW,
        BYPASS_FEATURE_DISABLED,
        REJECT_MANUAL_HOLD,
        REJECT_CALL_ACTIVE_OR_UNKNOWN,
        REJECT_SESSION_ACTIVE,
        REJECT_RESERVATION_BUSY,
        REJECT_RETIRING,
        REJECT_RECOVERY_PENDING,
        REJECT_UNVERIFIED_IDENTITY,
        REJECT_WRONG_TARGET,
        REJECT_UNENROLLED_PEER,
        REJECT_MODE_MANUAL,
    }

    data class PolicyOutput(
        val snapshot: LauncherSnapshot,
        val effects: List<Effect> = emptyList(),
    )

    data class ReservationResult(
        val decision: AdmissionDecision,
        val reservation: AdmissionReservation?,
        val snapshot: LauncherSnapshot,
        val effects: List<Effect> = emptyList(),
    )

    data class RemovalResult(
        val allowed: Boolean,
        val errorMessage: String?,
        val output: PolicyOutput,
    )

    private var config: ExecutiveConfig = sanitizeConfigReferences(initialConfig)

    // R10 / C4: On same-boot process recreation, restore stored wakeGeneration, manualHold, and finite budgets!
    private var epoch: LifecycleEpoch
    private var manualHold: Boolean
    /** CR7-10: typed hold reason in memory; unknown legacy strings map to [HoldReason.UNKNOWN] (neutral). */
    private var holdReasonType: HoldReason? = null
    private var holdReasonRawText: String? = null

    private val holdReason: String?
        get() = holdReasonRawText ?: holdReasonType?.legacyText?.takeIf { it.isNotEmpty() }

    private fun setHoldReason(reason: HoldReason) {
        holdReasonType = reason
        holdReasonRawText = reason.legacyText.takeIf { it.isNotEmpty() }
    }

    private fun setHoldReasonFromLegacy(raw: String?) {
        val clean = raw?.takeIf { it.isNotBlank() }
        holdReasonType = HoldReason.fromLegacyText(clean)
        holdReasonRawText = clean
    }

    private fun clearHoldReason() {
        holdReasonType = null
        holdReasonRawText = null
    }
    private var autoEvaluatedForEpoch: LifecycleEpoch?
    private var fallbackUsedInEpoch: Boolean
    private var fallbackExhaustedInEpoch: Boolean
    private var transientRecoveriesUsed: Int
    private var activeCallDeferralsUsed: Int = 0
    private var pendingRecoveryProfileId: String? = null
    private var pendingRecoveryGeneration: Long = 0L
    private var pendingRecoveryDueAtMs: Long = 0L
    /** CR7-03: elapsedRealtime start of the current unplanned-drop recovery episode (0 when inactive). */
    @Volatile internal var recoveryEpisodeStartedAtMs: Long = 0L
        private set
    private var bluetoothReadyAndroidMac: String? = null
    private var bluetoothReadyIphoneMac: String? = null

    private var activeAttempt: ActiveAttempt? = null
    private var activeReservation: AdmissionReservation? = null
    private var retiringOperation: RetiringOperation? = null
    private var committedSession: CommittedSession? = null
    private var errorByProfile: MutableMap<String, String> = LinkedHashMap()
    private var footerTone: FooterTone = FooterTone.NORMAL
    private var footerMessage: String = "Select a driver to connect"
    private var nextAttemptId: Long = 0L
    private var nextReservationId: Long = 0L
    private var nextOperationId: Long = 0L
    private var nextSessionToken: Long = 0L

    init {
        val persisted = config.holdState
        val sameBootNotNewerWake = initialEpoch.bootCount == persisted.holdBootCount &&
            initialEpoch.wakeGeneration <= persisted.holdWakeGeneration
        epoch = if (sameBootNotNewerWake && persisted.holdWakeGeneration > initialEpoch.wakeGeneration) {
            LifecycleEpoch(initialEpoch.bootCount, persisted.holdWakeGeneration)
        } else {
            initialEpoch
        }
        manualHold = persisted.manualHold && sameBootNotNewerWake
        if (manualHold) {
            setHoldReasonFromLegacy(persisted.holdReason)
        } else {
            holdReasonType = null
            holdReasonRawText = null
        }
        autoEvaluatedForEpoch = if (persisted.autoEvaluatedBootCount == epoch.bootCount &&
            persisted.autoEvaluatedWakeGeneration == epoch.wakeGeneration
        ) {
            epoch
        } else {
            null
        }
        fallbackExhaustedInEpoch = sameBootNotNewerWake && persisted.fallbackExhaustedInEpoch
        fallbackUsedInEpoch = sameBootNotNewerWake && (persisted.fallbackUsedInEpoch || persisted.fallbackExhaustedInEpoch)
        transientRecoveriesUsed = if (sameBootNotNewerWake) {
            maxOf(
                persisted.transientRecoveriesUsed.coerceIn(0, MAX_TRANSIENT_RECOVERIES),
                if (persisted.transientRecoveryUsedInEpisode) MAX_TRANSIENT_RECOVERIES else 0,
            )
        } else {
            0
        }
        refreshDefaultFooterIfIdle()
    }

    @Synchronized fun snapshot(): LauncherSnapshot = buildSnapshot()
    @Synchronized internal fun currentConfig(): ExecutiveConfig = config
    @Synchronized fun currentEpoch(): LifecycleEpoch = epoch
    @Synchronized fun isManualHold(): Boolean = manualHold
    @Synchronized fun currentAttempt(): ActiveAttempt? = activeAttempt
    @Synchronized fun currentReservation(): AdmissionReservation? = activeReservation
    @Synchronized fun currentRetiring(): RetiringOperation? = retiringOperation
    @Synchronized fun currentSession(): CommittedSession? = committedSession
    @Synchronized fun hasUsedTransientRecoveries(): Boolean = transientRecoveriesUsed > 0
    @Synchronized fun transientRecoveryCount(): Int = transientRecoveriesUsed
    @Synchronized fun pendingRecoveryGeneration(): Long? =
        if (pendingRecoveryProfileId != null) pendingRecoveryGeneration else null

    /** Updates live KSW Bluetooth-ready device addresses for truthful tile cues without clearing hold. */
    @Synchronized
    fun onBluetoothReadyChanged(androidAddress: String?, iphoneAddress: String?): PolicyOutput {
        val cleanAndroid = androidAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        val cleanIphone = iphoneAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        bluetoothReadyAndroidMac = cleanAndroid
        bluetoothReadyIphoneMac = cleanIphone
        return PolicyOutput(buildSnapshot())
    }

    @Synchronized
    fun onConfigLoaded(newConfig: ExecutiveConfig): PolicyOutput {
        // R9 / C6: revalidate Last Connected anchor and Preferred enrolled status whenever config reloads.
        config = sanitizeConfigReferences(newConfig.copy(holdState = currentPersistedHold()))
        val validIds = config.profiles.map { it.id }.toSet()
        errorByProfile.keys.retainAll(validIds)
        refreshDefaultFooterIfIdle()
        return PolicyOutput(buildSnapshot())
    }

    /** Restores full policy state if a durable disk commit fails (R13 / N12). */
    internal data class RollbackCheckpoint(
        val config: ExecutiveConfig,
        val manualHold: Boolean,
        val holdReasonType: HoldReason?,
        val holdReasonRawText: String?,
        val autoEvaluatedForEpoch: LifecycleEpoch?,
        val fallbackUsedInEpoch: Boolean,
        val fallbackExhaustedInEpoch: Boolean,
        val transientRecoveriesUsed: Int,
        val activeCallDeferralsUsed: Int,
        val pendingRecoveryProfileId: String?,
        val pendingRecoveryGeneration: Long,
        val activeAttempt: ActiveAttempt?,
        val activeReservation: AdmissionReservation?,
        val retiringOperation: RetiringOperation?,
        val committedSession: CommittedSession?,
    )

    @Synchronized
    internal fun captureCheckpoint(): RollbackCheckpoint = RollbackCheckpoint(
        config = config,
        manualHold = manualHold,
        holdReasonType = holdReasonType,
        holdReasonRawText = holdReasonRawText,
        autoEvaluatedForEpoch = autoEvaluatedForEpoch,
        fallbackUsedInEpoch = fallbackUsedInEpoch,
        fallbackExhaustedInEpoch = fallbackExhaustedInEpoch,
        transientRecoveriesUsed = transientRecoveriesUsed,
        activeCallDeferralsUsed = activeCallDeferralsUsed,
        pendingRecoveryProfileId = pendingRecoveryProfileId,
        pendingRecoveryGeneration = pendingRecoveryGeneration,
        activeAttempt = activeAttempt,
        activeReservation = activeReservation,
        retiringOperation = retiringOperation,
        committedSession = committedSession,
    )

    @Synchronized
    internal fun restoreCheckpoint(checkpoint: RollbackCheckpoint, errorMessage: String? = null): PolicyOutput {
        config = sanitizeConfigReferences(checkpoint.config)
        manualHold = checkpoint.manualHold
        holdReasonType = checkpoint.holdReasonType
        holdReasonRawText = checkpoint.holdReasonRawText
        autoEvaluatedForEpoch = checkpoint.autoEvaluatedForEpoch
        fallbackUsedInEpoch = checkpoint.fallbackUsedInEpoch
        fallbackExhaustedInEpoch = checkpoint.fallbackExhaustedInEpoch
        transientRecoveriesUsed = checkpoint.transientRecoveriesUsed
        activeCallDeferralsUsed = checkpoint.activeCallDeferralsUsed
        pendingRecoveryProfileId = checkpoint.pendingRecoveryProfileId
        pendingRecoveryGeneration = checkpoint.pendingRecoveryGeneration
        activeAttempt = checkpoint.activeAttempt
        activeReservation = checkpoint.activeReservation
        retiringOperation = checkpoint.retiringOperation
        committedSession = checkpoint.committedSession
        if (errorMessage != null) {
            footerTone = FooterTone.ERROR
            footerMessage = errorMessage
        } else {
            refreshDefaultFooterIfIdle()
        }
        return PolicyOutput(buildSnapshot())
    }

    @Synchronized
    fun rollbackConfig(previousConfig: ExecutiveConfig): PolicyOutput {
        config = sanitizeConfigReferences(previousConfig)
        refreshDefaultFooterIfIdle()
        return PolicyOutput(buildSnapshot())
    }

    /**
     * Reconciles a failed asynchronous configuration write against [lastDurableConfig] WITHOUT
     * clobbering monotonic runtime ownership (`activeAttempt`, `activeReservation`, `retiringOperation`,
     * `committedSession`, `manualHold`, or recovery/fallback fences) that advanced while the write
     * was in flight.
     *
     * If an active attempt or reservation references a profile that no longer exists in
     * [lastDurableConfig] (e.g. a brand-new profile whose creation failed to persist), emits the
     * exact teardown effect(s) so watchdogs and transports retire cleanly.
     */
    @Synchronized
    internal fun reconcileFailedConfigPersist(
        lastDurableConfig: ExecutiveConfig,
        errorMessage: String,
        nowMs: Long,
    ): PolicyOutput {
        config = sanitizeConfigReferences(lastDurableConfig)
        val validProfileIds = config.profiles.map { it.id }.toSet()
        val effects = ArrayList<Effect>()

        val currentAttempt = activeAttempt
        if (currentAttempt != null && currentAttempt.profileId !in validProfileIds) {
            val opId = ++nextOperationId
            activeAttempt = null
            retiringOperation = RetiringOperation(
                operationId = opId,
                protocol = currentAttempt.protocol,
                profileId = currentAttempt.profileId,
                reason = DisconnectReason.FATAL_ERROR,
                attemptId = currentAttempt.attemptId,
            )
            effects += Effect.TearDownAttempt(
                operationId = opId,
                attemptId = currentAttempt.attemptId,
                profileId = currentAttempt.profileId,
                protocol = currentAttempt.protocol,
                reason = DisconnectReason.FATAL_ERROR,
                targetAddress = null,
            )
        }

        val currentReservation = activeReservation
        if (currentReservation != null && currentReservation.profileId !in validProfileIds) {
            val opId = ++nextOperationId
            activeReservation = null
            if (retiringOperation == null) {
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = currentReservation.protocol,
                    profileId = currentReservation.profileId,
                    reason = DisconnectReason.FATAL_ERROR,
                    reservationId = currentReservation.reservationId,
                    transportToken = currentReservation.transportToken,
                )
            }
            effects += Effect.TearDownReservation(
                operationId = opId,
                reservationId = currentReservation.reservationId,
                transportToken = currentReservation.transportToken,
                protocol = currentReservation.protocol,
                reason = DisconnectReason.FATAL_ERROR,
            )
        }

        if (pendingRecoveryProfileId != null && pendingRecoveryProfileId !in validProfileIds) {
            pendingRecoveryProfileId = null
            pendingRecoveryGeneration++
        }

        footerTone = FooterTone.ERROR
        footerMessage = errorMessage
        return PolicyOutput(buildSnapshot(), effects)
    }

    @Synchronized
    fun removalBlockedReason(profileId: String): String? {
        if (activeAttempt?.profileId == profileId ||
            activeReservation?.profileId == profileId ||
            committedSession?.profileId == profileId ||
            retiringOperation?.profileId == profileId ||
            retiringOperation?.pendingStartProfileId == profileId ||
            pendingRecoveryProfileId == profileId
        ) {
            return "End the session or cancel the connection before removing this profile."
        }
        return null
    }

    /**
     * Atomically removes [profileId] if and only if it owns no live/pending/reserved/retiring resources (E13).
     * Clears matching Last Connected and Preferred references without guessing or auto-launching.
     */
    @Synchronized
    fun onRemoveProfile(profileId: String): RemovalResult {
        val blocked = removalBlockedReason(profileId)
        if (blocked != null) {
            footerTone = FooterTone.ERROR
            footerMessage = blocked
            return RemovalResult(false, blocked, PolicyOutput(buildSnapshot()))
        }
        val removed = config.profiles.firstOrNull { it.id == profileId }
            ?: return RemovalResult(false, "Profile not found", PolicyOutput(buildSnapshot()))
        val remaining = config.profiles.filterNot { it.id == profileId }
            .mapIndexed { idx, p -> p.copy(sortOrder = idx) }
        val nextLastId = config.lastConnectedProfileId?.takeIf { it != profileId }
        val updated = config.copy(
            profiles = remaining,
            preferredProfileId = config.preferredProfileId?.takeIf { it != profileId },
            lastConnectedProfileId = nextLastId,
            lastConnectedAnchorAddress = if (nextLastId == null) null else config.lastConnectedAnchorAddress,
            holdState = currentPersistedHold(),
        )
        config = updated
        errorByProfile.remove(profileId)
        refreshDefaultFooterIfIdle()
        val effects = ArrayList<Effect>()
        effects += Effect.PersistConfig(updated)
        val photo = removed.photoFileName
        if (photo != null && remaining.none { it.photoFileName == photo }) {
            effects += Effect.CleanupUnreferencedPhoto(photo)
        }
        return RemovalResult(true, null, PolicyOutput(buildSnapshot(), effects))
    }

    /**
     * Saves connection mode and preferred driver from the native Settings view (R10 / C5 / R14).
     * - Preferred must reference an `ENROLLED` profile (otherwise stays `null`).
     * - Never disconnects an active session or starts an unsolicited attempt.
     * - Cancels any queued automatic fallback on [retiringOperation] if the new mode no longer authorizes it (C5).
     */
    @Synchronized
    fun onSaveConnectionSettings(mode: ConnectionMode, preferredProfileId: String?): PolicyOutput {
        val oldPreferredId = config.preferredProfileId
        val validPreferred = preferredProfileId?.takeIf { id ->
            config.profiles.any { it.id == id && it.enrollmentState == EnrollmentState.ENROLLED }
        }
        config = config.copy(
            mode = mode,
            preferredProfileId = validPreferred,
            holdState = currentPersistedHold(),
        )
        // R10 / C5 / N9 / D6: drop any queued automatic fallback if mode is no longer PREFERRED_WITH_FALLBACK,
        // preferred became null, OR preferred changed to a different driver!
        val retiring = retiringOperation
        if (retiring != null &&
            retiring.pendingStartTrigger != null &&
            retiring.pendingStartTrigger != AttemptTrigger.MANUAL &&
            (mode != ConnectionMode.PREFERRED_WITH_FALLBACK || validPreferred == null || validPreferred != oldPreferredId)
        ) {
            retiringOperation = retiring.copy(pendingStartProfileId = null, pendingStartTrigger = null)
        }
        footerTone = FooterTone.NORMAL
        footerMessage = "Connection mode saved: ${mode.label}"
        return PolicyOutput(buildSnapshot(), listOf(Effect.PersistConfig(config)))
    }

    /**
     * Handles safe runtime toggle of `Settings.executiveLauncherEnabled` (R12 / N11 / D5).
     * - Turning OFF retires BOTH active Executive attempts AND pending passive reservations via
     *   [RetiringOperation], while preserving live user projection and same-epoch finite budgets.
     * - Turning ON reconciles any already-live legacy projection with its exact real transport token
     *   (never an unmapped synthetic key) and without mutating Last Connected.
     */
    @Synchronized
    fun onFeatureEnabledChanged(
        enabled: Boolean,
        nowMs: Long,
        existingLiveProtocol: ProjectionProtocol? = null,
        existingLiveAddress: String? = null,
        existingLiveTransportToken: String? = null,
        existingLiveProfileId: String? = null,
    ): PolicyOutput {
        val effects = ArrayList<Effect>()
        if (!enabled) {
            clearPendingRecovery()
            val att = activeAttempt
            val res = activeReservation
            activeAttempt = null
            activeReservation = null
            committedSession = null
            when {
                att != null -> {
                    val opId = ++nextOperationId
                    val targetMac = config.profiles.firstOrNull { it.id == att.profileId }?.bluetoothAddress
                    retiringOperation = RetiringOperation(
                        operationId = opId,
                        protocol = att.protocol,
                        profileId = att.profileId,
                        reason = DisconnectReason.USER_CANCEL,
                        attemptId = att.attemptId,
                        reservationId = res?.reservationId,
                        transportToken = res?.transportToken,
                        targetAddress = targetMac,
                    )
                    effects += Effect.TearDownAttempt(opId, att.attemptId, att.profileId, att.protocol, DisconnectReason.USER_CANCEL, targetMac)
                }
                res != null -> {
                    // N11 / D5: passive reservation must also be retired cleanly on disable!
                    val opId = ++nextOperationId
                    retiringOperation = RetiringOperation(
                        operationId = opId,
                        protocol = res.protocol,
                        profileId = res.profileId,
                        reason = DisconnectReason.USER_CANCEL,
                        reservationId = res.reservationId,
                        transportToken = res.transportToken,
                    )
                    effects += Effect.TearDownReservation(opId, res.reservationId, res.transportToken, res.protocol, DisconnectReason.USER_CANCEL)
                }
                else -> {
                    retiringOperation = retiringOperation?.copy(pendingStartProfileId = null, pendingStartTrigger = null)
                }
            }
            return PolicyOutput(buildSnapshot(), effects)
        }
        // Enabling: if a legacy projection is already live, bind it with its real transport token & matched profile fence.
        if (existingLiveProtocol != null && committedSession == null) {
            val token = ++nextSessionToken
            val cleanMac = existingLiveAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
            val matchedProfileId = existingLiveProfileId ?: cleanMac?.let { mac ->
                config.profiles.firstOrNull { it.protocol == existingLiveProtocol && it.bluetoothAddress == mac }?.id
            }
            committedSession = CommittedSession(
                sessionToken = token,
                reservationId = 0L,
                transportToken = existingLiveTransportToken ?: "legacy:$token",
                profileId = matchedProfileId,
                protocol = existingLiveProtocol,
                verifiedAddress = cleanMac,
                provenance = if (cleanMac != null) IdentityProvenance.CORROBORATED_MODULE_LEASE else IdentityProvenance.UNKNOWN,
                connectedAtMs = nowMs,
                externalLegacy = true,
            )
            footerTone = FooterTone.CONNECTED
            footerMessage = "Active ${existingLiveProtocol.displayName} session in progress"
        } else {
            refreshDefaultFooterIfIdle()
        }
        return PolicyOutput(buildSnapshot(), effects)
    }

    /** Clears transient service-owned state only after the retiring service has closed its transports. */
    @Synchronized
    fun onServiceRetired(): PolicyOutput {
        clearPendingRecovery()
        activeAttempt = null
        activeReservation = null
        committedSession = null
        retiringOperation = null
        refreshDefaultFooterIfIdle()
        return PolicyOutput(buildSnapshot())
    }

    /** Advances head-unit lifecycle epoch on genuine boot/wake increment; clears hold & finite budgets. */
    @Synchronized
    fun onLifecycleEpoch(
        newEpoch: LifecycleEpoch,
        nowMs: Long,
        activeCallOnUnit: Boolean? = false,
        evaluateAuto: Boolean = true,
    ): PolicyOutput {
        val advanced = newEpoch.bootCount > epoch.bootCount ||
            (newEpoch.bootCount == epoch.bootCount && newEpoch.wakeGeneration > epoch.wakeGeneration)
        if (!advanced) {
            return PolicyOutput(buildSnapshot())
        }
        epoch = newEpoch
        manualHold = false
        clearHoldReason()
        autoEvaluatedForEpoch = null
        fallbackUsedInEpoch = false
        fallbackExhaustedInEpoch = false
        transientRecoveriesUsed = 0
        clearPendingRecovery()
        errorByProfile.clear()
        val extraEffects = ArrayList<Effect>()
        val waiting = activeAttempt
        if (waiting != null && waiting.silentWait) {
            // CR7-06 (#30): car start ends an active silent wait cleanly before new-epoch auto-start.
            val res = activeReservation
            activeAttempt = null
            activeReservation = null
            val opId = ++nextOperationId
            val targetMac = config.profiles.firstOrNull { it.id == waiting.profileId }?.bluetoothAddress
            retiringOperation = RetiringOperation(
                operationId = opId,
                protocol = waiting.protocol,
                profileId = waiting.profileId,
                reason = DisconnectReason.POWER_OR_SETTINGS_RESTART,
                attemptId = waiting.attemptId,
                reservationId = res?.reservationId,
                transportToken = res?.transportToken,
                targetAddress = targetMac,
            )
            extraEffects += Effect.TearDownAttempt(
                opId,
                waiting.attemptId,
                waiting.profileId,
                waiting.protocol,
                DisconnectReason.POWER_OR_SETTINGS_RESTART,
                targetMac,
            )
        }
        val auto = if (evaluateAuto && retiringOperation == null) evaluateAutoStart(nowMs, activeCallOnUnit) else PolicyOutput(buildSnapshot())
        val persist = persistHoldEffect()
        val combinedEffects = buildList {
            if (auto.effects.none { it is Effect.PersistConfig }) add(persist)
            addAll(extraEffects)
            addAll(auto.effects)
        }
        return PolicyOutput(auto.snapshot, combinedEffects)
    }

    /** True while this lifecycle epoch still needs initial auto-connect evaluation when idle (CR1-05, CR5-02). */
    @Synchronized
    fun needsAutoEvaluation(): Boolean =
        featureEnabledProvider() &&
            autoEvaluatedForEpoch != epoch &&
            !manualHold &&
            committedSession == null &&
            activeAttempt == null &&
            retiringOperation == null &&
            activeReservation == null &&
            pendingRecoveryProfileId == null

    /** Human-readable reason why [evaluateAutoStart] would currently skip, or null if eligible (CR1-05 / H-7 / CR5-02). */
    @Synchronized
    fun autoStartSkipReason(activeCallOnUnit: Boolean?): String? = when {
        !featureEnabledProvider() -> "executive launcher disabled"
        autoEvaluatedForEpoch == epoch -> "epoch already evaluated"
        manualHold -> "manual hold active (${holdReason ?: "held"})"
        committedSession != null -> "projection session already live"
        activeAttempt != null -> "attempt already active"
        retiringOperation != null -> "teardown in progress"
        activeReservation != null -> "admission reservation active"
        pendingRecoveryProfileId != null -> "reconnect pending for the current driver"
        activeCallOnUnit == true -> "active call on head unit"
        activeCallOnUnit == null -> "call status unavailable"
        resolveAutoTarget() == null -> "no auto-connect target for mode ${config.mode}"
        else -> null
    }

    private fun isSilentWaitExpiredLocked(attempt: ActiveAttempt?, nowMs: Long): Boolean =
        attempt != null && attempt.silentWait && attempt.silentWaitExpiresAtMs != null && nowMs >= attempt.silentWaitExpiresAtMs

    /** CR7-06: expires a silent wait whose elapsedRealtime deadline passed (including across deep sleep). */
    @Synchronized
    fun expireSilentWaitIfDue(nowMs: Long): PolicyOutput {
        val current = activeAttempt
        if (!isSilentWaitExpiredLocked(current, nowMs) || current == null) {
            return PolicyOutput(buildSnapshot())
        }
        val res = activeReservation
        activeAttempt = null
        activeReservation = null
        val profile = config.profiles.firstOrNull { it.id == current.profileId }
        val opId = ++nextOperationId
        val targetMac = profile?.bluetoothAddress
        retiringOperation = RetiringOperation(
            operationId = opId,
            protocol = current.protocol,
            profileId = current.profileId,
            reason = DisconnectReason.FATAL_ERROR,
            attemptId = current.attemptId,
            reservationId = res?.reservationId,
            transportToken = res?.transportToken,
            targetAddress = targetMac,
        )
        footerTone = FooterTone.ERROR
        footerMessage = "${profile?.driverName ?: "Device"} unavailable: Timed out"
        return PolicyOutput(
            buildSnapshot(),
            listOf(
                Effect.TearDownAttempt(
                    opId,
                    current.attemptId,
                    current.profileId,
                    current.protocol,
                    DisconnectReason.FATAL_ERROR,
                    targetMac,
                )
            ),
        )
    }

    /** Evaluates initial automatic connection ONCE per genuine lifecycle epoch when enabled and idle (R10, CR5-02). */
    @Synchronized
    fun evaluateAutoStart(nowMs: Long, activeCallOnUnit: Boolean? = false): PolicyOutput {
        if (!featureEnabledProvider()) return PolicyOutput(buildSnapshot())
        if (isSilentWaitExpiredLocked(activeAttempt, nowMs)) {
            return expireSilentWaitIfDue(nowMs)
        }
        if (autoEvaluatedForEpoch == epoch) return PolicyOutput(buildSnapshot())
        if (manualHold || committedSession != null || activeAttempt != null || retiringOperation != null || activeReservation != null || pendingRecoveryProfileId != null) {
            return PolicyOutput(buildSnapshot())
        }
        if (activeCallOnUnit != false) {
            footerTone = FooterTone.BUSY
            footerMessage = if (activeCallOnUnit == true) {
                "Auto-connect paused during active call"
            } else {
                "Auto-connect paused while call status is unavailable"
            }
            return PolicyOutput(buildSnapshot())
        }
        autoEvaluatedForEpoch = epoch
        val target = resolveAutoTarget()
        if (target == null) {
            refreshDefaultFooterIfIdle()
            return PolicyOutput(buildSnapshot())
        }
        val persist = persistHoldEffect()
        val (profile, trigger) = target
        val started = beginAttempt(profile, trigger, nowMs)
        return PolicyOutput(started.snapshot, listOf(persist) + started.effects)
    }

    /**
     * Explicit user tap on a driver tile (R8 / C2).
     * - V1: no mid-projection switch while a session is committed.
     * - If a passive reservation or active attempt for another driver exists, retires it FIRST via
     *   [RetiringOperation] and starts the tapped profile ONLY after `onTeardownCompleted`!
     */
    @Synchronized
    fun onUserTapProfile(
        profileId: String,
        nowMs: Long,
        activeCallOnUnit: Boolean? = false,
    ): PolicyOutput {
        if (!featureEnabledProvider()) return PolicyOutput(buildSnapshot())
        clearPendingRecovery()
        val profile = config.profiles.firstOrNull { it.id == profileId }
            ?: return PolicyOutput(buildSnapshot())
        if (profile.enrollmentState == EnrollmentState.REBIND_REQUIRED) {
            footerTone = FooterTone.ERROR
            footerMessage = "${profile.driverName} needs profile repair before connecting"
            return PolicyOutput(buildSnapshot())
        }
        // CR7-09: tapping the CONNECTED tile raises the live session BEFORE the phone-call check,
        // with automatic = false, for both protocols. It never calls Bluetooth or reconnects.
        val live = committedSession
        if (live != null && live.profileId == profileId) {
            footerTone = FooterTone.CONNECTED
            footerMessage = "Connected to ${profile.driverName}"
            return PolicyOutput(buildSnapshot(), listOf(Effect.RaiseLiveProjection(live.protocol)))
        }
        if (activeCallOnUnit != false) {
            footerTone = FooterTone.ERROR
            footerMessage = if (activeCallOnUnit == true) {
                "Finish the active call before connecting another driver"
            } else {
                "Call status unavailable; try again in a moment"
            }
            return PolicyOutput(buildSnapshot())
        }
        if (live != null) {
            footerTone = FooterTone.NORMAL
            footerMessage = "End the current session before connecting ${profile.driverName}"
            return PolicyOutput(buildSnapshot())
        }
        val current = activeAttempt
        if (current != null && current.profileId == profileId && !current.silentWait) {
            return PolicyOutput(buildSnapshot())
        }
        val existingRetiring = retiringOperation
        if (existingRetiring != null) {
            retiringOperation = existingRetiring.copy(
                pendingStartProfileId = profileId,
                pendingStartTrigger = AttemptTrigger.MANUAL,
            )
            footerTone = FooterTone.BUSY
            footerMessage = "Finishing previous cleanup before connecting ${profile.driverName}…"
            return PolicyOutput(buildSnapshot())
        }

        errorByProfile.remove(profileId)
        transientRecoveriesUsed = 0

        // R8 / C2 / N7 / D1 / D3: handle active reservation cleanly — NEVER drop an expired passive
        // reservation silently without teardown (D1), and NEVER start a duplicate attempt when tapping
        // the already-reserved profile (D3)!
        val res = activeReservation
        if (res != null) {
            val expired = isPassiveReservationExpired(res, nowMs)
            if (expired || res.profileId != profileId) {
                activeReservation = null
                activeAttempt = null
                val opId = ++nextOperationId
                val retireReason = if (expired) DisconnectReason.FATAL_ERROR else DisconnectReason.SUPERSEDED
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = res.protocol,
                    profileId = res.profileId,
                    reason = retireReason,
                    pendingStartProfileId = profileId,
                    pendingStartTrigger = AttemptTrigger.MANUAL,
                    attemptId = current?.attemptId,
                    reservationId = res.reservationId,
                    transportToken = res.transportToken,
                    targetAddress = current?.let { attempt -> config.profiles.firstOrNull { it.id == attempt.profileId }?.bluetoothAddress },
                )
                footerTone = FooterTone.BUSY
                footerMessage = "Retiring incoming connection before connecting ${profile.driverName}…"
                return PolicyOutput(
                    buildSnapshot(),
                    listOf(Effect.TearDownReservation(opId, res.reservationId, res.transportToken, res.protocol, retireReason)),
                )
            }
            // D3: tapping the SAME live non-expired reserved profile is idempotent!
            footerTone = FooterTone.BUSY
            footerMessage = "Connecting to ${profile.driverName}…"
            return PolicyOutput(buildSnapshot())
        }

        if (current != null) {
            activeAttempt = null
            activeReservation = null
            val opId = ++nextOperationId
            val targetMac = config.profiles.firstOrNull { it.id == current.profileId }?.bluetoothAddress
            retiringOperation = RetiringOperation(
                operationId = opId,
                protocol = current.protocol,
                profileId = current.profileId,
                reason = DisconnectReason.SUPERSEDED,
                pendingStartProfileId = profileId,
                pendingStartTrigger = AttemptTrigger.MANUAL,
                attemptId = current.attemptId,
                targetAddress = targetMac,
            )
            footerTone = FooterTone.BUSY
            footerMessage = "Cancelling previous attempt before connecting ${profile.driverName}…"
            return PolicyOutput(
                buildSnapshot(),
                listOf(Effect.TearDownAttempt(opId, current.attemptId, current.profileId, current.protocol, DisconnectReason.SUPERSEDED, targetMac)),
            )
        }
        return beginAttempt(profile, AttemptTrigger.MANUAL, nowMs)
    }

    /** User pressed Cancel during a connection attempt or passive reservation (R7 / R8). */
    data class IgnitionOffResult(
        val output: PolicyOutput,
        val endedDriverProfileId: String?,
    )

    /** CR7-08: only explicit Stop or Cancel blocks short-stop reconnect (never "Connection lost", "Session ended", or "Manual connection failed"). */
    @Synchronized
    fun isUserStoppedOrCancelledHold(): Boolean =
        manualHold && (holdReasonType == HoldReason.DISCONNECTED_BY_USER || holdReasonType == HoldReason.PAUSED_BY_USER)

    /**
     * CR7-08: called once ignition has been off for >= 8 s (O3).
     * Ends any live session, active attempt (including silent wait), active reservation, or pending recovery
     * with [DisconnectReason.POWER_OR_SETTINGS_RESTART] and returns the ended driver profile ID to remember
     * for a short-stop return (or null if nothing was active or user had stopped/cancelled).
     */
    @Synchronized
    fun onIgnitionOffConfirmed(nowMs: Long): IgnitionOffResult {
        val blockedByUserStop = isUserStoppedOrCancelledHold()
        val live = committedSession
        val attempt = activeAttempt
        val res = activeReservation
        val pendingRecId = pendingRecoveryProfileId
        val endedProfileId = when {
            blockedByUserStop -> null
            live != null -> live.profileId
            attempt != null -> attempt.profileId
            res != null -> res.profileId
            pendingRecId != null -> pendingRecId
            else -> null
        }
        val effects = ArrayList<Effect>()
        clearPendingRecovery()
        activeAttempt = null
        activeReservation = null
        when {
            live != null -> {
                committedSession = null
                val opId = ++nextOperationId
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = live.protocol,
                    profileId = live.profileId,
                    reason = DisconnectReason.POWER_OR_SETTINGS_RESTART,
                    sessionToken = live.sessionToken,
                    transportToken = live.transportToken,
                )
                effects += Effect.TearDownSession(
                    opId,
                    live.sessionToken,
                    live.protocol,
                    DisconnectReason.POWER_OR_SETTINGS_RESTART,
                    live.transportToken,
                )
            }
            attempt != null -> {
                val opId = ++nextOperationId
                val targetMac = config.profiles.firstOrNull { it.id == attempt.profileId }?.bluetoothAddress
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = attempt.protocol,
                    profileId = attempt.profileId,
                    reason = DisconnectReason.POWER_OR_SETTINGS_RESTART,
                    attemptId = attempt.attemptId,
                    reservationId = res?.reservationId,
                    transportToken = res?.transportToken,
                    targetAddress = targetMac,
                )
                effects += Effect.TearDownAttempt(
                    opId,
                    attempt.attemptId,
                    attempt.profileId,
                    attempt.protocol,
                    DisconnectReason.POWER_OR_SETTINGS_RESTART,
                    targetMac,
                )
            }
            res != null -> {
                val opId = ++nextOperationId
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = res.protocol,
                    profileId = res.profileId,
                    reason = DisconnectReason.POWER_OR_SETTINGS_RESTART,
                    reservationId = res.reservationId,
                    transportToken = res.transportToken,
                )
                effects += Effect.TearDownReservation(
                    opId,
                    res.reservationId,
                    res.transportToken,
                    res.protocol,
                    DisconnectReason.POWER_OR_SETTINGS_RESTART,
                )
            }
            else -> {
                retiringOperation = retiringOperation?.copy(pendingStartProfileId = null, pendingStartTrigger = null)
            }
        }
        if (endedProfileId != null) {
            footerTone = FooterTone.NORMAL
            footerMessage = "Ignition off · Session paused"
        }
        return IgnitionOffResult(PolicyOutput(buildSnapshot(), effects), endedProfileId)
    }

    /**
     * CR7-08 / O4: called when ignition returns after an 8-60 s short stop.
     * - Manual mode never connects by itself.
     * - Every other mode reconnects the remembered driver (even if another driver is preferred),
     *   ONLY if something was ended at 8 s and user had not pressed Stop or Cancel.
     */
    @Synchronized
    fun onIgnitionShortStopReturn(
        rememberedProfileId: String?,
        nowMs: Long,
        activeCallOnUnit: Boolean? = false,
    ): PolicyOutput {
        if (!featureEnabledProvider()) return PolicyOutput(buildSnapshot())
        if (rememberedProfileId == null || isUserStoppedOrCancelledHold()) {
            return PolicyOutput(buildSnapshot())
        }
        if (config.mode == ConnectionMode.MANUAL) {
            refreshDefaultFooterIfIdle()
            return PolicyOutput(buildSnapshot())
        }
        if (committedSession != null || activeAttempt != null || activeReservation != null) {
            return PolicyOutput(buildSnapshot())
        }
        val existingRetiring = retiringOperation
        if (existingRetiring != null && existingRetiring.reason != DisconnectReason.POWER_OR_SETTINGS_RESTART) {
            return PolicyOutput(buildSnapshot())
        }
        val profile = config.profiles.firstOrNull {
            it.id == rememberedProfileId && it.enrollmentState == EnrollmentState.ENROLLED
        } ?: return PolicyOutput(buildSnapshot())
        if (activeCallOnUnit != false) {
            footerTone = FooterTone.BUSY
            footerMessage = if (activeCallOnUnit == true) {
                "Reconnect paused during active call"
            } else {
                "Reconnect paused while call status is unavailable"
            }
            return PolicyOutput(buildSnapshot())
        }
        manualHold = false
        clearHoldReason()
        clearPendingRecovery()
        errorByProfile.remove(profile.id)
        val persist = persistHoldEffect()
        if (existingRetiring != null) {
            // CR7-08 (#32): deep sleep skipped the 8 s timer so async teardown is still in flight;
            // chain the remembered driver onto retiringOperation so onTeardownCompleted starts it.
            retiringOperation = existingRetiring.copy(
                pendingStartProfileId = profile.id,
                pendingStartTrigger = AttemptTrigger.AUTO_LAST,
            )
            footerTone = FooterTone.BUSY
            footerMessage = "Reconnecting to ${profile.driverName}…"
            return PolicyOutput(buildSnapshot(), listOf(persist))
        }
        val started = beginAttempt(profile, AttemptTrigger.AUTO_LAST, nowMs)
        return PolicyOutput(started.snapshot, listOf(persist) + started.effects)
    }

    @Synchronized
    fun onUserCancel(nowMs: Long): PolicyOutput {
        manualHold = true
        setHoldReason(HoldReason.PAUSED_BY_USER)
        transientRecoveriesUsed = 0
        clearPendingRecovery()
        val effects = ArrayList<Effect>()
        effects += persistHoldEffect()
        val attempt = activeAttempt
        val res = activeReservation
        activeAttempt = null
        activeReservation = null
        when {
            attempt != null -> {
                val opId = ++nextOperationId
                val targetMac = config.profiles.firstOrNull { it.id == attempt.profileId }?.bluetoothAddress
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = attempt.protocol,
                    profileId = attempt.profileId,
                    reason = DisconnectReason.USER_CANCEL,
                    attemptId = attempt.attemptId,
                    reservationId = res?.reservationId,
                    transportToken = res?.transportToken,
                    targetAddress = targetMac,
                )
                effects += Effect.TearDownAttempt(opId, attempt.attemptId, attempt.profileId, attempt.protocol, DisconnectReason.USER_CANCEL, targetMac)
            }
            res != null -> {
                val opId = ++nextOperationId
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = res.protocol,
                    profileId = res.profileId,
                    reason = DisconnectReason.USER_CANCEL,
                    reservationId = res.reservationId,
                    transportToken = res.transportToken,
                )
                effects += Effect.TearDownReservation(opId, res.reservationId, res.transportToken, res.protocol, DisconnectReason.USER_CANCEL)
            }
            else -> {
                retiringOperation = retiringOperation?.copy(pendingStartProfileId = null, pendingStartTrigger = null)
            }
        }
        footerTone = FooterTone.NORMAL
        footerMessage = "Connection cancelled · Auto-connect paused"
        return PolicyOutput(buildSnapshot(), effects)
    }

    /**
     * Explicit passive-reservation watchdog timeout (N7 / D1 / D2): retires the underlying
     * transport reservation cleanly rather than silently clearing state while resources stay live.
     */
    @Synchronized
    fun onReservationTimeout(reservationId: Long, nowMs: Long): PolicyOutput {
        val res = activeReservation ?: return PolicyOutput(buildSnapshot())
        if (res.reservationId != reservationId) return PolicyOutput(buildSnapshot())
        activeReservation = null
        val opId = ++nextOperationId
        retiringOperation = RetiringOperation(
            operationId = opId,
            protocol = res.protocol,
            profileId = res.profileId,
            reason = DisconnectReason.FATAL_ERROR,
            reservationId = res.reservationId,
            transportToken = res.transportToken,
        )
        footerTone = FooterTone.BUSY
        footerMessage = "Incoming connection timed out · cleaning up…"
        return PolicyOutput(
            buildSnapshot(),
            listOf(Effect.TearDownReservation(opId, res.reservationId, res.transportToken, res.protocol, DisconnectReason.FATAL_ERROR)),
        )
    }

    /**
     * User pressed Disconnect (on launcher or projection Stop/Exit).
     * When [emitTeardown] is `false` (already inside the transport's own user-exit handler such as
     * `ACTION_DISCONNECT` or CarPlay `USER_EXIT`), arms durable hold AND preserves a [RetiringOperation]
     * bound to the original session/attempt/reservation owner until physical teardown completes (N6 / D4),
     * WITHOUT emitting a duplicate recursive stop command!
     */
    @Synchronized
    fun onUserDisconnect(nowMs: Long, emitTeardown: Boolean = true): PolicyOutput {
        manualHold = true
        setHoldReason(HoldReason.DISCONNECTED_BY_USER)
        transientRecoveriesUsed = 0
        clearPendingRecovery()
        val effects = ArrayList<Effect>()
        effects += persistHoldEffect()
        val attempt = activeAttempt
        val res = activeReservation
        val session = committedSession
        activeAttempt = null
        activeReservation = null
        committedSession = null
        when {
            session != null -> {
                val opId = ++nextOperationId
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = session.protocol,
                    profileId = session.profileId,
                    reason = DisconnectReason.USER_DISCONNECT,
                    sessionToken = session.sessionToken,
                    transportToken = session.transportToken,
                )
                if (emitTeardown) {
                    effects += Effect.TearDownSession(opId, session.sessionToken, session.protocol, DisconnectReason.USER_DISCONNECT, session.transportToken)
                }
            }
            attempt != null -> {
                val opId = ++nextOperationId
                val targetMac = config.profiles.firstOrNull { it.id == attempt.profileId }?.bluetoothAddress
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = attempt.protocol,
                    profileId = attempt.profileId,
                    reason = DisconnectReason.USER_CANCEL,
                    attemptId = attempt.attemptId,
                    reservationId = res?.reservationId,
                    transportToken = res?.transportToken,
                    targetAddress = targetMac,
                )
                if (emitTeardown) {
                    effects += Effect.TearDownAttempt(opId, attempt.attemptId, attempt.profileId, attempt.protocol, DisconnectReason.USER_CANCEL, targetMac)
                }
            }
            res != null -> {
                val opId = ++nextOperationId
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = res.protocol,
                    profileId = res.profileId,
                    reason = DisconnectReason.USER_CANCEL,
                    reservationId = res.reservationId,
                    transportToken = res.transportToken,
                )
                if (emitTeardown) {
                    effects += Effect.TearDownReservation(opId, res.reservationId, res.transportToken, res.protocol, DisconnectReason.USER_CANCEL)
                }
            }
            else -> {
                retiringOperation = retiringOperation?.copy(pendingStartProfileId = null, pendingStartTrigger = null)
            }
        }
        footerTone = FooterTone.NORMAL
        footerMessage = "Disconnected · Select a driver to reconnect"
        return PolicyOutput(buildSnapshot(), effects)
    }

    @Synchronized
    fun onAttemptStageChanged(attemptId: Long, stageLabel: String): PolicyOutput {
        val current = activeAttempt ?: return PolicyOutput(buildSnapshot())
        if (current.attemptId != attemptId) return PolicyOutput(buildSnapshot())
        activeAttempt = current.copy(stageLabel = stageLabel, tileLabel = stageLabel)
        footerTone = FooterTone.BUSY
        footerMessage = stageLabel
        return PolicyOutput(buildSnapshot())
    }

    /**
     * CR2-03: handles an unstarted transport refusal caused specifically by active (`true`) or
     * unavailable (`null`) call state, branching by trigger so transient boot/road `unknown`
     * reads never silently cancel automatic connection or bypass recovery deferral.
     */
    @Synchronized
    fun onStartRefusedForCallState(
        attemptId: Long,
        activeCallOnUnit: Boolean?,
    ): PolicyOutput {
        val current = activeAttempt ?: return PolicyOutput(buildSnapshot())
        if (current.attemptId != attemptId) return PolicyOutput(buildSnapshot())
        activeAttempt = null
        val isUnknown = activeCallOnUnit == null
        val reason = if (isUnknown) "Call status unavailable" else "Phone call active on head unit"
        return when (current.trigger) {
            AttemptTrigger.AUTO_LAST,
            AttemptTrigger.AUTO_PREFERRED,
            AttemptTrigger.AUTO_FALLBACK,
            AttemptTrigger.AUTO_FIRST_AVAILABLE -> {
                autoEvaluatedForEpoch = null
                footerTone = FooterTone.BUSY
                footerMessage = if (isUnknown) {
                    "Auto-connect paused while call status is unavailable"
                } else {
                    "Auto-connect paused during active call"
                }
                PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
            }
            AttemptTrigger.SAME_PEER_RECOVERY -> {
                val profile = config.profiles.firstOrNull { it.id == current.profileId }
                if (featureEnabledProvider() &&
                    !manualHold &&
                    profile != null &&
                    profile.enrollmentState == EnrollmentState.ENROLLED
                ) {
                    deferTransientRecoveryForCallGuard(
                        profile = profile,
                        unknownCallStatus = isUnknown,
                        consumeRecoveryBudget = false,
                    )
                } else {
                    clearPendingRecovery()
                    manualHold = true
                    setHoldReason(if (isUnknown) HoldReason.CALL_STATUS_UNAVAILABLE else HoldReason.PHONE_CALL_ACTIVE)
                    footerTone = FooterTone.BUSY
                    footerMessage = "$reason · Tap a driver to reconnect"
                    PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
                }
            }
            AttemptTrigger.MANUAL -> {
                errorByProfile[current.profileId] = reason
                footerTone = FooterTone.ERROR
                footerMessage = reason
                PolicyOutput(buildSnapshot())
            }
        }
    }

    /**
     * N10: aborts an attempt that was blocked BEFORE its transport command was ever dispatched
     * (e.g., another projection is live or bridge unavailable), so no disruptive
     * teardown command is sent to unrelated transports.
     */
    @Synchronized
    fun cancelUnstartedAttempt(attemptId: Long, reason: String): PolicyOutput {
        val current = activeAttempt ?: return PolicyOutput(buildSnapshot())
        if (current.attemptId != attemptId) return PolicyOutput(buildSnapshot())
        activeAttempt = null
        errorByProfile[current.profileId] = reason
        footerTone = FooterTone.ERROR
        footerMessage = reason
        return PolicyOutput(buildSnapshot())
    }

    @Synchronized
    fun onAttemptFailed(
        attemptId: Long,
        reason: String,
        nowMs: Long,
        activeCallOnUnit: Boolean? = false,
        isTimeout: Boolean = false,
    ): PolicyOutput {
        val current = activeAttempt ?: return PolicyOutput(buildSnapshot())
        if (current.attemptId != attemptId) return PolicyOutput(buildSnapshot())
        val res = activeReservation
        activeAttempt = null
        activeReservation = null
        val profile = config.profiles.firstOrNull { it.id == current.profileId }
        errorByProfile[current.profileId] = reason

        val effects = ArrayList<Effect>()
        val opId = ++nextOperationId

        if (current.trigger == AttemptTrigger.SAME_PEER_RECOVERY) {
            val targetMac = profile?.bluetoothAddress
            // CR1-07: allow active or unknown call status to complete retirement and enter the
            // bounded 3x5s deferral window in onTeardownCompleted rather than arming permanent hold immediately.
            val canRetry = featureEnabledProvider() &&
                !manualHold &&
                profile != null &&
                profile.enrollmentState == EnrollmentState.ENROLLED &&
                transientRecoveriesUsed < MAX_TRANSIENT_RECOVERIES &&
                (recoveryEpisodeStartedAtMs <= 0L || nowMs - recoveryEpisodeStartedAtMs < RECOVERY_TOTAL_CAP_MS)
            if (canRetry) {
                activeCallDeferralsUsed = 0
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = current.protocol,
                    profileId = current.profileId,
                    reason = DisconnectReason.TRANSIENT_TRANSPORT_LOSS,
                    pendingStartProfileId = current.profileId,
                    pendingStartTrigger = AttemptTrigger.SAME_PEER_RECOVERY,
                    attemptId = current.attemptId,
                    reservationId = res?.reservationId,
                    transportToken = res?.transportToken,
                    targetAddress = targetMac,
                )
                effects += Effect.TearDownAttempt(opId, current.attemptId, current.profileId, current.protocol, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, targetMac)
                footerTone = FooterTone.BUSY
                footerMessage = when (activeCallOnUnit) {
                    true -> "Retiring reconnect while call is active…"
                    null -> "Retiring reconnect while call status is unavailable…"
                    false -> "Retrying ${profile?.driverName ?: "device"} after brief pause…"
                }
                return PolicyOutput(buildSnapshot(), effects)
            }
            clearPendingRecovery()
            manualHold = true
            setHoldReason(HoldReason.RECONNECT_FAILED)
            effects += persistHoldEffect()
            retiringOperation = RetiringOperation(opId, current.protocol, current.profileId, DisconnectReason.FATAL_ERROR, attemptId = current.attemptId, reservationId = res?.reservationId, transportToken = res?.transportToken, targetAddress = targetMac)
            effects += Effect.TearDownAttempt(opId, current.attemptId, current.profileId, current.protocol, DisconnectReason.FATAL_ERROR, targetMac)
            footerTone = FooterTone.ERROR
            footerMessage = "${profile?.driverName ?: "Device"} unavailable: $reason"
            return PolicyOutput(buildSnapshot(), effects)
        }

        if (current.trigger == AttemptTrigger.MANUAL) {
            clearPendingRecovery()
            manualHold = true
            setHoldReason(HoldReason.MANUAL_CONNECTION_FAILED)
            effects += persistHoldEffect()
            val targetMac = profile?.bluetoothAddress
            val mayEnterSilentWait = isTimeout &&
                !current.silentWait &&
                res == null &&
                activeCallOnUnit == false &&
                retiringOperation?.pendingStartTrigger != AttemptTrigger.AUTO_FALLBACK
            if (mayEnterSilentWait) {
                val driverName = profile?.driverName ?: "Device"
                val waitLabel = "Waiting for $driverName's phone"
                val expiresAt = nowMs + MANUAL_SILENT_WAIT_MS
                activeAttempt = current.copy(
                    silentWait = true,
                    silentWaitExpiresAtMs = expiresAt,
                    stageLabel = waitLabel,
                    tileLabel = waitLabel,
                )
                errorByProfile.remove(current.profileId)
                effects += Effect.RetireAttemptCall(current.attemptId, current.protocol, targetMac)
                footerTone = FooterTone.NORMAL
                footerMessage = waitLabel
                return PolicyOutput(buildSnapshot(), effects)
            }
            retiringOperation = RetiringOperation(opId, current.protocol, current.profileId, DisconnectReason.FATAL_ERROR, attemptId = current.attemptId, reservationId = res?.reservationId, transportToken = res?.transportToken, targetAddress = targetMac)
            effects += Effect.TearDownAttempt(opId, current.attemptId, current.profileId, current.protocol, DisconnectReason.FATAL_ERROR, targetMac)
            footerTone = FooterTone.ERROR
            footerMessage = "${profile?.driverName ?: "Device"} unavailable: $reason"
            return PolicyOutput(buildSnapshot(), effects)
        }

        if (current.trigger == AttemptTrigger.AUTO_PREFERRED &&
            config.mode == ConnectionMode.PREFERRED_WITH_FALLBACK &&
            !manualHold &&
            !fallbackUsedInEpoch &&
            activeCallOnUnit == false
        ) {
            val fallback = resolveFallbackProfile(excludingProfileId = current.profileId)
            if (fallback != null) {
                fallbackUsedInEpoch = true
                // N9: persist fallbackUsedInEpoch immediately so same-boot recreation during retirement
                // cannot lose the consumed fallback budget!
                effects += persistHoldEffect()
                val targetMac = profile?.bluetoothAddress
                retiringOperation = RetiringOperation(
                    operationId = opId,
                    protocol = current.protocol,
                    profileId = current.profileId,
                    reason = DisconnectReason.FATAL_ERROR,
                    pendingStartProfileId = fallback.id,
                    pendingStartTrigger = AttemptTrigger.AUTO_FALLBACK,
                    attemptId = current.attemptId,
                    reservationId = res?.reservationId,
                    transportToken = res?.transportToken,
                    targetAddress = targetMac,
                )
                effects += Effect.TearDownAttempt(opId, current.attemptId, current.profileId, current.protocol, DisconnectReason.FATAL_ERROR, targetMac)
                footerTone = FooterTone.BUSY
                footerMessage = "Retiring ${profile?.driverName ?: "preferred"} before trying fallback…"
                return PolicyOutput(buildSnapshot(), effects)
            }
        }

        val isAutoAttempt = current.trigger == AttemptTrigger.AUTO_LAST ||
            current.trigger == AttemptTrigger.AUTO_PREFERRED ||
            current.trigger == AttemptTrigger.AUTO_FALLBACK ||
            current.trigger == AttemptTrigger.AUTO_FIRST_AVAILABLE
        if (isAutoAttempt && activeCallOnUnit != false) {
            autoEvaluatedForEpoch = null
            effects += persistHoldEffect()
            val targetMac = profile?.bluetoothAddress
            retiringOperation = RetiringOperation(opId, current.protocol, current.profileId, DisconnectReason.FATAL_ERROR, attemptId = current.attemptId, reservationId = res?.reservationId, transportToken = res?.transportToken, targetAddress = targetMac)
            effects += Effect.TearDownAttempt(opId, current.attemptId, current.profileId, current.protocol, DisconnectReason.FATAL_ERROR, targetMac)
            footerTone = FooterTone.BUSY
            footerMessage = if (activeCallOnUnit == null) {
                "Auto-connect paused while call status is unavailable"
            } else {
                "Auto-connect paused during active call"
            }
            return PolicyOutput(buildSnapshot(), effects)
        }

        if (current.trigger == AttemptTrigger.AUTO_FALLBACK || current.trigger == AttemptTrigger.AUTO_PREFERRED) {
            fallbackExhaustedInEpoch = true
            effects += persistHoldEffect()
        }
        val targetMac = profile?.bluetoothAddress
        retiringOperation = RetiringOperation(opId, current.protocol, current.profileId, DisconnectReason.FATAL_ERROR, attemptId = current.attemptId, reservationId = res?.reservationId, transportToken = res?.transportToken, targetAddress = targetMac)
        effects += Effect.TearDownAttempt(opId, current.attemptId, current.profileId, current.protocol, DisconnectReason.FATAL_ERROR, targetMac)
        footerTone = FooterTone.ERROR
        footerMessage = "${profile?.driverName ?: "Device"} did not connect: $reason"
        return PolicyOutput(buildSnapshot(), effects)
    }

    @Synchronized
    fun onTeardownCompleted(
        operationId: Long,
        nowMs: Long,
        activeCallOnUnit: Boolean? = false,
    ): PolicyOutput {
        val retiring = retiringOperation ?: return PolicyOutput(buildSnapshot())
        if (retiring.operationId != operationId) return PolicyOutput(buildSnapshot())
        retiringOperation = null

        val nextProfileId = retiring.pendingStartProfileId
        val nextTrigger = retiring.pendingStartTrigger
        if (nextProfileId != null && nextTrigger != null && featureEnabledProvider()) {
            // R10 / C5 / N9 / D6: re-verify mode & preferred still authorize an automatic fallback!
            if (nextTrigger == AttemptTrigger.AUTO_FALLBACK &&
                (config.mode != ConnectionMode.PREFERRED_WITH_FALLBACK ||
                    config.preferredProfileId == null ||
                    nextProfileId == config.preferredProfileId)
            ) {
                refreshDefaultFooterIfIdle()
                return PolicyOutput(buildSnapshot())
            }
            // R4-06: handle SAME_PEER_RECOVERY before generic active-call return so a call starting or
            // becoming unknown during retirement NEVER silently drops retries without deferral or hold!
            if (nextTrigger == AttemptTrigger.SAME_PEER_RECOVERY) {
                val nextProfile = config.profiles.firstOrNull { it.id == nextProfileId }
                val recoveryEligible = !manualHold &&
                    nextProfile != null &&
                    nextProfile.enrollmentState == EnrollmentState.ENROLLED &&
                    transientRecoveriesUsed < MAX_TRANSIENT_RECOVERIES &&
                    (recoveryEpisodeStartedAtMs <= 0L || nowMs - recoveryEpisodeStartedAtMs < RECOVERY_TOTAL_CAP_MS)
                if (recoveryEligible) {
                    return when (activeCallOnUnit) {
                        false -> scheduleTransientRecovery(nextProfile!!, nowMs)
                        true -> deferTransientRecoveryForCallGuard(nextProfile!!, unknownCallStatus = false)
                        null -> deferTransientRecoveryForCallGuard(nextProfile!!, unknownCallStatus = true)
                    }
                }
                clearPendingRecovery()
                manualHold = true
                setHoldReason(HoldReason.RECONNECT_FAILED)
                footerTone = FooterTone.ERROR
                footerMessage = "Connection lost · Tap a driver to reconnect"
                return PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
            }
            if (activeCallOnUnit != false) {
                if (nextTrigger == AttemptTrigger.AUTO_FALLBACK) {
                    autoEvaluatedForEpoch = null
                    footerTone = FooterTone.BUSY
                    footerMessage = if (activeCallOnUnit == null) {
                        "Auto-connect paused while call status is unavailable"
                    } else {
                        "Auto-connect paused during active call"
                    }
                    return PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
                }
                footerTone = FooterTone.ERROR
                footerMessage = "Paused pending connection while call is active"
                return PolicyOutput(buildSnapshot())
            }
            if (nextTrigger != AttemptTrigger.MANUAL && manualHold) {
                refreshDefaultFooterIfIdle()
                return PolicyOutput(buildSnapshot())
            }
            val nextProfile = config.profiles.firstOrNull { it.id == nextProfileId }
            val eligible = nextProfile != null && when (nextTrigger) {
                AttemptTrigger.MANUAL -> nextProfile.enrollmentState != EnrollmentState.REBIND_REQUIRED
                else -> nextProfile.enrollmentState == EnrollmentState.ENROLLED
            }
            if (eligible) {
                return beginAttempt(nextProfile!!, nextTrigger, nowMs)
            }
        }
        if (retiring.reason == DisconnectReason.POWER_OR_SETTINGS_RESTART && needsAutoEvaluation()) {
            return evaluateAutoStart(nowMs, activeCallOnUnit)
        }
        refreshDefaultFooterIfIdle()
        return PolicyOutput(buildSnapshot())
    }

    /**
     * Atomically reserves the single admission slot (E05 / R8 / C1).
     * - Same-token repeat validates compatible authoritative identity; contradiction invalidates the reservation!
     * - Passive reservations expire after [PASSIVE_RESERVATION_TIMEOUT_MS].
     * - Exhausted `PREFERRED_WITH_FALLBACK` rejects unsolicited late arrivals.
     */
    @Synchronized
    fun tryReserveAdmission(
        transportToken: String,
        protocol: ProjectionProtocol,
        verifiedAddress: String?,
        provenance: IdentityProvenance = if (verifiedAddress != null) IdentityProvenance.CORROBORATED_RFCOMM else IdentityProvenance.UNKNOWN,
        wppDeviceId: String? = null,
        carPlayPairingId: String? = null,
        nowMs: Long = 0L,
        activeCallOnUnit: Boolean? = false,
    ): ReservationResult {
        if (!featureEnabledProvider()) {
            return ReservationResult(AdmissionDecision.BYPASS_FEATURE_DISABLED, null, buildSnapshot())
        }
        if (activeCallOnUnit != false) {
            return ReservationResult(AdmissionDecision.REJECT_CALL_ACTIVE_OR_UNKNOWN, null, buildSnapshot())
        }
        if (retiringOperation != null) {
            return ReservationResult(AdmissionDecision.REJECT_RETIRING, null, buildSnapshot())
        }
        // N7 / D1: if a passive reservation has expired, retire it with TearDownReservation instead of silently dropping it!
        val currentRes = activeReservation
        if (currentRes != null && isPassiveReservationExpired(currentRes, nowMs)) {
            activeReservation = null
            val opId = ++nextOperationId
            retiringOperation = RetiringOperation(
                operationId = opId,
                protocol = currentRes.protocol,
                profileId = currentRes.profileId,
                reason = DisconnectReason.FATAL_ERROR,
                reservationId = currentRes.reservationId,
                transportToken = currentRes.transportToken,
            )
            val td = Effect.TearDownReservation(opId, currentRes.reservationId, currentRes.transportToken, currentRes.protocol, DisconnectReason.FATAL_ERROR)
            return ReservationResult(AdmissionDecision.REJECT_RETIRING, null, buildSnapshot(), listOf(td))
        }

        val cleanWppId = wppDeviceId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanCpId = carPlayPairingId?.trim()?.takeIf { it.isNotEmpty() }
        val canonicalMac = if (provenance.isAuthoritative) {
            verifiedAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        } else {
            null
        }
        val matchedProfile = if (provenance.isAuthoritative) {
            matchEnrolledProfile(protocol, canonicalMac, cleanWppId, cleanCpId)
        } else {
            null
        }

        // R8 / C1 / N7 / D7: idempotent repeat ONLY when new evidence is authoritative, carries consistent
        // MAC and aliases, and has zero cross-profile alias conflict!
        val existingRes = activeReservation
        if (existingRes != null) {
            if (existingRes.transportToken == transportToken && existingRes.protocol == protocol) {
                val existingProfile = existingRes.profileId?.let { id -> config.profiles.firstOrNull { it.id == id } }
                val contradicts = !provenance.isAuthoritative ||
                    (existingRes.verifiedAddress != null && canonicalMac != null && existingRes.verifiedAddress != canonicalMac) ||
                    (verifiedAddress != null && canonicalMac == null) ||
                    (cleanWppId != null && existingRes.wppDeviceId != null && existingRes.wppDeviceId != cleanWppId) ||
                    (cleanCpId != null && existingRes.carPlayPairingId != null && existingRes.carPlayPairingId != cleanCpId) ||
                    (existingProfile != null && cleanWppId != null && existingProfile.wppDeviceId != null && existingProfile.wppDeviceId != cleanWppId) ||
                    (existingProfile != null && cleanCpId != null && existingProfile.carPlayPairingId != null && existingProfile.carPlayPairingId != cleanCpId) ||
                    hasAliasConflict(protocol, canonicalMac ?: existingRes.verifiedAddress, cleanWppId, cleanCpId, existingRes.profileId) ||
                    (existingRes.profileId != null && matchedProfile != null && existingRes.profileId != matchedProfile.id)
                if (contradicts) {
                    val output = rejectOwnedReservation(existingRes)
                    return ReservationResult(AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, null, output.snapshot, output.effects)
                }
                return ReservationResult(AdmissionDecision.ALLOW, existingRes, buildSnapshot())
            }
            return ReservationResult(AdmissionDecision.REJECT_RESERVATION_BUSY, null, buildSnapshot())
        }

        // N7 / D10: same-token repeat on an already-committed session MUST validate matching identity too!
        val live = committedSession
        if (live != null) {
            if (live.transportToken == transportToken && live.protocol == protocol && provenance.isAuthoritative) {
                val sameIdentity = (canonicalMac != null && live.verifiedAddress == canonicalMac) &&
                    (cleanWppId == null || live.wppDeviceId == null || live.wppDeviceId == cleanWppId) &&
                    (cleanCpId == null || live.carPlayPairingId == null || live.carPlayPairingId == cleanCpId) &&
                    !hasAliasConflict(protocol, canonicalMac, cleanWppId, cleanCpId, live.profileId)
                if (sameIdentity) {
                    val res = AdmissionReservation(
                        reservationId = live.reservationId,
                        transportToken = transportToken,
                        protocol = protocol,
                        profileId = live.profileId,
                        verifiedAddress = live.verifiedAddress,
                        provenance = live.provenance,
                        createdAtMs = nowMs,
                        isPassive = false,
                        wppDeviceId = cleanWppId ?: live.wppDeviceId,
                        carPlayPairingId = cleanCpId ?: live.carPlayPairingId,
                    )
                    return ReservationResult(AdmissionDecision.ALLOW, res, buildSnapshot())
                }
            }
            return ReservationResult(AdmissionDecision.REJECT_SESSION_ACTIVE, null, buildSnapshot())
        }

        val attempt = activeAttempt
        if (attempt != null && isSilentWaitExpiredLocked(attempt, nowMs)) {
            val expired = expireSilentWaitIfDue(nowMs)
            return ReservationResult(AdmissionDecision.REJECT_MANUAL_HOLD, null, expired.snapshot, expired.effects)
        }
        if (attempt != null) {
            if (attempt.protocol != protocol) {
                return ReservationResult(AdmissionDecision.REJECT_WRONG_TARGET, null, buildSnapshot())
            }
            val targetProfile = config.profiles.firstOrNull { it.id == attempt.profileId }
                ?: return ReservationResult(AdmissionDecision.REJECT_WRONG_TARGET, null, buildSnapshot())
            if (!provenance.isAuthoritative) {
                return ReservationResult(AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, null, buildSnapshot())
            }
            // N7 / N8 / D9: reject any cross-profile alias conflict BEFORE allowing pending enrollment!
            if (hasAliasConflict(protocol, canonicalMac, cleanWppId, cleanCpId, targetProfile.id)) {
                return ReservationResult(AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, null, buildSnapshot())
            }
            val allowedProfileId: String? = when {
                matchedProfile != null -> if (matchedProfile.id == targetProfile.id) targetProfile.id else null
                attempt.trigger == AttemptTrigger.MANUAL &&
                    targetProfile.enrollmentState == EnrollmentState.PENDING_PAIRING &&
                    canonicalMac != null &&
                    (targetProfile.bluetoothAddress == null || targetProfile.bluetoothAddress == canonicalMac) &&
                    (targetProfile.wppDeviceId == null || targetProfile.wppDeviceId == cleanWppId) &&
                    (targetProfile.carPlayPairingId == null || targetProfile.carPlayPairingId == cleanCpId) &&
                    config.profiles.none { it.id != targetProfile.id && it.protocol == protocol && it.bluetoothAddress == canonicalMac } -> targetProfile.id
                else -> null
            }
            if (allowedProfileId == null) {
                return ReservationResult(AdmissionDecision.REJECT_WRONG_TARGET, null, buildSnapshot())
            }
            val res = AdmissionReservation(
                reservationId = ++nextReservationId,
                transportToken = transportToken,
                protocol = protocol,
                profileId = allowedProfileId,
                verifiedAddress = canonicalMac,
                provenance = provenance,
                createdAtMs = nowMs,
                isPassive = false,
                wppDeviceId = cleanWppId,
                carPlayPairingId = cleanCpId,
            )
            activeReservation = res
            return ReservationResult(AdmissionDecision.ALLOW, res, buildSnapshot())
        }

        // R4-06 / CR7-07: enforce pending-recovery admission fence during backoff (>0ms) and call deferrals,
        // while admitting the exact recovering peer immediately once pendingRecoveryDueAtMs (0ms on try #1) is reached.
        if (pendingRecoveryProfileId != null) {
            if (!manualHold &&
                provenance.isAuthoritative &&
                matchedProfile != null &&
                matchedProfile.id == pendingRecoveryProfileId &&
                matchedProfile.protocol == protocol &&
                nowMs >= pendingRecoveryDueAtMs &&
                !hasAliasConflict(protocol, canonicalMac, cleanWppId, cleanCpId, matchedProfile.id)
            ) {
                pendingRecoveryProfileId = null
                pendingRecoveryDueAtMs = 0L
                val res = AdmissionReservation(
                    reservationId = ++nextReservationId,
                    transportToken = transportToken,
                    protocol = protocol,
                    profileId = matchedProfile.id,
                    verifiedAddress = canonicalMac,
                    provenance = provenance,
                    createdAtMs = nowMs,
                    isPassive = false,
                    wppDeviceId = cleanWppId,
                    carPlayPairingId = cleanCpId,
                )
                activeReservation = res
                return ReservationResult(AdmissionDecision.ALLOW, res, buildSnapshot())
            }
            return ReservationResult(AdmissionDecision.REJECT_RECOVERY_PENDING, null, buildSnapshot())
        }
        if (manualHold) {
            return ReservationResult(AdmissionDecision.REJECT_MANUAL_HOLD, null, buildSnapshot())
        }
        if (!provenance.isAuthoritative) {
            return ReservationResult(AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, null, buildSnapshot())
        }
        if (hasAliasConflict(protocol, canonicalMac, cleanWppId, cleanCpId, matchedProfile?.id)) {
            return ReservationResult(AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, null, buildSnapshot())
        }

        val admitted = when (config.mode) {
            ConnectionMode.MANUAL -> AdmissionDecision.REJECT_MODE_MANUAL
            ConnectionMode.LAST_CONNECTED -> {
                val lastId = config.lastConnectedProfileId
                val expectedAnchor = config.lastConnectedAnchorAddress
                if (matchedProfile != null && lastId != null && expectedAnchor != null &&
                    matchedProfile.id == lastId && matchedProfile.bluetoothAddress == expectedAnchor
                ) {
                    AdmissionDecision.ALLOW
                } else {
                    AdmissionDecision.REJECT_WRONG_TARGET
                }
            }
            ConnectionMode.PREFERRED -> {
                val prefId = config.preferredProfileId
                if (matchedProfile != null && prefId != null && matchedProfile.id == prefId) {
                    AdmissionDecision.ALLOW
                } else {
                    AdmissionDecision.REJECT_WRONG_TARGET
                }
            }
            ConnectionMode.PREFERRED_WITH_FALLBACK -> {
                val prefId = config.preferredProfileId
                when {
                    fallbackExhaustedInEpoch -> AdmissionDecision.REJECT_WRONG_TARGET
                    prefId == null -> AdmissionDecision.REJECT_WRONG_TARGET
                    matchedProfile == null -> AdmissionDecision.REJECT_UNENROLLED_PEER
                    matchedProfile.id == prefId -> AdmissionDecision.ALLOW
                    else -> AdmissionDecision.REJECT_WRONG_TARGET
                }
            }
            ConnectionMode.FIRST_AVAILABLE -> {
                if (matchedProfile != null) AdmissionDecision.ALLOW else AdmissionDecision.REJECT_UNENROLLED_PEER
            }
        }
        if (admitted != AdmissionDecision.ALLOW || matchedProfile == null) {
            return ReservationResult(admitted, null, buildSnapshot())
        }
        val res = AdmissionReservation(
            reservationId = ++nextReservationId,
            transportToken = transportToken,
            protocol = protocol,
            profileId = matchedProfile.id,
            verifiedAddress = canonicalMac,
            provenance = provenance,
            createdAtMs = nowMs,
            isPassive = true,
            wppDeviceId = cleanWppId,
            carPlayPairingId = cleanCpId,
        )
        activeReservation = res
        return ReservationResult(AdmissionDecision.ALLOW, res, buildSnapshot())
    }

    @Synchronized
    fun releaseReservation(reservationId: Long): PolicyOutput {
        if (activeReservation?.reservationId == reservationId) {
            activeReservation = null
        }
        return PolicyOutput(buildSnapshot())
    }

    /** Contradictory identity cannot free a live reservation without actual transport retirement. */
    private fun rejectOwnedReservation(reservation: AdmissionReservation): PolicyOutput {
        val attempt = activeAttempt
        activeAttempt = null
        activeReservation = null
        val operationId = ++nextOperationId
        retiringOperation = RetiringOperation(
            operationId = operationId,
            protocol = reservation.protocol,
            profileId = reservation.profileId,
            reason = DisconnectReason.FATAL_ERROR,
            attemptId = attempt?.attemptId,
            reservationId = reservation.reservationId,
            transportToken = reservation.transportToken,
            targetAddress = attempt?.let { config.profiles.firstOrNull { p -> p.id == it.profileId }?.bluetoothAddress },
        )
        footerTone = FooterTone.ERROR
        footerMessage = "Phone identity could not be verified · cleaning up"
        return PolicyOutput(buildSnapshot(), listOf(
            Effect.TearDownReservation(operationId, reservation.reservationId, reservation.transportToken,
                reservation.protocol, DisconnectReason.FATAL_ERROR)
        ))
    }

    /**
     * Commits a previously reserved admission once projection reaches usable readiness (R8 / C1 / R13).
     * - NEVER falls back to old reservation provenance when caller passes `CONFLICT` or non-authoritative provenance!
     * - Validates reserved MAC, profile anchor, aliases, and call state before committing.
     * - Emits ONE atomic `Effect.PersistConfig` (no duplicate Last write).
     */
    @Synchronized
    fun commitReservation(
        reservationId: Long,
        verifiedAddress: String?,
        provenance: IdentityProvenance = if (verifiedAddress != null) IdentityProvenance.CORROBORATED_RFCOMM else IdentityProvenance.UNKNOWN,
        wppDeviceId: String? = null,
        carPlayPairingId: String? = null,
        nowMs: Long,
        wallClockMs: Long = nowMs,
        activeCallOnUnit: Boolean? = false,
    ): PolicyOutput {
        val res = activeReservation ?: return PolicyOutput(buildSnapshot())
        if (res.reservationId != reservationId || !featureEnabledProvider()) {
            return PolicyOutput(buildSnapshot())
        }
        // N7 / D2: an expired passive reservation MUST NEVER commit — retire it via TearDownReservation!
        if (isPassiveReservationExpired(res, nowMs)) {
            activeReservation = null
            val opId = ++nextOperationId
            retiringOperation = RetiringOperation(
                operationId = opId,
                protocol = res.protocol,
                profileId = res.profileId,
                reason = DisconnectReason.FATAL_ERROR,
                reservationId = res.reservationId,
                transportToken = res.transportToken,
            )
            return PolicyOutput(
                buildSnapshot(),
                listOf(Effect.TearDownReservation(opId, res.reservationId, res.transportToken, res.protocol, DisconnectReason.FATAL_ERROR)),
            )
        }
        // R8 / C1 / N7 / D7: explicitly require authoritative provenance AND explicit non-null verified MAC at commit time!
        if (!provenance.isAuthoritative || !res.provenance.isAuthoritative || activeCallOnUnit != false) {
            return rejectOwnedReservation(res)
        }
        val incomingMac = verifiedAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        if (incomingMac == null) {
            return rejectOwnedReservation(res)
        }
        // Must agree with the reserved MAC if reserved with one.
        if (res.verifiedAddress != null && res.verifiedAddress != incomingMac) {
            return rejectOwnedReservation(res)
        }
        val cleanWppId = wppDeviceId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanCpId = carPlayPairingId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanWppId != null && res.wppDeviceId != null && res.wppDeviceId != cleanWppId) {
            return rejectOwnedReservation(res)
        }
        if (cleanCpId != null && res.carPlayPairingId != null && res.carPlayPairingId != cleanCpId) {
            return rejectOwnedReservation(res)
        }
        val profile = res.profileId?.let { id -> config.profiles.firstOrNull { it.id == id } }
            ?: return rejectOwnedReservation(res)

        if (profile.enrollmentState == EnrollmentState.REBIND_REQUIRED) {
            return rejectOwnedReservation(res)
        }
        if (profile.bluetoothAddress != null && profile.bluetoothAddress != incomingMac) {
            return rejectOwnedReservation(res)
        }
        if (cleanWppId != null && profile.wppDeviceId != null && profile.wppDeviceId != cleanWppId) {
            return rejectOwnedReservation(res)
        }
        if (cleanCpId != null && profile.carPlayPairingId != null && profile.carPlayPairingId != cleanCpId) {
            return rejectOwnedReservation(res)
        }
        // N7 / N8 / D9: reject any cross-profile alias conflict before promoting or committing!
        if (hasAliasConflict(res.protocol, incomingMac, cleanWppId ?: res.wppDeviceId, cleanCpId ?: res.carPlayPairingId, profile.id)) {
            return rejectOwnedReservation(res)
        }

        val isManualCommit = activeAttempt?.trigger == AttemptTrigger.MANUAL
        clearPendingRecovery()
        activeReservation = null
        activeAttempt = null
        manualHold = false
        clearHoldReason()
        if (isManualCommit) {
            transientRecoveriesUsed = 0
        }
        errorByProfile.remove(profile.id)

        val finalWppId = cleanWppId ?: res.wppDeviceId ?: profile.wppDeviceId
        val finalCpId = cleanCpId ?: res.carPlayPairingId ?: profile.carPlayPairingId
        val updatedProfile = if (profile.enrollmentState == EnrollmentState.PENDING_PAIRING) {
            profile.copy(
                bluetoothAddress = incomingMac,
                wppDeviceId = finalWppId,
                carPlayPairingId = finalCpId,
                enrollmentState = EnrollmentState.ENROLLED,
                lastConnectedWallMs = wallClockMs,
            )
        } else {
            profile.copy(
                wppDeviceId = profile.wppDeviceId ?: finalWppId,
                carPlayPairingId = profile.carPlayPairingId ?: finalCpId,
                lastConnectedWallMs = wallClockMs,
            )
        }
        config = config.copy(
            lastConnectedProfileId = updatedProfile.id,
            lastConnectedAnchorAddress = updatedProfile.bluetoothAddress,
            profiles = config.profiles.map { if (it.id == updatedProfile.id) updatedProfile else it },
            holdState = currentPersistedHold(),
        )

        val token = ++nextSessionToken
        committedSession = CommittedSession(
            sessionToken = token,
            reservationId = res.reservationId,
            transportToken = res.transportToken,
            profileId = updatedProfile.id,
            protocol = res.protocol,
            verifiedAddress = incomingMac,
            provenance = provenance,
            connectedAtMs = nowMs,
            externalLegacy = false,
            wppDeviceId = finalWppId,
            carPlayPairingId = finalCpId,
        )
        footerTone = FooterTone.CONNECTED
        footerMessage = "Connected to ${updatedProfile.driverName} (${res.protocol.displayName})"
        // R13: ONE atomic PersistConfig effect containing both profile and lastConnected metadata.
        return PolicyOutput(buildSnapshot(), listOf(Effect.PersistConfig(config)))
    }

    /**
     * Resets the transient road-recovery counter once a recovered session has stayed continuously
     * live for at least [RECOVERY_STABILITY_RESET_MS].
     */
    @Synchronized
    fun onSessionStabilityCheck(sessionToken: Long, nowMs: Long): PolicyOutput {
        val live = committedSession ?: return PolicyOutput(buildSnapshot())
        if (live.sessionToken != sessionToken || transientRecoveriesUsed == 0) {
            return PolicyOutput(buildSnapshot())
        }
        if (live.connectedAtMs > 0L && nowMs >= live.connectedAtMs &&
            nowMs - live.connectedAtMs >= RECOVERY_STABILITY_RESET_MS
        ) {
            transientRecoveriesUsed = 0
            return PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
        }
        return PolicyOutput(buildSnapshot())
    }

    /**
     * Fires a previously scheduled spaced transient-recovery attempt if and only if its generation
     * still matches, no manual hold/session/attempt/retiring state intervened, and call state is false.
     */
    @Synchronized
    fun onScheduledRecoveryDue(
        generation: Long,
        nowMs: Long,
        activeCallOnUnit: Boolean? = false,
    ): PolicyOutput {
        if (!featureEnabledProvider() || manualHold ||
            pendingRecoveryGeneration != generation || pendingRecoveryProfileId == null
        ) {
            return PolicyOutput(buildSnapshot())
        }
        if (committedSession != null || activeAttempt != null || retiringOperation != null || activeReservation != null) {
            clearPendingRecovery()
            return PolicyOutput(buildSnapshot())
        }
        if (recoveryEpisodeStartedAtMs > 0L && nowMs - recoveryEpisodeStartedAtMs >= RECOVERY_TOTAL_CAP_MS) {
            clearPendingRecovery()
            manualHold = true
            setHoldReason(HoldReason.RECONNECT_FAILED)
            footerTone = FooterTone.ERROR
            footerMessage = "Connection lost · Tap a driver to reconnect"
            return PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
        }
        val profileId = pendingRecoveryProfileId
        // CR1-07: both active (true) and unknown (null) call states defer within the bounded 3x5s
        // window (never emitting StartConnect while unknown/active), entering durable manualHold only
        // once all 3 deferrals are exhausted.
        if (activeCallOnUnit != false) {
            val isUnknown = activeCallOnUnit == null
            val profile = profileId?.let { id -> config.profiles.firstOrNull { it.id == id } }
            if (activeCallDeferralsUsed < MAX_ACTIVE_CALL_DEFERRALS &&
                profile != null &&
                profile.enrollmentState == EnrollmentState.ENROLLED
            ) {
                activeCallDeferralsUsed++
                val gen = ++pendingRecoveryGeneration
                footerTone = FooterTone.BUSY
                footerMessage = if (isUnknown) {
                    "Reconnect waiting for call status ($activeCallDeferralsUsed/$MAX_ACTIVE_CALL_DEFERRALS)…"
                } else {
                    "Reconnect waiting for active call to finish ($activeCallDeferralsUsed/$MAX_ACTIVE_CALL_DEFERRALS)…"
                }
                return PolicyOutput(
                    buildSnapshot(),
                    listOf(
                        Effect.ScheduleRecovery(
                            generation = gen,
                            profileId = profile.id,
                            protocol = profile.protocol,
                            delayMs = ACTIVE_CALL_DEFER_MS,
                            attemptNumber = transientRecoveriesUsed,
                            maxAttempts = MAX_TRANSIENT_RECOVERIES,
                        )
                    ),
                )
            }
            clearPendingRecovery()
            manualHold = true
            setHoldReason(if (isUnknown) HoldReason.CALL_STATUS_UNAVAILABLE else HoldReason.RECONNECT_PAUSED_FOR_ACTIVE_CALL)
            footerTone = FooterTone.BUSY
            footerMessage = "$holdReason · Tap a driver to reconnect"
            return PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
        }
        val profile = profileId?.let { id -> config.profiles.firstOrNull { it.id == id } }
        if (profile == null || profile.enrollmentState != EnrollmentState.ENROLLED) {
            clearPendingRecovery()
            manualHold = true
            setHoldReason(HoldReason.CONNECTION_LOST)
            footerTone = FooterTone.ERROR
            footerMessage = "Connection lost · Tap a driver to reconnect"
            return PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
        }
        pendingRecoveryProfileId = null
        return beginAttempt(profile, AttemptTrigger.SAME_PEER_RECOVERY, nowMs)
    }

    private fun scheduleTransientRecovery(profile: DriverProfile, nowMs: Long): PolicyOutput {
        val attemptNumber = transientRecoveriesUsed + 1
        val delayMs = TRANSIENT_RECOVERY_BACKOFF_MS
            .getOrElse(transientRecoveriesUsed) { TRANSIENT_RECOVERY_BACKOFF_MS.last() }
        transientRecoveriesUsed = attemptNumber
        val gen = ++pendingRecoveryGeneration
        pendingRecoveryProfileId = profile.id
        pendingRecoveryDueAtMs = nowMs + delayMs
        footerTone = FooterTone.BUSY
        footerMessage = "Connection lost · Reconnecting to ${profile.driverName} ($attemptNumber/$MAX_TRANSIENT_RECOVERIES)…"
        val persist = persistHoldEffect()
        val schedule = Effect.ScheduleRecovery(
            generation = gen,
            profileId = profile.id,
            protocol = profile.protocol,
            delayMs = delayMs,
            attemptNumber = attemptNumber,
            maxAttempts = MAX_TRANSIENT_RECOVERIES,
        )
        return PolicyOutput(buildSnapshot(), listOf(persist, schedule))
    }

    /**
     * R4-06 / CR1-07: when call status is active (true) or transiently unavailable (null) during
     * transient recovery entry or retirement, retain the pending recovery fence and apply the
     * bounded 3x5s deferral window (never starting a connect while active/unknown) before entering
     * durable manualHold if the window exhausts.
     */
    private fun deferTransientRecoveryForCallGuard(
        profile: DriverProfile,
        unknownCallStatus: Boolean,
        consumeRecoveryBudget: Boolean = true,
    ): PolicyOutput {
        val attemptNumber = if (consumeRecoveryBudget) {
            (transientRecoveriesUsed + 1).also { transientRecoveriesUsed = it }
        } else {
            transientRecoveriesUsed.coerceAtLeast(1)
        }
        pendingRecoveryProfileId = profile.id
        pendingRecoveryDueAtMs = Long.MAX_VALUE
        if (activeCallDeferralsUsed < MAX_ACTIVE_CALL_DEFERRALS) {
            activeCallDeferralsUsed++
            val gen = ++pendingRecoveryGeneration
            footerTone = FooterTone.BUSY
            footerMessage = if (unknownCallStatus) {
                "Reconnect waiting for call status ($activeCallDeferralsUsed/$MAX_ACTIVE_CALL_DEFERRALS)…"
            } else {
                "Reconnect waiting for active call to finish ($activeCallDeferralsUsed/$MAX_ACTIVE_CALL_DEFERRALS)…"
            }
            val persist = persistHoldEffect()
            val schedule = Effect.ScheduleRecovery(
                generation = gen,
                profileId = profile.id,
                protocol = profile.protocol,
                delayMs = ACTIVE_CALL_DEFER_MS,
                attemptNumber = attemptNumber,
                maxAttempts = MAX_TRANSIENT_RECOVERIES,
            )
            return PolicyOutput(buildSnapshot(), listOf(persist, schedule))
        }
        clearPendingRecovery()
        manualHold = true
        setHoldReason(if (unknownCallStatus) HoldReason.CALL_STATUS_UNAVAILABLE else HoldReason.RECONNECT_PAUSED_FOR_ACTIVE_CALL)
        footerTone = FooterTone.BUSY
        footerMessage = "$holdReason · Tap a driver to reconnect"
        return PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
    }

    private fun clearPendingRecovery() {
        activeCallDeferralsUsed = 0
        pendingRecoveryProfileId = null
        pendingRecoveryDueAtMs = 0L
        pendingRecoveryGeneration++
        recoveryEpisodeStartedAtMs = 0L
    }

    @Synchronized
    fun onSessionEnded(
        sessionToken: Long,
        reason: DisconnectReason,
        nowMs: Long,
        activeCallOnUnit: Boolean? = false,
    ): PolicyOutput {
        // N6 / D4: if this sessionToken belongs to an external-exit RetiringOperation, physical
        // termination completes that retirement cleanly (unlocking tile deletion and any queued tap)!
        val retiring = retiringOperation
        if (retiring != null && retiring.sessionToken == sessionToken) {
            return onTeardownCompleted(retiring.operationId, nowMs, activeCallOnUnit)
        }
        val live = committedSession ?: return PolicyOutput(buildSnapshot())
        if (live.sessionToken != sessionToken) return PolicyOutput(buildSnapshot())
        committedSession = null
        if (live.externalLegacy) {
            refreshDefaultFooterIfIdle()
            return PolicyOutput(buildSnapshot())
        }

        return when (reason) {
            DisconnectReason.USER_DISCONNECT, DisconnectReason.USER_CANCEL -> {
                manualHold = true
                setHoldReason(HoldReason.DISCONNECTED_BY_USER)
                footerTone = FooterTone.NORMAL
                footerMessage = "Disconnected · Select a driver to reconnect"
                PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
            }
            DisconnectReason.SUPERSEDED -> PolicyOutput(buildSnapshot())
            DisconnectReason.POWER_OR_SETTINGS_RESTART -> {
                footerTone = FooterTone.NORMAL
                footerMessage = "Session paused for restart"
                PolicyOutput(buildSnapshot())
            }
            DisconnectReason.TRANSIENT_TRANSPORT_LOSS -> {
                if (live.connectedAtMs > 0L && nowMs >= live.connectedAtMs &&
                    nowMs - live.connectedAtMs >= RECOVERY_STABILITY_RESET_MS
                ) {
                    transientRecoveriesUsed = 0
                }
                val profile = live.profileId?.let { id -> config.profiles.firstOrNull { it.id == id } }
                val recoveryEligible = featureEnabledProvider() &&
                    !manualHold &&
                    profile != null &&
                    profile.enrollmentState == EnrollmentState.ENROLLED &&
                    transientRecoveriesUsed < MAX_TRANSIENT_RECOVERIES &&
                    (recoveryEpisodeStartedAtMs <= 0L || nowMs - recoveryEpisodeStartedAtMs < RECOVERY_TOTAL_CAP_MS)
                when {
                    recoveryEligible && activeCallOnUnit == false -> {
                        if (recoveryEpisodeStartedAtMs <= 0L) recoveryEpisodeStartedAtMs = nowMs
                        scheduleTransientRecovery(profile!!, nowMs)
                    }
                    recoveryEligible && activeCallOnUnit != false -> {
                        if (recoveryEpisodeStartedAtMs <= 0L) recoveryEpisodeStartedAtMs = nowMs
                        deferTransientRecoveryForCallGuard(profile!!, unknownCallStatus = activeCallOnUnit == null)
                    }
                    else -> {
                        clearPendingRecovery()
                        manualHold = true
                        setHoldReason(HoldReason.CONNECTION_LOST)
                        footerTone = FooterTone.ERROR
                        footerMessage = "Connection lost · Tap a driver to reconnect"
                        PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
                    }
                }
            }
            DisconnectReason.REMOTE_END_UNCLASSIFIED, DisconnectReason.FATAL_ERROR -> {
                manualHold = true
                setHoldReason(HoldReason.SESSION_ENDED)
                footerTone = FooterTone.NORMAL
                footerMessage = "Session ended · Select a driver to reconnect"
                PolicyOutput(buildSnapshot(), listOf(persistHoldEffect()))
            }
        }
    }

    @Synchronized
    fun shouldSuppressBackgroundAutoCallback(): Boolean {
        if (!featureEnabledProvider()) return false
        return shouldSuppressBackgroundAutoCallbackIgnoringFeatureFlag()
    }

    /** Policy suppression state independent of [featureEnabledProvider], for lock-free volatile caching. */
    @Synchronized
    internal fun shouldSuppressBackgroundAutoCallbackIgnoringFeatureFlag(): Boolean {
        if (committedSession != null || retiringOperation != null) return true
        // Executive owns targeted dialing directly via kswCallBack.callAddress(...) (buttonCalls,
        // which bypasses host.stopped()). While an Executive attempt or reservation is active,
        // suppress background KswCallBack auto-restart (AndroidAutoDownPolicy / CallBackPolicy /
        // OtherPhonePolicy) so it never tears down an active CarPlay bring-up or races AA dialing.
        if (activeAttempt != null || activeReservation != null) return true
        if (pendingRecoveryProfileId != null) return true
        if (manualHold) return true
        if (config.mode == ConnectionMode.PREFERRED_WITH_FALLBACK && fallbackExhaustedInEpoch) return true
        return config.mode == ConnectionMode.MANUAL
    }

    private fun isPassiveReservationExpired(res: AdmissionReservation, nowMs: Long): Boolean =
        res.isPassive && nowMs > res.createdAtMs && nowMs - res.createdAtMs >= PASSIVE_RESERVATION_TIMEOUT_MS

    private fun hasAliasConflict(
        protocol: ProjectionProtocol,
        canonicalMac: String?,
        wppDeviceId: String?,
        carPlayPairingId: String?,
        targetProfileId: String?,
    ): Boolean {
        for (p in config.profiles) {
            if (p.protocol != protocol) continue
            val isTarget = targetProfileId != null && p.id == targetProfileId
            if (isTarget) {
                if (canonicalMac != null && p.bluetoothAddress != null && p.bluetoothAddress != canonicalMac) return true
                if (wppDeviceId != null && p.wppDeviceId != null && p.wppDeviceId != wppDeviceId) return true
                if (carPlayPairingId != null && p.carPlayPairingId != null && p.carPlayPairingId != carPlayPairingId) return true
            } else {
                if (wppDeviceId != null && p.wppDeviceId == wppDeviceId) return true
                if (carPlayPairingId != null && p.carPlayPairingId == carPlayPairingId) return true
            }
        }
        return false
    }

    private fun sanitizeConfigReferences(cfg: ExecutiveConfig): ExecutiveConfig {
        val enrolledById = cfg.profiles.filter { it.enrollmentState == EnrollmentState.ENROLLED }.associateBy { it.id }
        val validPref = cfg.preferredProfileId?.takeIf { it in enrolledById }
        val lastProfile = cfg.lastConnectedProfileId?.let { enrolledById[it] }
        val anchor = cfg.lastConnectedAnchorAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        // N8 / D8: strict Last Connected requires BOTH an enrolled profile AND a stored matching verified anchor!
        val lastValid = lastProfile != null && anchor != null && lastProfile.bluetoothAddress == anchor
        return cfg.copy(
            preferredProfileId = validPref,
            lastConnectedProfileId = if (lastValid) lastProfile!!.id else null,
            lastConnectedAnchorAddress = if (lastValid) anchor else null,
        )
    }

    private fun currentPersistedHold(): PersistedHoldState = PersistedHoldState(
        manualHold = manualHold,
        holdReason = holdReason,
        holdBootCount = epoch.bootCount,
        holdWakeGeneration = epoch.wakeGeneration,
        autoEvaluatedBootCount = autoEvaluatedForEpoch?.bootCount ?: -1,
        autoEvaluatedWakeGeneration = autoEvaluatedForEpoch?.wakeGeneration ?: -1L,
        fallbackUsedInEpoch = fallbackUsedInEpoch,
        fallbackExhaustedInEpoch = fallbackExhaustedInEpoch,
        transientRecoveryUsedInEpisode = transientRecoveriesUsed >= MAX_TRANSIENT_RECOVERIES,
        transientRecoveriesUsed = transientRecoveriesUsed,
    )

    private fun persistHoldEffect(): Effect.PersistConfig {
        config = config.copy(holdState = currentPersistedHold())
        return Effect.PersistConfig(config)
    }

    private fun resolveAutoTarget(): Pair<DriverProfile, AttemptTrigger>? {
        val enrolled = config.profiles.filter { it.enrollmentState == EnrollmentState.ENROLLED }
        if (enrolled.isEmpty()) return null
        return when (config.mode) {
            ConnectionMode.MANUAL -> null
            // R9 / C6 / N8 / D8: strict Last Connected requires BOTH profileId AND stored matching verified BT anchor!
            ConnectionMode.LAST_CONNECTED -> {
                val lastId = config.lastConnectedProfileId ?: return null
                val expectedAnchor = config.lastConnectedAnchorAddress ?: return null
                val last = enrolled.firstOrNull {
                    it.id == lastId && it.bluetoothAddress == expectedAnchor
                }
                last?.let { it to AttemptTrigger.AUTO_LAST }
            }
            ConnectionMode.PREFERRED -> {
                val pref = config.preferredProfileId?.let { id -> enrolled.firstOrNull { it.id == id } }
                pref?.let { it to AttemptTrigger.AUTO_PREFERRED }
            }
            ConnectionMode.PREFERRED_WITH_FALLBACK -> {
                val prefId = config.preferredProfileId
                if (fallbackUsedInEpoch && !fallbackExhaustedInEpoch && prefId != null) {
                    resolveFallbackProfile(excludingProfileId = prefId)?.let { it to AttemptTrigger.AUTO_FALLBACK }
                } else {
                    prefId?.let { id -> enrolled.firstOrNull { it.id == id } }
                        ?.let { it to AttemptTrigger.AUTO_PREFERRED }
                }
            }
            ConnectionMode.FIRST_AVAILABLE -> null
        }
    }

    private fun resolveFallbackProfile(excludingProfileId: String): DriverProfile? {
        val candidates = config.profiles.filter {
            it.id != excludingProfileId && it.enrollmentState == EnrollmentState.ENROLLED
        }
        if (candidates.isEmpty()) return null
        return config.lastConnectedProfileId
            ?.takeIf { it != excludingProfileId }
            ?.let { id -> candidates.firstOrNull { it.id == id } }
            ?: candidates.first()
    }

    private fun beginAttempt(profile: DriverProfile, trigger: AttemptTrigger, nowMs: Long): PolicyOutput {
        val id = ++nextAttemptId
        val stage = when (trigger) {
            AttemptTrigger.SAME_PEER_RECOVERY -> "Reconnecting to ${profile.driverName}…"
            AttemptTrigger.AUTO_FALLBACK -> "Trying fallback: ${profile.driverName}…"
            else -> "Connecting to ${profile.driverName} (${profile.protocol.displayName})…"
        }
        val attempt = ActiveAttempt(
            attemptId = id,
            profileId = profile.id,
            protocol = profile.protocol,
            trigger = trigger,
            startedAtMs = nowMs,
            stageLabel = stage,
        )
        activeAttempt = attempt
        footerTone = FooterTone.BUSY
        footerMessage = stage
        return PolicyOutput(buildSnapshot(), listOf(Effect.StartConnect(attempt, profile)))
    }

    private fun matchEnrolledProfile(
        protocol: ProjectionProtocol,
        canonicalMac: String?,
        wppDeviceId: String?,
        carPlayPairingId: String?,
    ): DriverProfile? {
        val enrolled = config.profiles.filter {
            it.protocol == protocol && it.enrollmentState == EnrollmentState.ENROLLED
        }
        val byMac = canonicalMac?.let { mac -> enrolled.firstOrNull { it.bluetoothAddress == mac } }
        val byWpp = wppDeviceId?.takeIf { it.isNotBlank() }?.let { id -> enrolled.firstOrNull { it.wppDeviceId == id } }
        val byCp = carPlayPairingId?.takeIf { it.isNotBlank() }?.let { id -> enrolled.firstOrNull { it.carPlayPairingId == id } }

        val matches = listOfNotNull(byMac, byWpp, byCp).distinctBy { it.id }
        if (matches.size > 1) return null
        val matched = matches.singleOrNull() ?: return null

        if (canonicalMac != null && matched.bluetoothAddress != null && matched.bluetoothAddress != canonicalMac) return null
        if (!wppDeviceId.isNullOrBlank() && matched.wppDeviceId != null && matched.wppDeviceId != wppDeviceId) return null
        if (!carPlayPairingId.isNullOrBlank() && matched.carPlayPairingId != null && matched.carPlayPairingId != carPlayPairingId) return null
        return matched
    }

    /** CR7-02: surfaces Bluetooth call enqueue/result status on the active attempt's tile and footer. */
    @Synchronized
    fun onAttemptDialResult(
        attemptId: Long,
        result: com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack.CallAddressResult,
    ): PolicyOutput {
        val current = activeAttempt
        if (current == null || current.attemptId != attemptId) return PolicyOutput(buildSnapshot())
        val isCp = current.protocol == ProjectionProtocol.CARPLAY
        val stage = when (result) {
            com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack.CallAddressResult.QUEUED ->
                if (isCp) "Calling iPhone" else "Calling phone"
            com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack.CallAddressResult.ALREADY_ON_MODULE ->
                if (isCp) "Starting CarPlay" else "Starting Android Auto"
            com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack.CallAddressResult.REFUSED ->
                "Bluetooth call refused"
            com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack.CallAddressResult.BLUETOOTH_OFF ->
                "Unit Bluetooth is off"
        }
        activeAttempt = current.copy(stageLabel = stage, tileLabel = stage)
        footerTone = if (result == com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack.CallAddressResult.REFUSED ||
            result == com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack.CallAddressResult.BLUETOOTH_OFF
        ) {
            FooterTone.ERROR
        } else {
            FooterTone.BUSY
        }
        footerMessage = stage
        return PolicyOutput(buildSnapshot())
    }

    private fun refreshDefaultFooterIfIdle() {
        if (committedSession != null || activeAttempt != null || retiringOperation != null) return
        footerTone = if (manualHold) {
            holdReasonType?.footerTone ?: FooterTone.NORMAL
        } else {
            FooterTone.NORMAL
        }
        val validPref = config.preferredProfileId?.let { id ->
            config.profiles.firstOrNull { it.id == id && it.enrollmentState == EnrollmentState.ENROLLED }
        }
        footerMessage = when {
            config.profiles.isEmpty() -> "Tap + Add device to enroll a driver"
            manualHold -> "${holdReason ?: "Auto-connect paused"} · Select a driver"
            (config.mode == ConnectionMode.PREFERRED || config.mode == ConnectionMode.PREFERRED_WITH_FALLBACK) &&
                validPref == null -> "Choose preferred driver in Connection settings"
            config.mode == ConnectionMode.LAST_CONNECTED && config.lastConnectedProfileId == null ->
                "Select a driver to connect"
            config.mode == ConnectionMode.FIRST_AVAILABLE -> "Listening for first enrolled driver…"
            config.mode == ConnectionMode.MANUAL -> "Select a driver to connect"
            else -> "Ready · ${config.mode.shortLabel}"
        }
    }

    private fun buildSnapshot(): LauncherSnapshot {
        val live = committedSession
        val attempt = activeAttempt
        val retiring = retiringOperation
        val tiles = config.profiles.map { profile ->
            val err = errorByProfile[profile.id]
            val btReady = profile.enrollmentState == EnrollmentState.ENROLLED &&
                profile.bluetoothAddress != null &&
                when (profile.protocol) {
                    ProjectionProtocol.ANDROID_AUTO -> profile.bluetoothAddress == bluetoothReadyAndroidMac
                    ProjectionProtocol.CARPLAY -> profile.bluetoothAddress == bluetoothReadyIphoneMac
                }
            val (status, label, active) = when {
                live != null && live.profileId == profile.id ->
                    Triple(TileStatus.CONNECTED, "Connected", true)
                attempt != null && attempt.profileId == profile.id ->
                    Triple(
                        if (attempt.silentWait) TileStatus.WAITING else TileStatus.CONNECTING,
                        attempt.tileLabel ?: "Connecting…",
                        true,
                    )
                retiring != null && retiring.profileId == profile.id ->
                    Triple(TileStatus.WAITING, "Disconnecting…", false)
                pendingRecoveryProfileId == profile.id && live == null && attempt == null && retiring == null ->
                    Triple(TileStatus.WAITING, "Reconnecting…", true)
                profile.enrollmentState == EnrollmentState.REBIND_REQUIRED ->
                    Triple(TileStatus.ERROR, "Repair needed", false)
                err != null ->
                    Triple(TileStatus.ERROR, err, false)
                profile.enrollmentState == EnrollmentState.PENDING_PAIRING ->
                    Triple(TileStatus.WAITING, "Pending pairing", false)
                btReady ->
                    Triple(TileStatus.WAITING, bluetoothReadyLabelFor(profile.driverName), false)
                !manualHold && config.mode == ConnectionMode.FIRST_AVAILABLE && live == null && attempt == null ->
                    Triple(TileStatus.WAITING, "Listening", false)
                else ->
                    Triple(TileStatus.IDLE, "Enrolled · Tap to connect", false)
            }
            ProfileTileState(
                profile = profile,
                status = status,
                statusLabel = label,
                isActiveTarget = active,
                isPreferred = config.preferredProfileId == profile.id,
            )
        }
        val modeSuffix = when {
            manualHold -> "Paused"
            config.mode == ConnectionMode.MANUAL -> "Manual"
            else -> "Auto"
        }
        return LauncherSnapshot(
            enabled = featureEnabledProvider(),
            mode = config.mode,
            preferredProfileId = config.preferredProfileId,
            lastConnectedProfileId = config.lastConnectedProfileId,
            manualHold = manualHold,
            holdReason = holdReason,
            tiles = tiles,
            activeAttempt = attempt,
            activeReservation = activeReservation,
            retiringOperation = retiring,
            committedSession = live,
            footerTone = footerTone,
            footerMessage = footerMessage,
            canCancel = attempt != null || activeReservation != null || pendingRecoveryProfileId != null,
            canDisconnect = live != null,
            activeModeSummary = "${config.mode.shortLabel} · $modeSuffix",
            capabilityNotes = capabilityNotes,
        )
    }

    companion object {
        const val MAX_TRANSIENT_RECOVERIES = 3
        /** CR7-03: total elapsed cap across a recovery episode after an unplanned drop (120 s). */
        const val RECOVERY_TOTAL_CAP_MS = 120_000L
        /** CR7-06: silent waiting window after a manual 60 s timeout (total 180 s from tap). */
        const val MANUAL_SILENT_WAIT_MS = 120_000L
        const val RECOVERY_STABILITY_RESET_MS = 60_000L
        const val MAX_ACTIVE_CALL_DEFERRALS = 3
        const val ACTIVE_CALL_DEFER_MS = 5_000L
        val TRANSIENT_RECOVERY_BACKOFF_MS: LongArray = longArrayOf(0L, 8_000L, 15_000L)
        /** CR7-07: wait 5 s before dialing Bluetooth on drop recovery if the phone is still listed on Wi-Fi (or unknown). */
        const val RECOVERY_WIFI_GRACE_MS = 5_000L
        const val PASSIVE_RESERVATION_TIMEOUT_MS = 20_000L
        const val BLUETOOTH_READY_LABEL = "Bluetooth ready · Tap to launch"
        /** CR7-08: truthful ready tile text for a phone connected on Bluetooth after Stop. */
        fun bluetoothReadyLabelFor(driverName: String): String = "$driverName's phone is ready - Tap to connect"

        val DEFAULT_KSW_CAPABILITIES: Map<ConnectionMode, CapabilitySupport> = mapOf(
            ConnectionMode.MANUAL to CapabilitySupport.SUPPORTED,
            ConnectionMode.LAST_CONNECTED to CapabilitySupport.SUPPORTED,
            ConnectionMode.PREFERRED to CapabilitySupport.SUPPORTED,
            ConnectionMode.FIRST_AVAILABLE to CapabilitySupport.HARDWARE_LIMITED,
            ConnectionMode.PREFERRED_WITH_FALLBACK to CapabilitySupport.HARDWARE_LIMITED,
        )
    }
}

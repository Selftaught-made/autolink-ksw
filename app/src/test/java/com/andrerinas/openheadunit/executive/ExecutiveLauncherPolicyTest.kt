// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic unit tests exercising ExecutiveLauncherPolicy across E05–E11 & E13:
 * - Strict LAST_CONNECTED default (never timestamp-guesses)
 * - Atomic admission reservation, uncorroborated-hint rejection, and exact reservationId commit
 * - Scoped retirement/teardown acknowledgement before successor/fallback launch
 * - Tri-state active-call safety (unavailable = conservative block)
 * - Bounded single PREFERRED_WITH_FALLBACK (rejects late arrivals after exhaustion)
 * - Durable same-lifecycle manual hold surviving policy recreation
 * - Bounded single SAME_PEER_RECOVERY (NOT reset by recovery commit; failure returns to hold)
 * - Explicit PENDING_PAIRING enrollment completion and REBIND_REQUIRED gating
 * - Safe runtime feature OFF transition
 * - Mandatory safe tile deletion ownership fence, atomic Last/Preferred clearing, and re-add
 */
class ExecutiveLauncherPolicyTest {

    private val driverA = DriverProfile(
        id = "driver-a",
        driverName = "Driver A",
        deviceLabel = "Android Phone",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:11:22:33:44:55",
        wppDeviceId = "wpp-device-a",
        lastConnectedWallMs = 1_000L,
        sortOrder = 0,
    )

    private val driverB = DriverProfile(
        id = "driver-b",
        driverName = "Driver B",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:BB:CC:DD:EE",
        lastConnectedWallMs = 500L,
        sortOrder = 1,
    )

    private fun baseConfig(
        mode: ConnectionMode = ConnectionMode.DEFAULT,
        preferred: String? = null,
        last: String? = driverA.id,
        lastAnchor: String? = null,
        profiles: List<DriverProfile> = listOf(driverA, driverB),
        holdState: PersistedHoldState = PersistedHoldState(),
    ) = ExecutiveConfig(
        mode = mode,
        preferredProfileId = preferred,
        lastConnectedProfileId = last,
        lastConnectedAnchorAddress = lastAnchor ?: profiles.firstOrNull { it.id == last }?.bluetoothAddress,
        profiles = profiles,
        holdState = holdState,
    )

    @Test
    fun `E09 strict LAST_CONNECTED default uses explicit lastConnectedProfileId only and never timestamp-guesses`() {
        assertEquals(ConnectionMode.LAST_CONNECTED, ExecutiveConfig().mode)

        // When lastConnectedProfileId is null even though profiles have wall timestamps, strict Last stays idle.
        val noExplicitLast = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.LAST_CONNECTED, last = null))
        assertTrue("strict Last must never guess from timestamps", noExplicitLast.evaluateAutoStart(1_000L).effects.isEmpty())

        // With explicit last = driverA, auto-starts ONLY driverA once per epoch and never falls back on failure.
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.LAST_CONNECTED, last = driverA.id))
        val start = policy.evaluateAutoStart(10_000L)
        val connect = start.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()
        assertEquals(driverA.id, connect.profile.id)
        assertEquals(AttemptTrigger.AUTO_LAST, connect.attempt.trigger)

        // Duplicate evaluateAutoStart in same epoch is a no-op.
        assertTrue(policy.evaluateAutoStart(11_000L).effects.isEmpty())

        // Attempt failure emits TearDownAttempt and NEVER falls back to driverB.
        val failed = policy.onAttemptFailed(connect.attempt.attemptId, "Timed out", nowMs = 40_000L)
        val td = failed.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()
        val afterTd = policy.onTeardownCompleted(td.operationId, nowMs = 40_500L)
        assertTrue("LAST_CONNECTED must never fall back after retirement", afterTd.effects.isEmpty())
    }

    @Test
    fun `E01 E05 E07 atomic admission reservation rejects uncorroborated hints and competing double-admission races`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.FIRST_AVAILABLE))

        // Uncorroborated WPP direct hint MUST be rejected (E01).
        val hintAttempt = policy.tryReserveAdmission(
            transportToken = "aa:1",
            protocol = ProjectionProtocol.ANDROID_AUTO,
            verifiedAddress = driverA.bluetoothAddress,
            provenance = IdentityProvenance.UNCORROBORATED_HINT,
            nowMs = 1_000L,
        )
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, hintAttempt.decision)
        assertNull(hintAttempt.reservation)

        // Authoritative arrival from Driver A reserves the unique slot.
        val resA = policy.tryReserveAdmission(
            transportToken = "aa:1",
            protocol = ProjectionProtocol.ANDROID_AUTO,
            verifiedAddress = driverA.bluetoothAddress,
            provenance = IdentityProvenance.VERIFIED_PRIOR_BINDING,
            nowMs = 1_100L,
        )
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.ALLOW, resA.decision)
        assertNotNull(resA.reservation)

        // Competing arrival from Driver B BEFORE A commits is atomically rejected (E07).
        val resB = policy.tryReserveAdmission(
            transportToken = "cp:1",
            protocol = ProjectionProtocol.CARPLAY,
            verifiedAddress = driverB.bluetoothAddress,
            provenance = IdentityProvenance.CORROBORATED_MODULE_LEASE,
            nowMs = 1_150L,
        )
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RESERVATION_BUSY, resB.decision)
        assertNull(resB.reservation)

        // Idempotent repeat for the SAME transportToken succeeds with the same reservationId.
        val repeatA = policy.tryReserveAdmission(
            transportToken = "aa:1",
            protocol = ProjectionProtocol.ANDROID_AUTO,
            verifiedAddress = driverA.bluetoothAddress,
            provenance = IdentityProvenance.VERIFIED_PRIOR_BINDING,
            nowMs = 1_200L,
        )
        assertEquals(resA.reservation!!.reservationId, repeatA.reservation!!.reservationId)

        // Stale wrong reservationId commit is ignored.
        val badCommit = policy.commitReservation(resA.reservation!!.reservationId + 99, driverA.bluetoothAddress, nowMs = 1_300L)
        assertNull(badCommit.snapshot.committedSession)

        // Exact reservationId commit succeeds.
        val committed = policy.commitReservation(
            resA.reservation!!.reservationId,
            driverA.bluetoothAddress,
            provenance = IdentityProvenance.VERIFIED_PRIOR_BINDING,
            nowMs = 1_400L,
            wallClockMs = 999_000L,
        )
        assertEquals(driverA.id, committed.snapshot.committedSession?.profileId)
    }

    @Test
    fun `E06 E09 PREFERRED_WITH_FALLBACK awaits scoped retirement before bounded single fallback and blocks late arrivals`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.PREFERRED_WITH_FALLBACK, preferred = driverA.id))
        val start = policy.evaluateAutoStart(1_000L)
        val a1 = start.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
        assertEquals(driverA.id, a1.profileId)

        // Preferred fails -> emits TearDownAttempt ONLY (does NOT race fallback StartConnect yet!).
        val fail1 = policy.onAttemptFailed(a1.attemptId, "Timeout", nowMs = 31_000L)
        assertTrue(fail1.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
        val td1 = fail1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()
        assertNotNull("retiringOperation must gate admission during cleanup", fail1.snapshot.retiringOperation)

        // Incoming peer during retirement is rejected!
        assertEquals(
            ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RETIRING,
            policy.tryReserveAdmission("cp:2", ProjectionProtocol.CARPLAY, driverB.bluetoothAddress, nowMs = 31_100L).decision,
        )

        // Once retirement completes, the ONE bounded fallback starts for Driver B.
        val afterTd1 = policy.onTeardownCompleted(td1.operationId, nowMs = 31_500L)
        val fb = afterTd1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()
        assertEquals(driverB.id, fb.profile.id)
        assertEquals(AttemptTrigger.AUTO_FALLBACK, fb.attempt.trigger)

        // Fallback fails + retires -> exhausted; unsolicited Driver B arrival later is NOT admitted freely!
        val fail2 = policy.onAttemptFailed(fb.attempt.attemptId, "Timeout", nowMs = 61_500L)
        val td2 = fail2.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()
        val afterTd2 = policy.onTeardownCompleted(td2.operationId, nowMs = 62_000L)
        assertTrue("bounded fallback must not start another attempt", afterTd2.effects.isEmpty())
        assertEquals(
            ExecutiveLauncherPolicy.AdmissionDecision.REJECT_WRONG_TARGET,
            policy.tryReserveAdmission("cp:3", ProjectionProtocol.CARPLAY, driverB.bluetoothAddress, nowMs = 63_000L).decision,
        )
    }

    @Test
    fun `E10 durable manual hold survives same-lifecycle recreation and bounded same-peer recovery cannot loop`() {
        val epoch = LifecycleEpoch(bootCount = 7, wakeGeneration = 2L)
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.LAST_CONNECTED, last = driverA.id), initialEpoch = epoch)

        // Commit Driver A.
        var res = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, nowMs = 1_000L).reservation!!
        var tok = policy.commitReservation(res.reservationId, driverA.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken

        // 3 rapid transient losses (< 60 s stability) -> spaced ScheduleRecovery (0 s, 8 s, 15 s; CR7-07).
        val expectedDelays = listOf(0L, 8_000L, 15_000L)
        var now = 10_000L
        expectedDelays.forEachIndexed { idx, expectedDelay ->
            val drop = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = now)
            assertFalse("manualHold stays false while retries remain (#${idx + 1})", drop.snapshot.manualHold)
            assertTrue("canCancel is true during scheduled backoff", drop.snapshot.canCancel)
            val sched = drop.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            assertEquals(expectedDelay, sched.delayMs)
            assertEquals(idx + 1, sched.attemptNumber)
            assertEquals(ExecutiveLauncherPolicy.MAX_TRANSIENT_RECOVERIES, sched.maxAttempts)

            val fired = policy.onScheduledRecoveryDue(sched.generation, nowMs = now + expectedDelay, activeCallOnUnit = false)
            val rec = fired.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()
            assertEquals(AttemptTrigger.SAME_PEER_RECOVERY, rec.attempt.trigger)

            // Reconnect commits cleanly WITHOUT resetting recovery budget (lived < 60 s).
            res = policy.tryReserveAdmission("aa:${idx + 2}", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, nowMs = now + expectedDelay + 1_000L).reservation!!
            tok = policy.commitReservation(res.reservationId, driverA.bluetoothAddress, nowMs = now + expectedDelay + 1_100L).snapshot.committedSession!!.sessionToken
            now += expectedDelay + 10_000L
        }

        // 4th transient loss in same episode (< 60 s) -> MUST enter persisted manualHold instead of looping!
        val dropExhausted = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = now)
        assertTrue(dropExhausted.snapshot.manualHold)
        assertTrue(dropExhausted.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
        assertTrue(dropExhausted.effects.none { it is ExecutiveLauncherPolicy.Effect.ScheduleRecovery })
        val persistedConfig = dropExhausted.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.PersistConfig>().single().config

        // Simulate service/process recreation in the SAME lifecycle epoch -> hold MUST remain active!
        val recreated = ExecutiveLauncherPolicy(persistedConfig, initialEpoch = epoch)
        assertTrue("manualHold must survive same-lifecycle recreation", recreated.isManualHold())
        assertTrue(recreated.evaluateAutoStart(now + 5_000L).effects.isEmpty())

        // Genuine new wake epoch clears hold cleanly.
        val woke = recreated.onLifecycleEpoch(LifecycleEpoch(bootCount = 7, wakeGeneration = 3L), nowMs = now + 90_000L)
        assertFalse(woke.snapshot.manualHold)
        assertEquals(driverA.id, (woke.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()).profile.id)
    }

    @Test
    fun `E08 E06 pending enrollment completes atomically on corroborated manual commit and unknown call blocks starts`() {
        val pending = DriverProfile(
            id = "driver-new",
            driverName = "New Driver",
            deviceLabel = "Pixel",
            protocol = ProjectionProtocol.ANDROID_AUTO,
            bluetoothAddress = null,
            enrollmentState = EnrollmentState.PENDING_PAIRING,
        )
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.MANUAL, last = null, profiles = listOf(driverA, pending)))

        // Unknown call status (null) conservatively blocks manual connect (E06).
        val blockedByUnknownCall = policy.onUserTapProfile(pending.id, nowMs = 1_000L, activeCallOnUnit = null)
        assertTrue("unknown call status must block start conservatively", blockedByUnknownCall.effects.isEmpty())

        // Explicit manual tap on pending profile when no call is active.
        val tap = policy.onUserTapProfile(pending.id, nowMs = 2_000L, activeCallOnUnit = false)
        assertEquals(pending.id, (tap.effects.single() as ExecutiveLauncherPolicy.Effect.StartConnect).profile.id)

        // Incoming corroborated phone not yet bound elsewhere reserves & atomically promotes to ENROLLED on commit!
        val res = policy.tryReserveAdmission(
            "aa:new",
            ProjectionProtocol.ANDROID_AUTO,
            "02:55:66:77:88:99",
            provenance = IdentityProvenance.CORROBORATED_GAL_BONDED,
            wppDeviceId = "pixel-wpp-1",
            nowMs = 3_000L,
        ).reservation!!
        val committed = policy.commitReservation(
            res.reservationId,
            "02:55:66:77:88:99",
            provenance = IdentityProvenance.CORROBORATED_GAL_BONDED,
            wppDeviceId = "pixel-wpp-1",
            nowMs = 3_100L,
        )
        val persisted = committed.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.PersistConfig>().single().config
        val enrolled = persisted.profiles.first { it.id == pending.id }
        assertEquals(EnrollmentState.ENROLLED, enrolled.enrollmentState)
        assertEquals("02:55:66:77:88:99", enrolled.bluetoothAddress)
        assertEquals("pixel-wpp-1", enrolled.wppDeviceId)
    }

    @Test
    fun `E11 feature disable retires Executive attempt cleanly without tearing down live user projection`() {
        var enabled = true
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.LAST_CONNECTED, last = driverA.id), featureEnabledProvider = { enabled })

        // Disable during active attempt -> emits TearDownAttempt and clears attempt.
        val start = policy.evaluateAutoStart(1_000L)
        assertNotNull(start.snapshot.activeAttempt)
        enabled = false
        val disabled = policy.onFeatureEnabledChanged(false, nowMs = 2_000L)
        assertNull(disabled.snapshot.activeAttempt)
        assertTrue(disabled.effects.single() is ExecutiveLauncherPolicy.Effect.TearDownAttempt)

        // Re-enable -> no phantom committed session!
        enabled = true
        val reenabled = policy.onFeatureEnabledChanged(true, nowMs = 3_000L)
        assertNull(reenabled.snapshot.committedSession)
        assertNull(reenabled.snapshot.activeAttempt)
    }

    @Test
    fun `E13 tile deletion fences active ownership, clears Last and Preferred atomically without auto-launch, and preserves other drivers`() {
        val policy = ExecutiveLauncherPolicy(
            baseConfig(mode = ConnectionMode.PREFERRED_WITH_FALLBACK, preferred = driverA.id, last = driverA.id)
        )
        // Start Driver A -> deletion of Driver A MUST be blocked while connecting or connected!
        val start = policy.evaluateAutoStart(1_000L)
        assertFalse(policy.onRemoveProfile(driverA.id).allowed)

        // Deleting idle unrelated Driver B during Driver A attempt IS allowed and leaves Driver A untouched!
        val removeB = policy.onRemoveProfile(driverB.id)
        assertTrue(removeB.allowed)
        assertEquals(driverA.id, removeB.output.snapshot.activeAttempt?.profileId)
        assertEquals(1, removeB.output.snapshot.tiles.size)

        // Cancel Driver A -> still blocked while retiring!
        val cancelled = policy.onUserCancel(2_000L)
        assertFalse("must block deletion during retiring teardown", policy.onRemoveProfile(driverA.id).allowed)
        val td = cancelled.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()
        policy.onTeardownCompleted(td.operationId, 2_500L)

        // Now idle -> deleting Driver A succeeds, clears preferred & last atomically, emits zero StartConnect!
        val removeA = policy.onRemoveProfile(driverA.id)
        assertTrue(removeA.allowed)
        assertNull(removeA.output.snapshot.preferredProfileId)
        assertNull(removeA.output.snapshot.lastConnectedProfileId)
        assertTrue(removeA.output.snapshot.tiles.isEmpty())
        assertTrue("deletion must never auto-launch", removeA.output.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
    }

    @Test
    fun `C1 R8 contradictory repeat or CONFLICT provenance invalidates reservation and blocks commit`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = null))
        val r1 = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, IdentityProvenance.CORROBORATED_RFCOMM, nowMs = 1_000L)
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.ALLOW, r1.decision)
        val resId = r1.reservation!!.reservationId

        // Same-token repeat with contradictory B + CONFLICT MUST invalidate the active reservation!
        val repeatConflict = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverB.bluetoothAddress, IdentityProvenance.CONFLICT, nowMs = 1_100L)
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, repeatConflict.decision)
        assertNull("contradictory repeat must clear activeReservation", policy.currentReservation())

        val retiring = policy.currentRetiring()!!
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RETIRING,
            policy.tryReserveAdmission("aa:too-early", ProjectionProtocol.ANDROID_AUTO,
                driverA.bluetoothAddress, nowMs = 1_150L).decision)
        policy.onTeardownCompleted(retiring.operationId, 1_200L)
        // Even with a fresh valid reservation, committing with CONFLICT provenance MUST fail with zero Last write!
        val r2 = policy.tryReserveAdmission("aa:2", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, IdentityProvenance.CORROBORATED_RFCOMM, nowMs = 1_200L)
        val badCommit = policy.commitReservation(r2.reservation!!.reservationId, null, IdentityProvenance.CONFLICT, nowMs = 1_300L)
        assertNull("CONFLICT provenance must never commit", badCommit.snapshot.committedSession)
        assertNull("CONFLICT commit must never write Last", badCommit.snapshot.lastConnectedProfileId)
    }

    @Test
    fun `C2 R8 manual tap while passive reservation active retires reservation before starting tapped driver`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = null))
        val resA = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, IdentityProvenance.VERIFIED_PRIOR_BINDING, nowMs = 1_000L).reservation!!

        // User taps Driver B while A holds passive reservation -> MUST emit TearDownReservation (NOT concurrent StartConnect B)!
        val tapB = policy.onUserTapProfile(driverB.id, nowMs = 1_100L)
        val td = tapB.effects.single() as ExecutiveLauncherPolicy.Effect.TearDownReservation
        assertEquals(resA.reservationId, td.reservationId)
        assertNull("Driver B must not start while A is retiring", tapB.snapshot.activeAttempt)

        // Late commit attempt from A MUST fail!
        val lateCommitA = policy.commitReservation(resA.reservationId, driverA.bluetoothAddress, IdentityProvenance.VERIFIED_PRIOR_BINDING, nowMs = 1_200L)
        assertNull("retired A must never commit", lateCommitA.snapshot.committedSession)
        assertNull(lateCommitA.snapshot.lastConnectedProfileId)

        // Once retirement completes, Driver B starts cleanly!
        val afterTd = policy.onTeardownCompleted(td.operationId, nowMs = 1_300L)
        val startB = afterTd.effects.single() as ExecutiveLauncherPolicy.Effect.StartConnect
        assertEquals(driverB.id, startB.profile.id)
    }

    @Test
    fun `C4 R10 same-boot process recreation after hibernate wake retains manual hold even when wakeGeneration resets to 0`() {
        val persisted = ExecutiveConfig(
            mode = ConnectionMode.LAST_CONNECTED,
            lastConnectedProfileId = driverA.id,
            lastConnectedAnchorAddress = driverA.bluetoothAddress,
            profiles = listOf(driverA, driverB),
            holdState = PersistedHoldState(manualHold = true, holdReason = "Disconnected by user", holdBootCount = 7, holdWakeGeneration = 2L),
        )
        // Simulate process recreation in same boot=7 with in-memory wake counter reset to 0!
        val recreated = ExecutiveLauncherPolicy(persisted, initialEpoch = LifecycleEpoch(bootCount = 7, wakeGeneration = 0L))
        assertTrue("same-boot recreation MUST preserve manualHold (C4)", recreated.isManualHold())
        assertEquals(2L, recreated.currentEpoch().wakeGeneration)
        val auto = recreated.evaluateAutoStart(nowMs = 5_000L)
        assertTrue("must NOT auto-start while same-trip hold is active", auto.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })

        // Genuine newer wake (7, 3) clears hold and starts Driver A cleanly.
        val wake = recreated.onLifecycleEpoch(LifecycleEpoch(bootCount = 7, wakeGeneration = 3L), nowMs = 60_000L)
        assertFalse(wake.snapshot.manualHold)
        assertEquals(driverA.id, wake.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().profile.id)
    }

    @Test
    fun `C5 R10 saving MANUAL during retiring cancels queued automatic fallback`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.PREFERRED_WITH_FALLBACK, preferred = driverB.id, last = driverA.id))
        val start = policy.evaluateAutoStart(1_000L)
        val a1 = (start.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()).attempt
        val fail = policy.onAttemptFailed(a1.attemptId, "Timeout", nowMs = 31_000L)
        val td = fail.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()

        // User switches mode to MANUAL while preferred is retiring!
        policy.onSaveConnectionSettings(ConnectionMode.MANUAL, null)

        // When teardown completes, queued AUTO_FALLBACK MUST NOT fire!
        val afterTd = policy.onTeardownCompleted(td.operationId, nowMs = 31_500L)
        assertTrue("saving MANUAL must cancel queued AUTO_FALLBACK (C5)", afterTd.effects.isEmpty())
    }

    @Test
    fun `C6 R9 re-anchoring Last Connected profile to a different phone invalidates Last Connected`() {
        val reanchoredA = driverA.copy(bluetoothAddress = "02:99:99:99:99:99")
        val cfg = ExecutiveConfig(
            mode = ConnectionMode.LAST_CONNECTED,
            lastConnectedProfileId = driverA.id,
            lastConnectedAnchorAddress = driverA.bluetoothAddress, // Original MAC before re-anchor!
            profiles = listOf(reanchoredA, driverB),
        )
        val policy = ExecutiveLauncherPolicy(cfg)
        assertNull("re-anchored tile must invalidate Last Connected (C6)", policy.snapshot().lastConnectedProfileId)
        val auto = policy.evaluateAutoStart(nowMs = 1_000L)
        assertTrue("must NOT auto-start a re-anchored phone as Last Connected", auto.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
    }

    @Test
    fun `C3 R7 CarPlay preferred internal timeout teardown does not arm manual hold and starts AA fallback after retirement`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.PREFERRED_WITH_FALLBACK, preferred = driverB.id, last = null))
        val start = policy.evaluateAutoStart(nowMs = 1_000L)
        val cpAttempt = start.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()
        assertEquals(driverB.id, cpAttempt.profile.id)
        assertEquals(ProjectionProtocol.CARPLAY, cpAttempt.profile.protocol)

        // Preferred CarPlay times out -> internal teardown (not user exit!) must NOT arm manualHold.
        val fail = policy.onAttemptFailed(cpAttempt.attempt.attemptId, "Timed out", nowMs = 31_000L)
        assertFalse("internal preferred timeout must NOT arm manualHold (C3)", fail.snapshot.manualHold)
        val td = fail.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()

        // After CarPlay internal teardown completes, AA fallback starts cleanly.
        val afterTd = policy.onTeardownCompleted(td.operationId, nowMs = 31_500L)
        val aaFallback = afterTd.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()
        assertEquals(driverA.id, aaFallback.profile.id)
        assertEquals(ProjectionProtocol.ANDROID_AUTO, aaFallback.profile.protocol)
        assertEquals(AttemptTrigger.AUTO_FALLBACK, aaFallback.attempt.trigger)
    }

    @Test
    fun `R12 toggling Executive ON during live legacy projection adopts external ownership fence without overwriting Last Connected`() {
        var enabled = false
        val policy = ExecutiveLauncherPolicy(
            baseConfig(mode = ConnectionMode.LAST_CONNECTED, last = driverA.id),
            featureEnabledProvider = { enabled },
        )
        enabled = true
        val toggled = policy.onFeatureEnabledChanged(
            enabled = true,
            nowMs = 5_000L,
            existingLiveProtocol = ProjectionProtocol.CARPLAY,
            existingLiveAddress = driverB.bluetoothAddress,
        )
        val live = toggled.snapshot.committedSession
        assertNotNull("live legacy projection must be fenced on toggle ON (R12)", live)
        assertTrue("adopted legacy session must be marked externalLegacy", live!!.externalLegacy)
        assertEquals("toggling ON during legacy session must NOT overwrite Last Connected", driverA.id, toggled.snapshot.lastConnectedProfileId)
        assertTrue("must NOT auto-start over live legacy projection", policy.evaluateAutoStart(nowMs = 6_000L).effects.isEmpty())
    }

    @Test
    fun `D1 D2 passive reservation expiry retires underlying transport before successor and blocks stale commit`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = null))
        val resA = policy.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, nowMs = 1_000L).reservation!!

        // D2: at 30 s (past 20 s timeout) without intervening event, commit MUST refuse, write zero Last, and emit TearDownReservation!
        val staleCommit = policy.commitReservation(resA.reservationId, driverA.bluetoothAddress, nowMs = 31_000L)
        assertNull("expired passive reservation must never commit (D2)", staleCommit.snapshot.committedSession)
        assertNull("expired passive commit must never write Last (D2)", staleCommit.snapshot.lastConnectedProfileId)
        val td2 = staleCommit.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownReservation>().single()
        policy.onTeardownCompleted(td2.operationId, nowMs = 31_500L)

        // D1: fresh passive reservation expires (>20 s) -> user taps B -> MUST emit TearDownReservation FIRST (NOT immediate StartConnect B)!
        val resA2 = policy.tryReserveAdmission("aa-sock:2", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, nowMs = 40_000L).reservation!!
        val tapB = policy.onUserTapProfile(driverB.id, nowMs = 65_000L)
        assertTrue("D1 must NOT start B before expired A is retired", tapB.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
        val td1 = tapB.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownReservation>().single()
        assertEquals(resA2.reservationId, td1.reservationId)
        assertNotNull("D1 must hold retiringOperation during cleanup", tapB.snapshot.retiringOperation)
        val afterTd1 = policy.onTeardownCompleted(td1.operationId, nowMs = 65_500L)
        assertEquals(driverB.id, afterTd1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().profile.id)
    }

    @Test
    fun `D3 tapping same profile during active passive reservation is idempotent without duplicate StartConnect`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = null))
        val resA = policy.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, nowMs = 1_000L).reservation!!
        val tapSame = policy.onUserTapProfile(driverA.id, nowMs = 2_000L)
        assertTrue("D3 must not start a duplicate connect while A is already reserved", tapSame.effects.isEmpty())
        assertEquals(resA.reservationId, policy.currentReservation()?.reservationId)
    }

    @Test
    fun `D4 external deliberate exit preserves retiring ownership until physical termination completes`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.LAST_CONNECTED, last = driverA.id))
        val resA = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, nowMs = 1_000L).reservation!!
        val tokA = policy.commitReservation(resA.reservationId, driverA.bluetoothAddress, nowMs = 1_200L).snapshot.committedSession!!.sessionToken

        // External exit (emitTeardown = false) arms hold AND retains retiringOperation bound to tokA!
        val exit = policy.onUserDisconnect(nowMs = 5_000L, emitTeardown = false)
        assertTrue(exit.snapshot.manualHold)
        assertTrue(exit.effects.none { it is ExecutiveLauncherPolicy.Effect.TearDownSession })
        assertEquals(tokA, exit.snapshot.retiringOperation?.sessionToken)

        // Before physical terminal arrives: removing A MUST be blocked AND tapping B MUST queue behind retirement!
        assertFalse("D4 must block removing A while still retiring", policy.onRemoveProfile(driverA.id).allowed)
        val tapB = policy.onUserTapProfile(driverB.id, nowMs = 5_100L)
        assertTrue("D4 must NOT start B before A finishes physical teardown", tapB.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })

        // Once physical terminal onSessionEnded(tokA) arrives -> completes retirement and starts queued B!
        val afterEnd = policy.onSessionEnded(tokA, DisconnectReason.USER_DISCONNECT, nowMs = 5_500L)
        assertNull(afterEnd.snapshot.retiringOperation)
        assertEquals(driverB.id, afterEnd.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().profile.id)
    }

    @Test
    fun `D5 disabling Executive during passive reservation retires it and blocks new reservation until cleanup completes`() {
        var enabled = true
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = null), featureEnabledProvider = { enabled })
        val resA = policy.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, nowMs = 1_000L).reservation!!

        enabled = false
        val disabled = policy.onFeatureEnabledChanged(false, nowMs = 2_000L)
        val td = disabled.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownReservation>().single()
        assertEquals(resA.reservationId, td.reservationId)
        assertNotNull("D5 must track retiringOperation on disable during passive reservation", disabled.snapshot.retiringOperation)

        // Re-enable before teardown completes -> new arrival from B MUST be blocked with REJECT_RETIRING!
        enabled = true
        policy.onFeatureEnabledChanged(true, nowMs = 2_100L)
        val blockedB = policy.tryReserveAdmission("cp:1", ProjectionProtocol.CARPLAY, driverB.bluetoothAddress, nowMs = 2_200L)
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RETIRING, blockedB.decision)
    }

    @Test
    fun `D6 changing preferred driver in same PREFERRED_WITH_FALLBACK mode cancels previously queued fallback`() {
        val driverC = DriverProfile("driver-c", "Driver C", "Pixel 9", ProjectionProtocol.ANDROID_AUTO, "02:33:44:55:66:77", sortOrder = 2)
        val policy = ExecutiveLauncherPolicy(
            baseConfig(mode = ConnectionMode.PREFERRED_WITH_FALLBACK, preferred = driverB.id, last = driverA.id, profiles = listOf(driverA, driverB, driverC))
        )
        val startB = policy.evaluateAutoStart(1_000L).effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()
        val failB = policy.onAttemptFailed(startB.attempt.attemptId, "Timeout", nowMs = 31_000L)
        val tdB = failB.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()

        // Change preferred from B to C while staying in PREFERRED_WITH_FALLBACK!
        policy.onSaveConnectionSettings(ConnectionMode.PREFERRED_WITH_FALLBACK, driverC.id)
        val afterTd = policy.onTeardownCompleted(tdB.operationId, nowMs = 31_500L)
        assertTrue("D6 changing preferred to C must cancel stale queued fallback A", afterTd.effects.isEmpty())
    }

    @Test
    fun `D7 D9 D10 conflicting alias repeat, null-MAC commit, pending alias hijack, and committed repeat MAC conflict all fail safe`() {
        val pending = DriverProfile("pending-1", "Guest", "New Android", ProjectionProtocol.ANDROID_AUTO, null, enrollmentState = EnrollmentState.PENDING_PAIRING)
        val policy = ExecutiveLauncherPolicy(baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = null, profiles = listOf(driverA, driverB, pending)))

        // D7 part 1: reserve A, repeat same token with conflicting WPP alias -> invalidates reservation!
        val r1 = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, wppDeviceId = "wpp-device-a", nowMs = 1_000L)
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.ALLOW, r1.decision)
        val badRepeat = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, wppDeviceId = "wpp-foreign-alias", nowMs = 1_100L)
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, badRepeat.decision)
        assertNull("D7 conflicting alias repeat must clear reservation", policy.currentReservation())

        val retiring = policy.currentRetiring()!!
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RETIRING,
            policy.tryReserveAdmission("aa:too-early", ProjectionProtocol.ANDROID_AUTO,
                driverA.bluetoothAddress, nowMs = 1_150L).decision)
        policy.onTeardownCompleted(retiring.operationId, 1_200L)
        // D7 part 2: valid reservation, commit with verifiedAddress = null -> MUST NOT substitute old reserved MAC!
        val r2 = policy.tryReserveAdmission("aa:2", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, wppDeviceId = "wpp-device-a", nowMs = 1_200L).reservation!!
        val nullMacCommit = policy.commitReservation(r2.reservationId, verifiedAddress = null, provenance = IdentityProvenance.CORROBORATED_RFCOMM, nowMs = 1_300L)
        assertNull("D7 null MAC commit must never succeed", nullMacCommit.snapshot.committedSession)
        assertNull("D7 null MAC commit must never write Last", nullMacCommit.snapshot.lastConnectedProfileId)

        policy.onTeardownCompleted(policy.currentRetiring()!!.operationId, 1_400L)

        // D10: committed A, same token with contradictory B MAC -> REJECT_SESSION_ACTIVE!
        val r3 = policy.tryReserveAdmission("aa:3", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, nowMs = 2_000L).reservation!!
        val tokA = policy.commitReservation(r3.reservationId, driverA.bluetoothAddress, nowMs = 2_100L).snapshot.committedSession!!.sessionToken
        val badCommitRepeat = policy.tryReserveAdmission("aa:3", ProjectionProtocol.ANDROID_AUTO, driverB.bluetoothAddress, nowMs = 2_200L)
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_SESSION_ACTIVE, badCommitRepeat.decision)
        policy.onSessionEnded(tokA, DisconnectReason.USER_DISCONNECT, nowMs = 2_500L)

        // D9: manual tap pending profile -> incoming new MAC C carrying A's existing WPP alias MUST be rejected!
        policy.onUserTapProfile(pending.id, nowMs = 3_000L)
        val hijackPending = policy.tryReserveAdmission(
            "aa:hijack",
            ProjectionProtocol.ANDROID_AUTO,
            "02:99:88:77:66:55",
            provenance = IdentityProvenance.CORROBORATED_RFCOMM,
            wppDeviceId = driverA.wppDeviceId,
            nowMs = 3_100L,
        )
        assertEquals("D9 cross-profile alias conflict must reject pending enrollment", ExecutiveLauncherPolicy.AdmissionDecision.REJECT_UNVERIFIED_IDENTITY, hijackPending.decision)
    }

    @Test
    fun `D8 missing stored lastConnectedAnchorAddress invalidates Last Connected instead of guessing current profile MAC`() {
        val migratedWithoutAnchor = ExecutiveConfig(
            mode = ConnectionMode.LAST_CONNECTED,
            lastConnectedProfileId = driverA.id,
            lastConnectedAnchorAddress = null, // Absent stored verified anchor!
            profiles = listOf(driverA, driverB),
        )
        val policy = ExecutiveLauncherPolicy(migratedWithoutAnchor)
        assertNull("D8 missing stored anchor must invalidate Last Connected", policy.snapshot().lastConnectedProfileId)
        assertTrue("D8 must NOT auto-start without stored verified Last anchor", policy.evaluateAutoStart(1_000L).effects.isEmpty())
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance

/**
 * Domain models for the Executive multi-driver launcher.
 *
 * Raw Bluetooth MACs and device identifiers are excluded from [toString] for privacy hygiene.
 */
enum class ProjectionProtocol(val wireValue: String, val badgeText: String, val displayName: String) {
    ANDROID_AUTO("android_auto", "AA", "Android Auto"),
    CARPLAY("carplay", "CP", "CarPlay");

    companion object {
        fun fromWire(raw: String?): ProjectionProtocol =
            entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) } ?: ANDROID_AUTO
    }
}

enum class ConnectionMode(val wireValue: String, val label: String, val shortLabel: String) {
    MANUAL("manual", "Manual selection", "Manual"),
    LAST_CONNECTED("last_connected", "Last connected", "Last connected"),
    PREFERRED("preferred", "Preferred driver", "Preferred driver"),
    FIRST_AVAILABLE("first_available", "First available", "First available"),
    PREFERRED_WITH_FALLBACK("preferred_with_fallback", "Preferred with fallback", "Preferred + fallback");

    companion object {
        val DEFAULT: ConnectionMode = LAST_CONNECTED

        fun fromWire(raw: String?): ConnectionMode =
            entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) } ?: DEFAULT
    }
}

enum class EnrollmentState(val wireValue: String) {
    ENROLLED("enrolled"),
    PENDING_PAIRING("pending_pairing"),
    REBIND_REQUIRED("rebind_required");

    companion object {
        fun fromWire(raw: String?): EnrollmentState =
            entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) } ?: ENROLLED
    }
}

enum class DisconnectReason {
    USER_DISCONNECT,
    USER_CANCEL,
    TRANSIENT_TRANSPORT_LOSS,
    REMOTE_END_UNCLASSIFIED,
    POWER_OR_SETTINGS_RESTART,
    SUPERSEDED,
    FATAL_ERROR,
}

enum class AttemptTrigger {
    MANUAL,
    AUTO_LAST,
    AUTO_PREFERRED,
    AUTO_FIRST_AVAILABLE,
    AUTO_FALLBACK,
    SAME_PEER_RECOVERY,
}

enum class CapabilitySupport {
    SUPPORTED,
    HARDWARE_LIMITED,
    UNSUPPORTED,
}

enum class TileStatus {
    IDLE,
    WAITING,
    CONNECTING,
    CONNECTED,
    ERROR,
}

enum class FooterTone {
    NORMAL,
    CONNECTED,
    BUSY,
    ERROR,
}

/**
 * CR7-10: Typed in-memory hold reason while preserving legacy text wire format for older APK compatibility.
 * Unknown persisted strings map cleanly to [UNKNOWN] (neutral [FooterTone.NORMAL]).
 */
enum class HoldReason(val legacyText: String, val footerTone: FooterTone) {
    DISCONNECTED_BY_USER("Disconnected by user", FooterTone.NORMAL),
    PAUSED_BY_USER("Paused by user", FooterTone.NORMAL),
    SESSION_ENDED("Session ended", FooterTone.NORMAL),
    RECONNECT_FAILED("Reconnect failed", FooterTone.ERROR),
    MANUAL_CONNECTION_FAILED("Manual connection failed", FooterTone.ERROR),
    CONNECTION_LOST("Connection lost", FooterTone.ERROR),
    CALL_STATUS_UNAVAILABLE("Call status unavailable", FooterTone.BUSY),
    RECONNECT_PAUSED_FOR_ACTIVE_CALL("Reconnect paused for active call", FooterTone.BUSY),
    PHONE_CALL_ACTIVE("Phone call active on head unit", FooterTone.BUSY),
    UNKNOWN("", FooterTone.NORMAL),
    ;

    companion object {
        fun fromLegacyText(text: String?): HoldReason? {
            if (text.isNullOrBlank()) return null
            return entries.firstOrNull { it != UNKNOWN && it.legacyText == text } ?: UNKNOWN
        }
    }
}

/**
 * A driver profile referencing existing verified Bluetooth / WPP / CarPlay identity anchors.
 * Never stores duplicate link keys or CarPlay cryptographic secrets.
 */
data class DriverProfile(
    val id: String,
    val driverName: String,
    val deviceLabel: String,
    val protocol: ProjectionProtocol,
    /** Canonical `AA:BB:CC:DD:EE:FF` verified Bluetooth address anchor, when known. */
    val bluetoothAddress: String?,
    /** Optional reference to an existing WppPeerIdentityStore device_id. */
    val wppDeviceId: String? = null,
    /** Optional reference to an existing CarPlay pairing identifier. */
    val carPlayPairingId: String? = null,
    val enrollmentState: EnrollmentState = EnrollmentState.ENROLLED,
    /** App-private relative filename under `filesDir/executive_photos/`, or null for initials avatar. */
    val photoFileName: String? = null,
    /** CR7-13: optional app-private original image (max 1024 px) for re-cropping without raising schemaVersion. */
    val originalPhotoFileName: String? = null,
    /** Wall-clock timestamp (`System.currentTimeMillis()`) for display metadata only; never used to guess Last. */
    val lastConnectedWallMs: Long = 0L,
    val sortOrder: Int = 0,
) {
    fun initials(): String {
        val parts = driverName.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "?"
            parts.size == 1 -> parts[0].take(2).uppercase()
            else -> "${parts.first().first()}${parts.last().first()}".uppercase()
        }
    }

    override fun toString(): String =
        "DriverProfile(id=$id, protocol=$protocol, enrollment=$enrollmentState, hasBt=${bluetoothAddress != null}, hasPhoto=${photoFileName != null})"
}

/**
 * Durable manual-hold and finite-budget state scoped to the vehicle lifecycle epoch (R10 / C4).
 * Survives same-boot process/service recreation even after hibernate wake increments wakeGeneration.
 */
data class PersistedHoldState(
    val manualHold: Boolean = false,
    val holdReason: String? = null,
    val holdBootCount: Int = 0,
    val holdWakeGeneration: Long = 0L,
    val autoEvaluatedBootCount: Int = -1,
    val autoEvaluatedWakeGeneration: Long = -1L,
    val fallbackUsedInEpoch: Boolean = false,
    val fallbackExhaustedInEpoch: Boolean = false,
    val transientRecoveryUsedInEpisode: Boolean = false,
    val transientRecoveriesUsed: Int = 0,
)

data class ExecutiveConfig(
    val mode: ConnectionMode = ConnectionMode.DEFAULT,
    val preferredProfileId: String? = null,
    val lastConnectedProfileId: String? = null,
    /** R9 / C6: exact verified BT anchor that earned [lastConnectedProfileId], so re-anchoring invalidates Last. */
    val lastConnectedAnchorAddress: String? = null,
    val profiles: List<DriverProfile> = emptyList(),
    val holdState: PersistedHoldState = PersistedHoldState(),
)

/**
 * Verifiable head-unit lifecycle epoch. Only a genuine boot-count increment or verified wake
 * generation increment clears [ExecutiveLauncherPolicy]'s manual hold automatically.
 * Activity recreation, `onResume`, reverse camera, or Wi-Fi change do NOT advance this epoch.
 */
data class LifecycleEpoch(
    val bootCount: Int,
    val wakeGeneration: Long,
)

data class ActiveAttempt(
    val attemptId: Long,
    val profileId: String,
    val protocol: ProjectionProtocol,
    val trigger: AttemptTrigger,
    val startedAtMs: Long,
    val stageLabel: String,
    val tileLabel: String? = null,
    val silentWait: Boolean = false,
    val silentWaitExpiresAtMs: Long? = null,
)

/** Unique admission slot acquired atomically before media/projection commit (E07 / R8 / N7). */
data class AdmissionReservation(
    val reservationId: Long,
    val transportToken: String,
    val protocol: ProjectionProtocol,
    val profileId: String?,
    val verifiedAddress: String?,
    val provenance: IdentityProvenance,
    val createdAtMs: Long,
    val isPassive: Boolean = false,
    val wppDeviceId: String? = null,
    val carPlayPairingId: String? = null,
)

/** Tracks an in-flight teardown/retirement that must complete before any successor launch (E06 / R7 / N6 / D4). */
data class RetiringOperation(
    val operationId: Long,
    val protocol: ProjectionProtocol,
    val profileId: String?,
    val reason: DisconnectReason,
    val pendingStartProfileId: String? = null,
    val pendingStartTrigger: AttemptTrigger? = null,
    val attemptId: Long? = null,
    val reservationId: Long? = null,
    val sessionToken: Long? = null,
    val transportToken: String? = null,
    val targetAddress: String? = null,
)

data class CommittedSession(
    val sessionToken: Long,
    val reservationId: Long,
    val transportToken: String,
    val profileId: String?,
    val protocol: ProjectionProtocol,
    val verifiedAddress: String?,
    val provenance: IdentityProvenance,
    val connectedAtMs: Long,
    /** True when adopted from an already-live legacy projection on OFF->ON toggle (never updates Last, R12). */
    val externalLegacy: Boolean = false,
    val wppDeviceId: String? = null,
    val carPlayPairingId: String? = null,
)

data class ProfileTileState(
    val profile: DriverProfile,
    val status: TileStatus,
    val statusLabel: String,
    val isActiveTarget: Boolean,
    val isPreferred: Boolean,
)

data class LauncherSnapshot(
    val enabled: Boolean,
    val mode: ConnectionMode,
    val preferredProfileId: String?,
    val lastConnectedProfileId: String?,
    val manualHold: Boolean,
    val holdReason: String?,
    val tiles: List<ProfileTileState>,
    val activeAttempt: ActiveAttempt?,
    val activeReservation: AdmissionReservation?,
    val retiringOperation: RetiringOperation?,
    val committedSession: CommittedSession?,
    val footerTone: FooterTone,
    val footerMessage: String,
    val canCancel: Boolean,
    val canDisconnect: Boolean,
    val activeModeSummary: String,
    val capabilityNotes: Map<ConnectionMode, CapabilitySupport>,
)

// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

import android.content.Context
import android.content.SharedPreferences
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.connection.wifi.MacAddressPolicy

/**
 * Peer identity fields reported by an Android phone inside WPP Type 5 ([Wireless.WifiVersionResponse]).
 *
 * Raw addresses, serials, and device IDs are never included in [toString].
 */
data class WppPeerIdentity(
    /** Canonical `AA:BB:CC:DD:EE:FF` Bluetooth MAC when the phone explicitly included one. */
    val bluetoothAddress: String?,
    /** Stable per-phone device UUID from `WppWifiDeviceInfo.device_id`, when present. */
    val deviceId: String?,
    /** Hardware serial from `WifiVersionResponse.device_serial`, when present and non-trivial. */
    val deviceSerial: String?,
) {
    val hasAny: Boolean get() = bluetoothAddress != null || deviceId != null || deviceSerial != null

    override fun toString(): String =
        "WppPeerIdentity(btAddr=${bluetoothAddress != null}, deviceId=${deviceId != null}, serial=${deviceSerial != null})"

    companion object {
        private const val MIN_DEVICE_ID_LEN = 8
        private const val MIN_SERIAL_LEN = 4
        private val TRIVIAL_TOKENS = setOf("unknown", "null", "none", "00000000", "0123456789abcdef")

        fun fromVersionResponse(response: Wireless.WifiVersionResponse): WppPeerIdentity {
            val info = if (response.hasDeviceInfo()) response.deviceInfo else null
            val btAddr = info?.takeIf { it.hasBluetoothAddress() }
                ?.let { MacAddressPolicy.parse(it.bluetoothAddress, allowBare = true) }
            val deviceId = info?.takeIf { it.hasDeviceId() }
                ?.deviceId?.let(::sanitizeId)?.takeIf { it.length >= MIN_DEVICE_ID_LEN }
            val serial = if (response.hasDeviceSerial()) {
                sanitizeId(response.deviceSerial)?.takeIf { it.length >= MIN_SERIAL_LEN }
            } else {
                null
            }
            return WppPeerIdentity(bluetoothAddress = btAddr, deviceId = deviceId, deviceSerial = serial)
        }

        fun fromVersionResponse(payload: ByteArray): WppPeerIdentity? = try {
            fromVersionResponse(Wireless.WifiVersionResponse.parseFrom(payload))
        } catch (_: Exception) {
            null
        }

        internal fun sanitizeId(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.lowercase() in TRIVIAL_TOKENS) return null
            if (trimmed.any { it == '=' || it == ';' || it == '|' || it == '\n' || it == '\r' }) return null
            return trimmed
        }

        internal fun sanitizeDeviceId(raw: String?): String? =
            sanitizeId(raw)?.takeIf { it.length >= MIN_DEVICE_ID_LEN }

        internal fun sanitizeSerial(raw: String?): String? =
            sanitizeId(raw)?.takeIf { it.length >= MIN_SERIAL_LEN }
    }
}

/**
 * Provenance of a Bluetooth MAC associated with an Android Auto / CarPlay session (E01).
 *
 * Only [isAuthoritative] provenances may authorize KSW Bluetooth profile release,
 * persistent WPP alias binding, or Executive selected-driver commitment / Last Connected updates.
 */
enum class IdentityProvenance {
    /** Uncorroborated WPP Type 5 self-reported `bluetooth_address` hint. Never authoritative alone. */
    UNCORROBORATED_HINT,
    /** Unambiguous verified prior binding loaded from [WppPeerIdentityStore] (`device_id` / `device_serial`). */
    VERIFIED_PRIOR_BINDING,
    /** Independently corroborated by Bluetooth RFCOMM `link.peerAddress` on the owning link. */
    CORROBORATED_RFCOMM,
    /** Independently corroborated by authenticated AAP GAL 0x8001 after OS bond confirmation (`alreadyPaired`). */
    CORROBORATED_GAL_BONDED,
    /** Independently corroborated by KSW Bluetooth module session lease. */
    CORROBORATED_MODULE_LEASE,
    /** Contradictory identity evidence across sources or stored aliases; quarantined. */
    CONFLICT,
    /** No verified Bluetooth peer identity available. */
    UNKNOWN;

    val isAuthoritative: Boolean
        get() = this == VERIFIED_PRIOR_BINDING ||
            this == CORROBORATED_RFCOMM ||
            this == CORROBORATED_GAL_BONDED ||
            this == CORROBORATED_MODULE_LEASE
}

/**
 * Associates verified Android Auto Bluetooth MAC addresses with stable WPP peer identifiers
 * (`device_id` / `device_serial`) so direct WPP-over-TCP reconnects can positively identify the
 * session's phone even when a phone omits `bluetooth_address` from Type 5.
 *
 * Fail-safe rules (RC10-01, RC10-07, E01, E04):
 * - Stores coherent per-phone [VerifiedPeerRecord] entries in a single atomic preference value.
 * - Enforces one canonical verified owner per normalized `device_id` AND per normalized `device_serial`
 *   both on write and on load/migration; contradictory persisted or legacy aliases are quarantined.
 * - Uncorroborated WPP Type 5 `bluetooth_address` claims return [IdentityProvenance.UNCORROBORATED_HINT]
 *   (never authoritative, never mutating the verified store).
 * - Contradictory direct claims or cross-field mismatches (`device_id` vs `device_serial`) return
 *   [Source.CONFLICT] or [Source.AMBIGUOUS] without mutating stored state.
 * - Never guesses from unrelated connected Bluetooth devices or Wi-Fi MAC addresses.
 * - Bounded to [MAX_ENTRIES] most-recently-verified/used entries in LRU order.
 */
class WppPeerIdentityStore internal constructor(
    private val readRaw: (String) -> String?,
    private val writeRaw: (String, String) -> Unit,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    internal constructor(prefs: SharedPreferences) : this(
        readRaw = { key -> prefs.getString(key, null) },
        writeRaw = { key, value -> prefs.edit().putString(key, value).apply() },
    )

    data class VerifiedPeerRecord(
        val address: String,
        val deviceId: String?,
        val deviceSerial: String?,
        /** N3 / W1 / W3: per-field corroboration so verifying serial never elevates an unproven legacy deviceId. */
        val deviceIdCorroborated: Boolean = deviceId != null,
        val serialCorroborated: Boolean = deviceSerial != null,
    ) {
        /** True only when at least one identifier on this record has been independently corroborated. */
        val corroborated: Boolean
            get() = (deviceId != null && deviceIdCorroborated) || (deviceSerial != null && serialCorroborated)

        override fun toString(): String =
            "VerifiedPeerRecord(hasDeviceId=${deviceId != null}, idCorr=$deviceIdCorroborated, hasSerial=${deviceSerial != null}, serialCorr=$serialCorroborated)"
    }

    enum class Source {
        /** Uncorroborated WPP Type 5 `bluetooth_address` hint (NOT authoritative; does not mutate store). */
        DIRECT_WPP,
        /** Unambiguous legacy split-key record migrated as a hint until corroborated by an owned session (R4). */
        LEGACY_MIGRATED_HINT,
        /** Stored verified record matched by `device_id`. */
        VERIFIED_DEVICE_ID,
        /** Stored verified record matched by `device_serial`. */
        VERIFIED_DEVICE_SERIAL,
        /** Two distinct stored verified records disagree on `device_id` vs `device_serial`. */
        AMBIGUOUS,
        /** Incoming WPP fields contradict an existing verified record; rejected without overwrite. */
        CONFLICT,
        NONE,
    }

    data class ResolvedPeer(
        val address: String?,
        val source: Source,
        val provenance: IdentityProvenance = provenanceFor(source),
    ) {
        /** Non-null ONLY when [provenance] is authoritative (never for uncorroborated WPP hints). */
        val authoritativeAddress: String?
            get() = address.takeIf { provenance.isAuthoritative }
    }

    private val records = ArrayList<VerifiedPeerRecord>()
    private var loaded = false
    private var lastPersistedEncoded: String? = null

    /**
     * Records a corroborated Bluetooth MAC association for [identity].
     *
     * Rejects if `identity.bluetoothAddress` (when present) contradicts [verifiedAddress] (E04),
     * or if [allowRebind] is `false` and an existing verified record conflicts on `device_id`,
     * `device_serial`, or `address`.
     */
    @Synchronized
    fun recordVerified(
        identity: WppPeerIdentity,
        verifiedAddress: String,
        allowRebind: Boolean = false,
    ): Boolean {
        val canonical = MacAddressPolicy.parse(verifiedAddress, allowBare = true) ?: return false
        // N3: enforce identifier sanitization consistently on write as well as load.
        val cleanId = WppPeerIdentity.sanitizeDeviceId(identity.deviceId)
        val cleanSerial = WppPeerIdentity.sanitizeSerial(identity.deviceSerial)
        if (cleanId == null && cleanSerial == null) return false
        val assertedDirect = identity.bluetoothAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        if (assertedDirect != null && assertedDirect != canonical) {
            return false
        }
        ensureLoaded()

        val idMatch = cleanId?.let { id -> records.firstOrNull { it.deviceId == id } }
        val serialMatch = cleanSerial?.let { s -> records.firstOrNull { it.deviceSerial == s } }
        val addrMatch = records.firstOrNull { it.address == canonical }

        if (!allowRebind) {
            if (idMatch != null && idMatch.address != canonical) return false
            if (serialMatch != null && serialMatch.address != canonical) return false
            if (addrMatch != null) {
                if (cleanId != null && addrMatch.deviceId != null && addrMatch.deviceId != cleanId) {
                    return false
                }
                if (cleanSerial != null && addrMatch.deviceSerial != null && addrMatch.deviceSerial != cleanSerial) {
                    return false
                }
            }
        } else {
            // Explicit user/repair-confirmed rebind only: strip conflicting stale bindings before writing.
            if (idMatch != null && idMatch.address != canonical) records.remove(idMatch)
            if (serialMatch != null && serialMatch.address != canonical) records.remove(serialMatch)
        }

        val existing = records.firstOrNull { it.address == canonical }
        // N3 / W1: per-field corroboration! Verifying ONLY deviceSerial must NEVER elevate a previously
        // uncorroborated legacy deviceId into an authoritative verified binding (and vice versa).
        val mergedId = cleanId ?: existing?.deviceId
        val mergedSerial = cleanSerial ?: existing?.deviceSerial
        val mergedIdCorroborated = when {
            cleanId != null -> true
            existing != null && existing.deviceId != null -> existing.deviceIdCorroborated
            else -> false
        }
        val mergedSerialCorroborated = when {
            cleanSerial != null -> true
            existing != null && existing.deviceSerial != null -> existing.serialCorroborated
            else -> false
        }
        val merged = VerifiedPeerRecord(
            address = canonical,
            deviceId = mergedId,
            deviceSerial = mergedSerial,
            deviceIdCorroborated = mergedIdCorroborated,
            serialCorroborated = mergedSerialCorroborated,
        )
        if (existing != null) records.remove(existing)
        records.add(merged)
        trimToMax()
        persistIfChanged()
        return true
    }

    /** Backwards-compatible entry point for corroborated verified recording (non-overwriting). */
    @Synchronized
    fun record(identity: WppPeerIdentity, verifiedAddress: String): Boolean =
        recordVerified(identity, verifiedAddress, allowRebind = false)

    /** Explicitly rebinds identifiers ONLY for deliberate user/repair flows (never background Type 5). */
    @Synchronized
    fun rebindCorroborated(identity: WppPeerIdentity, verifiedAddress: String): Boolean =
        recordVerified(identity, verifiedAddress, allowRebind = true)

    /** Removes any verified WPP records associated with [address] (e.g., on explicit repair/forget). */
    @Synchronized
    fun invalidateAddress(address: String): Boolean {
        val canonical = MacAddressPolicy.parse(address, allowBare = true) ?: return false
        ensureLoaded()
        val removed = records.removeAll { it.address == canonical }
        if (removed) persistIfChanged()
        return removed
    }

    /** Removes any verified WPP records associated with [deviceId]. */
    @Synchronized
    fun invalidateDeviceId(deviceId: String): Boolean {
        val clean = deviceId.trim().takeIf { it.isNotEmpty() } ?: return false
        ensureLoaded()
        val removed = records.removeAll { it.deviceId == clean }
        if (removed) persistIfChanged()
        return removed
    }

    /** Snapshot of stored verified records in LRU order (oldest first, newest last). */
    @Synchronized
    fun allVerifiedRecords(): List<VerifiedPeerRecord> {
        ensureLoaded()
        return records.toList()
    }

    /**
     * Resolves [identity] without ever letting an uncorroborated WPP claim overwrite or insert
     * into the verified store.
     *
     * Note (E01): When [identity] carries only an uncorroborated `bluetoothAddress` with no matching
     * verified record, [ResolvedPeer.provenance] is [IdentityProvenance.UNCORROBORATED_HINT] and
     * [ResolvedPeer.authoritativeAddress] is `null`. When `bluetoothAddress` matches an existing
     * verified record consistently on `device_id`/`device_serial`, returns [Source.VERIFIED_DEVICE_ID]
     * / [Source.VERIFIED_DEVICE_SERIAL] with [IdentityProvenance.VERIFIED_PRIOR_BINDING].
     */
    @Synchronized
    fun resolve(identity: WppPeerIdentity): ResolvedPeer {
        ensureLoaded()
        val idMatch = identity.deviceId?.let { id -> records.firstOrNull { it.deviceId == id } }
        val serialMatch = identity.deviceSerial?.let { s -> records.firstOrNull { it.deviceSerial == s } }

        // Reject cross-record ambiguity (deviceId -> Phone A, serial -> Phone B).
        if (idMatch != null && serialMatch != null && idMatch.address != serialMatch.address) {
            return ResolvedPeer(null, Source.AMBIGUOUS, IdentityProvenance.CONFLICT)
        }
        // Reject cross-field mismatch against a coherent verified record (e.g., unknown deviceId + Phone A's serial).
        if (idMatch != null && identity.deviceSerial != null &&
            idMatch.deviceSerial != null && idMatch.deviceSerial != identity.deviceSerial
        ) {
            return ResolvedPeer(null, Source.CONFLICT, IdentityProvenance.CONFLICT)
        }
        if (serialMatch != null && identity.deviceId != null &&
            serialMatch.deviceId != null && serialMatch.deviceId != identity.deviceId
        ) {
            return ResolvedPeer(null, Source.CONFLICT, IdentityProvenance.CONFLICT)
        }

        val direct = MacAddressPolicy.parse(identity.bluetoothAddress, allowBare = true)
        if (direct != null) {
            if (idMatch != null && idMatch.address != direct) {
                return ResolvedPeer(null, Source.CONFLICT, IdentityProvenance.CONFLICT)
            }
            if (serialMatch != null && serialMatch.address != direct) {
                return ResolvedPeer(null, Source.CONFLICT, IdentityProvenance.CONFLICT)
            }
            val addrMatch = records.firstOrNull { it.address == direct }
            if (addrMatch != null) {
                if (identity.deviceId != null && addrMatch.deviceId != null && addrMatch.deviceId != identity.deviceId) {
                    return ResolvedPeer(null, Source.CONFLICT, IdentityProvenance.CONFLICT)
                }
                if (identity.deviceSerial != null && addrMatch.deviceSerial != null && addrMatch.deviceSerial != identity.deviceSerial) {
                    return ResolvedPeer(null, Source.CONFLICT, IdentityProvenance.CONFLICT)
                }
                // E01 / N3: require per-field corroboration on the actually matched alias!
                if (idMatch != null) {
                    touch(idMatch)
                    return if (idMatch.deviceIdCorroborated) {
                        ResolvedPeer(idMatch.address, Source.VERIFIED_DEVICE_ID, IdentityProvenance.VERIFIED_PRIOR_BINDING)
                    } else {
                        ResolvedPeer(idMatch.address, Source.LEGACY_MIGRATED_HINT, IdentityProvenance.UNCORROBORATED_HINT)
                    }
                }
                if (serialMatch != null) {
                    touch(serialMatch)
                    return if (serialMatch.serialCorroborated) {
                        ResolvedPeer(serialMatch.address, Source.VERIFIED_DEVICE_SERIAL, IdentityProvenance.VERIFIED_PRIOR_BINDING)
                    } else {
                        ResolvedPeer(serialMatch.address, Source.LEGACY_MIGRATED_HINT, IdentityProvenance.UNCORROBORATED_HINT)
                    }
                }
                // No stored alias matched -> strictly an uncorroborated hint!
                return ResolvedPeer(direct, Source.DIRECT_WPP, IdentityProvenance.UNCORROBORATED_HINT)
            }
            // No stored record at all -> strictly an uncorroborated hint; never mutates verified store.
            return ResolvedPeer(direct, Source.DIRECT_WPP, IdentityProvenance.UNCORROBORATED_HINT)
        }

        if (idMatch != null) {
            touch(idMatch)
            return if (idMatch.deviceIdCorroborated) {
                ResolvedPeer(idMatch.address, Source.VERIFIED_DEVICE_ID, IdentityProvenance.VERIFIED_PRIOR_BINDING)
            } else {
                ResolvedPeer(idMatch.address, Source.LEGACY_MIGRATED_HINT, IdentityProvenance.UNCORROBORATED_HINT)
            }
        }
        if (serialMatch != null) {
            touch(serialMatch)
            return if (serialMatch.serialCorroborated) {
                ResolvedPeer(serialMatch.address, Source.VERIFIED_DEVICE_SERIAL, IdentityProvenance.VERIFIED_PRIOR_BINDING)
            } else {
                ResolvedPeer(serialMatch.address, Source.LEGACY_MIGRATED_HINT, IdentityProvenance.UNCORROBORATED_HINT)
            }
        }
        return ResolvedPeer(null, Source.NONE, IdentityProvenance.UNKNOWN)
    }

    private fun touch(record: VerifiedPeerRecord) {
        val idx = records.indexOf(record)
        if (idx >= 0 && idx != records.lastIndex) {
            records.removeAt(idx)
            records.add(record)
            persistIfChanged()
        }
    }

    private fun trimToMax() {
        while (records.size > MAX_ENTRIES) {
            records.removeAt(0)
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val rawV1 = readRaw(KEY_RECORDS_V1)
        if (rawV1 != null) {
            loadV1(rawV1)
            val normalized = encodeV1()
            if (normalized != rawV1) {
                writeRaw(KEY_RECORDS_V1, normalized)
            }
            lastPersistedEncoded = normalized
            return
        }
        // E04: Safe one-time migration from legacy split keys. Quarantine any ambiguous or
        // contradictory aliases rather than blindly promoting them to verified authority.
        val legacyIdEntries = parseLegacyPairs(readRaw(LEGACY_KEY_BY_DEVICE_ID))
        val legacySerialEntries = parseLegacyPairs(readRaw(LEGACY_KEY_BY_SERIAL))
        if (legacyIdEntries.isNotEmpty() || legacySerialEntries.isNotEmpty()) {
            val macsPerId = LinkedHashMap<String, MutableSet<String>>()
            val idsPerMac = LinkedHashMap<String, MutableSet<String>>()
            for ((id, mac) in legacyIdEntries) {
                macsPerId.getOrPut(id) { LinkedHashSet() }.add(mac)
                idsPerMac.getOrPut(mac) { LinkedHashSet() }.add(id)
            }
            val macsPerSerial = LinkedHashMap<String, MutableSet<String>>()
            val serialsPerMac = LinkedHashMap<String, MutableSet<String>>()
            for ((serial, mac) in legacySerialEntries) {
                macsPerSerial.getOrPut(serial) { LinkedHashSet() }.add(mac)
                serialsPerMac.getOrPut(mac) { LinkedHashSet() }.add(serial)
            }
            val orderedMacs = LinkedHashSet<String>()
            legacyIdEntries.forEach { orderedMacs.add(it.second) }
            legacySerialEntries.forEach { orderedMacs.add(it.second) }

            for (mac in orderedMacs) {
                val ids = idsPerMac[mac].orEmpty()
                val serials = serialsPerMac[mac].orEmpty()
                // Quarantine MAC if legacy maps have multiple conflicting aliases for it.
                if (ids.size > 1 || serials.size > 1) continue
                val id = ids.singleOrNull()
                val serial = serials.singleOrNull()
                // Quarantine if an alias was shared across two distinct MACs.
                if (id != null && macsPerId[id].orEmpty().size > 1) continue
                if (serial != null && macsPerSerial[serial].orEmpty().size > 1) continue
                val cleanId = WppPeerIdentity.sanitizeDeviceId(id)
                val cleanSerial = WppPeerIdentity.sanitizeSerial(serial)
                if (cleanId != null || cleanSerial != null) {
                    // R4 / N3: keep coherent legacy split-key entries as uncorroborated hints per-field until corroborated.
                    records.add(
                        VerifiedPeerRecord(
                            address = mac,
                            deviceId = cleanId,
                            deviceSerial = cleanSerial,
                            deviceIdCorroborated = false,
                            serialCorroborated = false,
                        )
                    )
                }
            }
            trimToMax()
            persistIfChanged()
        } else {
            lastPersistedEncoded = ""
        }
    }

    private fun persistIfChanged() {
        val encoded = encodeV1()
        if (encoded == lastPersistedEncoded) return
        writeRaw(KEY_RECORDS_V1, encoded)
        lastPersistedEncoded = encoded
    }

    /**
     * Loads v1 records while enforcing one canonical owner per normalized `address`, `deviceId`,
     * and `deviceSerial` (E04/R4). Compatible partial rows for the same address merge cleanly;
     * contradictory aliases or malformed/trivial tokens are quarantined.
     */
    private fun loadV1(raw: String) {
        if (raw.isBlank()) return
        val parsed = ArrayList<VerifiedPeerRecord>()
        for (entry in raw.split(';')) {
            if (entry.isBlank()) continue
            val parts = entry.split('|')
            if (parts.size != 3 && parts.size != 4 && parts.size != 5) continue
            val mac = MacAddressPolicy.parse(parts[0], allowBare = true) ?: continue
            val deviceId = WppPeerIdentity.sanitizeDeviceId(parts[1])
            val serial = WppPeerIdentity.sanitizeSerial(parts[2])
            if (deviceId == null && serial == null) continue
            val idCorroborated: Boolean
            val serialCorroborated: Boolean
            when (parts.size) {
                3 -> {
                    idCorroborated = deviceId != null
                    serialCorroborated = serial != null
                }
                4 -> {
                    // N3 / W2: fail closed on ANY malformed flag (must be strictly "0" or "1").
                    val flag = parts[3].trim()
                    if (flag != "0" && flag != "1") continue
                    idCorroborated = flag == "1" && deviceId != null
                    serialCorroborated = flag == "1" && serial != null
                }
                else -> {
                    val idFlag = parts[3].trim()
                    val serialFlag = parts[4].trim()
                    if ((idFlag != "0" && idFlag != "1") || (serialFlag != "0" && serialFlag != "1")) continue
                    idCorroborated = idFlag == "1" && deviceId != null
                    serialCorroborated = serialFlag == "1" && serial != null
                }
            }
            parsed.add(VerifiedPeerRecord(mac, deviceId, serial, idCorroborated, serialCorroborated))
        }
        val macsById = HashMap<String, MutableSet<String>>()
        val macsBySerial = HashMap<String, MutableSet<String>>()
        val idsByMac = HashMap<String, MutableSet<String>>()
        val serialsByMac = HashMap<String, MutableSet<String>>()
        for (rec in parsed) {
            rec.deviceId?.let { id ->
                macsById.getOrPut(id) { HashSet() }.add(rec.address)
                idsByMac.getOrPut(rec.address) { HashSet() }.add(id)
            }
            rec.deviceSerial?.let { s ->
                macsBySerial.getOrPut(s) { HashSet() }.add(rec.address)
                serialsByMac.getOrPut(rec.address) { HashSet() }.add(s)
            }
        }
        val mergedByMac = LinkedHashMap<String, VerifiedPeerRecord>()
        for (rec in parsed) {
            if (rec.deviceId != null && macsById[rec.deviceId].orEmpty().size > 1) continue
            if (rec.deviceSerial != null && macsBySerial[rec.deviceSerial].orEmpty().size > 1) continue
            if (idsByMac[rec.address].orEmpty().size > 1 || serialsByMac[rec.address].orEmpty().size > 1) continue
            val prev = mergedByMac.remove(rec.address)
            // N3 / W3: preserve per-field corroboration on compatible partial-row merge!
            val mergedId = rec.deviceId ?: prev?.deviceId
            val mergedSerial = rec.deviceSerial ?: prev?.deviceSerial
            val mergedIdCorr = when {
                rec.deviceId != null -> rec.deviceIdCorroborated || (prev?.deviceId == rec.deviceId && prev.deviceIdCorroborated)
                else -> prev?.deviceIdCorroborated == true
            }
            val mergedSerialCorr = when {
                rec.deviceSerial != null -> rec.serialCorroborated || (prev?.deviceSerial == rec.deviceSerial && prev.serialCorroborated)
                else -> prev?.serialCorroborated == true
            }
            mergedByMac[rec.address] = VerifiedPeerRecord(
                address = rec.address,
                deviceId = mergedId,
                deviceSerial = mergedSerial,
                deviceIdCorroborated = mergedIdCorr,
                serialCorroborated = mergedSerialCorr,
            )
        }
        records.addAll(mergedByMac.values)
        trimToMax()
    }

    private fun encodeV1(): String =
        records.joinToString(";") { rec ->
            val idFlag = if (rec.deviceId != null && rec.deviceIdCorroborated) "1" else "0"
            val serialFlag = if (rec.deviceSerial != null && rec.serialCorroborated) "1" else "0"
            "${rec.address}|${rec.deviceId.orEmpty()}|${rec.deviceSerial.orEmpty()}|$idFlag|$serialFlag"
        }

    private fun parseLegacyPairs(raw: String?): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        if (raw.isNullOrBlank()) return out
        for (entry in raw.split(';')) {
            val sep = entry.indexOf('=')
            if (sep <= 0 || sep >= entry.lastIndex) continue
            val key = WppPeerIdentity.sanitizeId(entry.substring(0, sep)) ?: continue
            val mac = MacAddressPolicy.parse(entry.substring(sep + 1), allowBare = true) ?: continue
            out.add(key to mac)
        }
        return out
    }

    companion object {
        /** Stored in `carplay_ksw`, which is already excluded from cloud backup/device transfer. */
        private const val PREFS_NAME = "carplay_ksw"
        internal const val KEY_RECORDS_V1 = "wpp_peer_identities_v1"
        private const val LEGACY_KEY_BY_DEVICE_ID = "wpp_peer_by_device_id"
        private const val LEGACY_KEY_BY_SERIAL = "wpp_peer_by_serial"
        const val MAX_ENTRIES = 8

        internal fun provenanceFor(source: Source): IdentityProvenance = when (source) {
            Source.DIRECT_WPP, Source.LEGACY_MIGRATED_HINT -> IdentityProvenance.UNCORROBORATED_HINT
            Source.VERIFIED_DEVICE_ID, Source.VERIFIED_DEVICE_SERIAL -> IdentityProvenance.VERIFIED_PRIOR_BINDING
            Source.AMBIGUOUS, Source.CONFLICT -> IdentityProvenance.CONFLICT
            Source.NONE -> IdentityProvenance.UNKNOWN
        }
    }
}

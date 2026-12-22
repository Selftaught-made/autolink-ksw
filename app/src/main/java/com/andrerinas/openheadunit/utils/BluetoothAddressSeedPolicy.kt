package com.andrerinas.openheadunit.utils

import com.andrerinas.openheadunit.connection.wifi.MacAddressPolicy

/**
 * What to show in the Bluetooth address field before the user has typed anything.
 *
 * The address is how the phone is told where to connect hands-free, and Android Auto disables
 * telephony until that link is up - so a blank field is why "calls stay on the phone" on a head
 * unit that has a perfectly good Bluetooth car kit. BluetoothHelper has resolved the real address
 * for years and only ever used it to build description strings.
 *
 * Never overwrites what the user typed: a hand-entered address is usually there because the
 * detected one was wrong — except when the stored value is a legacy developer default or a known
 * phone MAC (which can never be the head unit's carAddress).
 *
 * Pure: no Android.
 */
object BluetoothAddressSeedPolicy {

    /** The field's default up to 1.14.2: one developer's address, which a Save wrote to disk. */
    const val LEGACY_DEFAULT = "40:EF:4C:A3:CB:A5"

    fun isLegacyDefault(stored: String?): Boolean = stored?.trim().equals(LEGACY_DEFAULT, ignoreCase = true)

    fun isSameMac(a: String?, b: String?): Boolean {
        val ca = MacAddressPolicy.parse(a, allowBare = true) ?: return false
        val cb = MacAddressPolicy.parse(b, allowBare = true) ?: return false
        return ca == cb
    }

    fun isKnownPhoneAddress(address: String?, knownPhoneAddresses: Collection<String>): Boolean {
        val canonical = MacAddressPolicy.parse(address, allowBare = true) ?: return false
        return knownPhoneAddresses.any { MacAddressPolicy.parse(it, allowBare = true) == canonical }
    }

    fun seed(stored: String?, detected: String?): String {
        val kept = stored?.trim().orEmpty()
        if (kept.isNotEmpty()) return kept
        return detected?.trim().orEmpty()
    }

    /**
     * Resolves the head unit's persisted `bt-address` value safely:
     * - Strips any legacy developer default or known phone MAC (e.g. an iPhone/Android phone MAC
     *   stale-seeded from `persist.zj.BTmac` or driver profiles).
     * - Under Option 1 ([keepCallsOnPhone] && ![enableAudioSink]), also blanks a stored value equal
     *   to this head unit's own [detected] MAC so toggling Audio Sink ON->OFF does not leave the
     *   head unit's MAC announcing HFP and fighting `KswCallRelease`.
     * - Preserves any other valid non-phone user-configured MAC (e.g. a manually entered OEM car BT MAC).
     * - When blank (or cleared): leaves blank under Option 1; otherwise auto-seeds [detected] only
     *   if [detected] is not itself a known phone MAC.
     */
    fun resolveForUnit(
        stored: String?,
        detected: String?,
        knownPhoneAddresses: Collection<String>,
        keepCallsOnPhone: Boolean,
        enableAudioSink: Boolean,
    ): String {
        val kept = stored?.trim().orEmpty()
        val option1Active = keepCallsOnPhone && !enableAudioSink
        val storedIsUnitOwnMac = detected != null && isSameMac(kept, detected)
        val storedValid = kept.isNotEmpty() &&
            !isLegacyDefault(kept) &&
            !isKnownPhoneAddress(kept, knownPhoneAddresses) &&
            !(option1Active && storedIsUnitOwnMac)
        if (storedValid) return kept
        if (option1Active) return ""
        val candidate = detected?.trim().orEmpty()
        if (candidate.isEmpty() || isKnownPhoneAddress(candidate, knownPhoneAddresses)) return ""
        return candidate
    }

    /**
     * Announce-time backstop for `ServiceDiscoveryResponse`:
     * - Never announces a known phone MAC.
     * - Under Option 1 ([keepCallsOnPhone] && ![enableAudioSink]), never announces the unit's own
     *   [detectedUnitMac], while still honoring a manually entered non-phone OEM car BT MAC.
     */
    fun effectiveAnnounceAddress(
        configured: String?,
        detectedUnitMac: String?,
        knownPhoneAddresses: Collection<String>,
        keepCallsOnPhone: Boolean,
        enableAudioSink: Boolean,
    ): String {
        val trimmed = configured?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (isLegacyDefault(trimmed)) return ""
        if (isKnownPhoneAddress(trimmed, knownPhoneAddresses)) return ""
        if (keepCallsOnPhone && !enableAudioSink && detectedUnitMac != null && isSameMac(trimmed, detectedUnitMac)) {
            return ""
        }
        return trimmed
    }
}

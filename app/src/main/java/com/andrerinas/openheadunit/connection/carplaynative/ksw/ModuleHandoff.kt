// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue

/** One verified AirPlay connection. Control, event and screen callbacks can arrive in any order. */
internal class ModuleHandoff(
    private val requireCallState: Boolean = true,
    private val log: (String) -> Unit,
) {
    private var requested = false
    private var streamed: Any? = null
    @Volatile var claimed = false
        private set
    private var phoneScreen = false
    private var idle = false


    private enum class Owner { PHONE, UNIT, NONE, UNKNOWN }
    private fun owner(value: PlistValue?) = when (value?.asLong) {
        1L -> Owner.PHONE
        2L -> Owner.UNIT
        0L -> Owner.NONE
        else -> Owner.UNKNOWN
    }

    @Synchronized fun frame(screen: Any) { streamed = screen }

    @Synchronized fun command(type: String?, params: PlistValue.Dict?) {
        when (type) {
            "disableBluetooth", "disable-bluetooth" -> {
                if (!requested) log("CarPlayNative: bootstrap release requested")
                requested = true
            }
            "modesChanged" -> {
                // Only fixed labels leave this parser. Never record peer strings, IDs or payloads.
                val resources = params?.get("resources")?.asItems.orEmpty().filterIsInstance<PlistValue.Dict>()
                fun resource(id: Long) = resources.singleOrNull { it["resourceID"]?.asLong == id }
                val screen = owner(resource(1)?.get("entity"))
                val main = resource(2)
                val audio = owner(main?.get("entity"))
                val permanent = owner(main?.get("permanentEntity"))
                val call = params?.get("appStates")?.asItems.orEmpty().filterIsInstance<PlistValue.Dict>()
                    .singleOrNull { it["appStateID"]?.asLong == 2L }
                phoneScreen = screen == Owner.PHONE
                idle = if (call == null && !requireCallState) {
                    true
                } else {
                    owner(call?.get("entity")) == Owner.NONE &&
                        (call?.get("state") == null || call["state"] == PlistValue.Bool(false))
                }
                log("CarPlayNative: modes screen=$screen audio=$audio permanent=$permanent idle=$idle")
            }
        }
    }

    /** No timeout fallback. Missing or ambiguous call state keeps the existing bootstrap. */
    @Synchronized fun claim(eventReady: Boolean, screen: Any?): Boolean {
        if (claimed || !requested || screen == null || streamed !== screen || !eventReady || !phoneScreen || !idle) return false
        claimed = true
        return true
    }
}

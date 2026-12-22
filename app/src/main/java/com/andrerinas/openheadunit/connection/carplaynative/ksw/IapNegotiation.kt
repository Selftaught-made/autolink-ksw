// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue

/**
 * Snapshot per SETUP. Accepts explicit `iAPChannel` offers and falls back to advertising
 * `iAPChannel` when an eligible KSW wireless session omits it from the initial feature list.
 */
internal class IapNegotiation(
    offered: List<String>,
    eligible: Boolean,
    compatibility: Boolean = true,
) {
    val explicit = CHANNEL in offered
    val optional = eligible && compatibility && !explicit
    val accepted = eligible && (explicit || compatibility)
    @Volatile private var firstFrameAt: Long? = null
    @Volatile private var expired = false

    fun frame(now: Long) {
        if (optional && firstFrameAt == null) firstFrameAt = now
    }

    /** Applied only to our unsolicited advertisement. ModuleHandoff still checks every call and screen guard. */
    @Synchronized fun permits(ready: Boolean, now: Long, onFallback: () -> Unit): Boolean {
        if (!accepted || ready) return true
        if (!optional) return false
        if (!expired) {
            val start = firstFrameAt ?: return false
            if (now - start < WAIT_MS) return false
            expired = true
            onFallback()
        }
        return true
    }

    companion object {
        const val CHANNEL = "iAPChannel"
        const val WAIT_MS = 10_000L

        /** Only fixed labels and counts. Unknown peer values never reach logs. */
        fun describe(value: PlistValue?): String {
            if (value == null) return "absent"
            val items = value.asItems ?: return "non-list"
            if (items.isEmpty()) return "empty"
            val texts = items.mapNotNull { it.asText }
            val shape = if (texts.size == items.size) "strings" else "mixed"
            return "$shape count=${items.size} text=${texts.size} viewAreas=${"viewAreas" in texts} " +
                "caseVariant=${texts.any { it != CHANNEL && it.equals(CHANNEL, ignoreCase = true) }}"
        }
    }
}

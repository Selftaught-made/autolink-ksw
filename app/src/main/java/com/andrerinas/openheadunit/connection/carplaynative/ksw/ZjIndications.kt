// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

sealed class ZjIndication {
    /** [address] is the phone's Bluetooth address as `AA:BB:CC:DD:EE:FF`. It is never part of [toString]. */
    class Connected(val carPlay: Boolean, val address: String, private val code: String) : ZjIndication() {
        override fun toString() = "$code (${if (carPlay) "iPhone" else "Android Auto"})"
    }

    object Disconnected : ZjIndication() {
        override fun toString() = "DT (disconnected)"
    }

    /** First two letters and length only: these lines can carry names and numbers. */
    class Other(private val head: String, private val length: Int) : ZjIndication() {
        override fun toString() = "$head, $length characters"
    }
}

/**
 * Reads the GOC module's indications from `/dev/zj_bt_serial`. Observed on a KSW M501A: `IS11` first iPhone pairing,
 * `IS10` returning iPhone, `IS00` Android Auto, each with the phone's address; `DT` disconnect. The line ending is not
 * characterised, so a message also counts as complete once the line goes quiet ([quiet]).
 */
class ZjIndicationParser {
    private val pending = StringBuilder()
    private var waited = false

    fun feed(bytes: ByteArray): List<ZjIndication> {
        waited = false
        pending.append(String(bytes, Charsets.ISO_8859_1))
        val end = pending.indexOfLast { it == '\r' || it == '\n' }
        if (end < 0) return if (pending.length > MAX_PENDING) flush() else emptyList()
        val complete = pending.substring(0, end)
        pending.delete(0, end + 1)
        return complete.split('\r', '\n').mapNotNull(::parse)
    }

    /**
     * The line went quiet. What is pending counts as a message, except the start of an announcement cut off by the quiet
     * read: that waits for one more quiet read, as the rest of it may still come.
     */
    fun quiet(): List<ZjIndication> {
        if (!waited && PARTIAL.matches(pending.toString().trim { it <= ' ' || it == '[' })) {
            waited = true
            return emptyList()
        }
        return flush()
    }

    fun flush(): List<ZjIndication> {
        waited = false
        val rest = pending.toString()
        pending.setLength(0)
        return listOfNotNull(parse(rest))
    }

    private fun parse(line: String): ZjIndication? {
        val s = line.trim { it <= ' ' || it == '[' || it == ']' }
        if (s.isEmpty()) return null
        CONNECTED.find(s)?.let { m ->
            val (code, address) = m.destructured
            return ZjIndication.Connected(code != "00", address.uppercase().chunked(2).joinToString(":"), "IS$code")
        }
        if (s == "DT") return ZjIndication.Disconnected
        return ZjIndication.Other(s.take(2).filter { it in 'A'..'Z' }, s.length)
    }

    private companion object {
        const val MAX_PENDING = 1024
        val CONNECTED = Regex("^IS(00|10|11)([0-9A-Fa-f]{12})")
        val PARTIAL = Regex("^(I|IS|IS[01]|IS(00|10|11)[0-9A-Fa-f]{0,11}|D)\$")
    }
}

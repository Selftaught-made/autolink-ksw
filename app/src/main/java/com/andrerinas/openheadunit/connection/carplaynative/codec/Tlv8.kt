package com.andrerinas.openheadunit.connection.carplaynative.codec

/**
 * The TLV8 of the AirPlay pairing messages: values over 255 bytes split in fragments,
 * and two neighbours of one type take a 0xFF separator.
 * Ported from LIVI (https://github.com/f-io/LIVI), crate livi-cp, `tlv8.rs`.
 */
object Tlv8 {
    private const val SEPARATOR = 0xff
    private const val MAX_FRAGMENT = 255
    internal const val MAX_ITEM_BYTES = 64 * 1024

    class Item(val type: Int, val value: ByteArray)

    fun encode(items: List<Item>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var previous = -1
        for (item in items) {
            if (item.type == previous) {
                out.write(SEPARATOR)
                out.write(0)
            }
            var offset = 0
            do {
                val length = minOf(MAX_FRAGMENT, item.value.size - offset)
                out.write(item.type)
                out.write(length)
                out.write(item.value, offset, length)
                offset += length
            } while (offset < item.value.size)
            previous = item.type
        }
        return out.toByteArray()
    }

    /** A later item of one type replaces an earlier one, unless the earlier one ended on a full fragment. */
    fun decode(buf: ByteArray, maxItemBytes: Int = MAX_ITEM_BYTES, strict: Boolean = false): Map<Int, ByteArray> {
        val builders = LinkedHashMap<Int, java.io.ByteArrayOutputStream>()
        var p = 0
        var lastType = -1
        var lastLength = -1
        while (p + 2 <= buf.size) {
            val type = buf[p].toInt() and 0xff
            val length = buf[p + 1].toInt() and 0xff
            if (strict && type == SEPARATOR && length != 0) {
                throw IllegalArgumentException("tlv8: separator must have zero length")
            }
            if (strict && p + 2 + length > buf.size) {
                throw IllegalArgumentException("tlv8: truncated item 0x${type.toString(16)}")
            }
            val avail = minOf(length, buf.size - (p + 2))
            val start = p + 2
            p += 2 + length
            val continuing = type == lastType && lastLength == MAX_FRAGMENT
            val stream = if (continuing) {
                builders[type] ?: java.io.ByteArrayOutputStream(avail).also { builders[type] = it }
            } else {
                java.io.ByteArrayOutputStream(avail).also { builders[type] = it }
            }
            if (stream.size() + avail > maxItemBytes) {
                throw IllegalArgumentException("tlv8: item 0x${type.toString(16)} exceeds $maxItemBytes bytes")
            }
            stream.write(buf, start, avail)
            lastType = type
            lastLength = length
        }
        if (strict && p != buf.size) {
            throw IllegalArgumentException("tlv8: trailing truncated header")
        }
        val out = LinkedHashMap<Int, ByteArray>(builders.size)
        for ((k, v) in builders) out[k] = v.toByteArray()
        return out
    }
}

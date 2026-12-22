package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.connection.carplaynative.crypto.CarPlayCrypto
import java.util.UUID

/**
 * The long-term Ed25519 identity of this head unit. The caller stores [encode] in private storage.
 * Follows xcertplay airplay/AirPlayIdentity.kt (https://github.com/shilapi/xcertplay).
 */
class AirPlayIdentity(val seed: ByteArray, val pairingId: String) {
    val publicKey: ByteArray = CarPlayCrypto.ed25519Public(seed)

    /**
     * The 32-byte seed, the pairing id as UTF-8, a 4-byte CRC32 over those bytes, and a 4-byte magic trailer
     * so single-bit or same-length on-disk corruption is detected while legacy files still decode cleanly (RC7-04).
     */
    fun encode(): ByteArray {
        val payload = seed + pairingId.toByteArray(Charsets.UTF_8)
        val crc = crc32(payload)
        val out = ByteArray(payload.size + TRAILER_SIZE)
        payload.copyInto(out)
        val p = payload.size
        out[p] = ((crc ushr 24) and 0xff).toByte()
        out[p + 1] = ((crc ushr 16) and 0xff).toByte()
        out[p + 2] = ((crc ushr 8) and 0xff).toByte()
        out[p + 3] = (crc and 0xff).toByte()
        TRAILER_MAGIC.copyInto(out, p + 4)
        return out
    }

    override fun toString(): String = "AirPlayIdentity($pairingId)"

    companion object {
        private const val SEED_SIZE = 32
        private const val TRAILER_SIZE = 8
        // Leading NUL byte guarantees a flipped trailer byte never masquerades as a valid printable legacy pairingId.
        private val TRAILER_MAGIC = byteArrayOf(0x00, 'O'.code.toByte(), 'H'.code.toByte(), '1'.code.toByte())

        fun generate(): AirPlayIdentity = AirPlayIdentity(CarPlayCrypto.ed25519Generate().privateKey, UUID.randomUUID().toString())

        /** Returns null for bytes that [encode] (or a valid legacy unchecksummed file) did not make. */
        fun decode(bytes: ByteArray): AirPlayIdentity? {
            if (bytes.size >= SEED_SIZE + 1 + TRAILER_SIZE && hasTrailerMagic(bytes)) {
                val payloadLen = bytes.size - TRAILER_SIZE
                val storedCrc =
                    ((bytes[payloadLen].toInt() and 0xff) shl 24) or
                        ((bytes[payloadLen + 1].toInt() and 0xff) shl 16) or
                        ((bytes[payloadLen + 2].toInt() and 0xff) shl 8) or
                        (bytes[payloadLen + 3].toInt() and 0xff)
                if (crc32(bytes, 0, payloadLen) != storedCrc) return null
                val id = decodeValidId(bytes, SEED_SIZE, payloadLen - SEED_SIZE) ?: return null
                return AirPlayIdentity(bytes.copyOf(SEED_SIZE), id)
            }
            if (bytes.size <= SEED_SIZE) return null
            val id = decodeValidId(bytes, SEED_SIZE, bytes.size - SEED_SIZE) ?: return null
            return AirPlayIdentity(bytes.copyOf(SEED_SIZE), id)
        }

        private fun hasTrailerMagic(bytes: ByteArray): Boolean {
            val start = bytes.size - TRAILER_MAGIC.size
            for (i in TRAILER_MAGIC.indices) {
                if (bytes[start + i] != TRAILER_MAGIC[i]) return false
            }
            return true
        }

        private fun decodeValidId(bytes: ByteArray, offset: Int, length: Int): String? {
            if (length <= 0) return null
            val id = String(bytes, offset, length, Charsets.UTF_8)
            for (ch in id) {
                if (ch.code < 0x20 || ch == '\uFFFD') return null
            }
            return id
        }

        private fun crc32(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): Int {
            val crc = java.util.zip.CRC32()
            crc.update(bytes, offset, length)
            return crc.value.toInt()
        }

        /** Reads the stored identity, or makes one and writes it. An unreadable record is replaced. */
        fun loadOrCreate(read: () -> ByteArray?, write: (ByteArray) -> Unit): AirPlayIdentity {
            read()?.let { decode(it) }?.let { return it }
            return generate().also { write(it.encode()) }
        }
    }
}

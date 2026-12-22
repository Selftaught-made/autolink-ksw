package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.utils.AppLog
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException

/** The saved controllers as bytes: for each, a 2-byte id length, the id as UTF-8, and its 32-byte Ed25519 key. */
object AirPlayPairingFile {
    private const val KEY_BYTES = 32

    fun encode(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((id, key) in entries) {
            val name = id.toByteArray(Charsets.UTF_8)
            if (name.size > 0xFFFF || key.size != KEY_BYTES) continue
            out.write(name.size shr 8); out.write(name.size and 0xff)
            out.write(name)
            out.write(key)
        }
        return out.toByteArray()
    }

    /** Strict full-buffer decode: returns null if the file is truncated or contains a zero-length identifier. */
    fun decodeStrict(bytes: ByteArray): LinkedHashMap<String, ByteArray>? {
        val entries = LinkedHashMap<String, ByteArray>()
        var pos = 0
        while (pos < bytes.size) {
            if (pos + 2 > bytes.size) return null
            val nameLen = ((bytes[pos].toInt() and 0xff) shl 8) or (bytes[pos + 1].toInt() and 0xff)
            pos += 2
            if (nameLen == 0 || pos + nameLen + KEY_BYTES > bytes.size) return null
            val id = String(bytes, pos, nameLen, Charsets.UTF_8)
            pos += nameLen
            val key = bytes.copyOfRange(pos, pos + KEY_BYTES)
            pos += KEY_BYTES
            entries.remove(id)
            entries[id] = key
        }
        return entries
    }

    /** The entries in file order. A cut or garbled file gives the entries before the fault. */
    fun decode(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        val input = DataInputStream(bytes.inputStream())
        try {
            while (input.available() > 0) {
                val name = ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
                val key = ByteArray(KEY_BYTES).also { input.readFully(it) }
                entries[String(name, Charsets.UTF_8)] = key
            }
        } catch (_: IOException) {
            // A cut file keeps the entries read so far.
        }
        return entries
    }
}

/**
 * The AirPlay identity and the controllers it paired with, in one private folder. The files hold a private key and
 * public keys, so nothing here logs a byte of them. Writes go to a temporary file first, then replace the old one.
 */
class AirPlayStorage(private val directory: File) {
    private val lock = Any()
    private val saved = LinkedHashMap<String, ByteArray>()
    private var loaded = false

    fun identity(): AirPlayIdentity = AirPlayIdentity.loadOrCreate(
        read = { readValidWithBackup(IDENTITY) { AirPlayIdentity.decode(it) != null } },
        write = { write(file(IDENTITY), it) },
    )

    /** A store with the saved controllers. A change to it, and a controller it drops at the cap, reach the file. */
    fun pairings(): PairingStore {
        val store = PairingStore(onDrop = ::forget, onPersist = ::remember)
        val snapshot = synchronized(lock) {
            load()
            saved.entries.map { (id, key) -> id to key.copyOf() }
        }
        snapshot.forEach { (id, key) -> store.restore(id, key) }
        return store
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val decoded = readPairingsWithBackup() ?: return
        var trimmed = false
        while (decoded.size > PairingStore.MAX_ENTRIES) {
            decoded.remove(decoded.keys.first())
            trimmed = true
        }
        saved.putAll(decoded)
        if (trimmed) persist()
    }

    private fun remember(id: String, key: ByteArray): Boolean = synchronized(lock) {
        load()
        val snapshot = LinkedHashMap(saved)
        saved.remove(id)
        saved[id] = key.copyOf()
        while (saved.size > PairingStore.MAX_ENTRIES) {
            saved.remove(saved.keys.first())
        }
        val ok = persist()
        if (!ok) {
            saved.clear()
            saved.putAll(snapshot)
        }
        ok
    }

    private fun forget(id: String) = synchronized(lock) {
        load()
        if (id !in saved) return@synchronized
        val snapshot = LinkedHashMap(saved)
        if (saved.remove(id) != null && !persist()) {
            saved.clear()
            saved.putAll(snapshot)
        }
    }

    private fun persist(): Boolean = write(file(PAIRINGS), AirPlayPairingFile.encode(saved))

    private fun file(name: String) = File(directory, name)

    private fun backup(target: File) = File(directory, "${target.name}.bak")

    private fun readValidWithBackup(name: String, isValid: (ByteArray) -> Boolean): ByteArray? {
        val primary = file(name)
        val bak = backup(primary)
        val primaryBytes = if (primary.isFile) runCatching { primary.readBytes() }.getOrNull() else null
        if (primaryBytes != null && isValid(primaryBytes)) return primaryBytes
        if (bak.isFile) {
            val bakBytes = runCatching { bak.readBytes() }.getOrNull()
            if (bakBytes != null && isValid(bakBytes)) {
                write(primary, bakBytes)
                return bakBytes
            }
        }
        return primaryBytes
    }

    private fun readPairingsWithBackup(): LinkedHashMap<String, ByteArray>? {
        val primary = file(PAIRINGS)
        val bak = backup(primary)
        val primaryBytes = if (primary.isFile) runCatching { primary.readBytes() }.getOrNull() else null
        val primaryStrict = primaryBytes?.let(AirPlayPairingFile::decodeStrict)
        if (primaryStrict != null) return primaryStrict
        val bakBytes = if (bak.isFile) runCatching { bak.readBytes() }.getOrNull() else null
        val bakStrict = bakBytes?.let(AirPlayPairingFile::decodeStrict)
        if (bakStrict != null) {
            write(primary, bakBytes)
            return bakStrict
        }
        val primaryPartial = primaryBytes?.let(AirPlayPairingFile::decode)?.takeIf { it.isNotEmpty() }
        if (primaryPartial != null) return primaryPartial
        val bakPartial = bakBytes?.let(AirPlayPairingFile::decode)?.takeIf { it.isNotEmpty() }
        if (bakPartial != null) {
            write(primary, AirPlayPairingFile.encode(bakPartial))
            return bakPartial
        }
        return null
    }

    internal fun write(target: File, bytes: ByteArray): Boolean {
        val temporary = File(directory, "${target.name}.tmp")
        val bak = backup(target)
        val priorBak = File(directory, "${target.name}.bak.old")
        return try {
            if (!directory.isDirectory && !directory.mkdirs()) {
                AppLog.w("CarPlayNative: ${target.name} could not be saved (mkdirs failed)")
                return false
            }
            java.io.FileOutputStream(temporary).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (temporary.renameTo(target)) {
                bak.delete()
                priorBak.delete()
                return true
            }
            // Platform (e.g. Windows) does not replace an existing file via renameTo: preserve any existing .bak safely first.
            val hadTarget = target.exists()
            var movedBak = false
            if (hadTarget) {
                if (bak.exists()) {
                    priorBak.delete()
                    movedBak = bak.renameTo(priorBak)
                    if (!movedBak) {
                        temporary.delete()
                        AppLog.w("CarPlayNative: ${target.name} could not be saved (preserving existing backup failed)")
                        return false
                    }
                }
                if (!target.renameTo(bak)) {
                    if (movedBak && priorBak.exists()) priorBak.renameTo(bak)
                    temporary.delete()
                    AppLog.w("CarPlayNative: ${target.name} could not be saved (backup rename failed)")
                    return false
                }
            }
            if (temporary.renameTo(target)) {
                bak.delete()
                priorBak.delete()
                true
            } else {
                // Restore the previous known-good file and backup if replacement failed.
                if (hadTarget && bak.exists()) bak.renameTo(target)
                if (movedBak && priorBak.exists() && !bak.exists()) priorBak.renameTo(bak)
                temporary.delete()
                AppLog.w("CarPlayNative: ${target.name} could not be saved")
                false
            }
        } catch (e: IOException) {
            temporary.delete()
            AppLog.w("CarPlayNative: ${target.name} could not be saved (${e.javaClass.simpleName})")
            false
        }
    }

    private companion object {
        const val IDENTITY = "identity.bin"
        const val PAIRINGS = "pairings.bin"
    }
}

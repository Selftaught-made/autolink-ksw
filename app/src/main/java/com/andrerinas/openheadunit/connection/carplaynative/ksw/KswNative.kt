// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

/** The two device nodes of a KSW unit that Java cannot drive: `/dev/i2c-5` (ioctl) and `/dev/zj_bt_serial` (raw mode). */
object KswNative {
    private val loaded = try { System.loadLibrary("hur_ksw"); true } catch (_: LinkageError) { false }

    /** Null when the node is missing, not ours to open, or not I2C bus 5. */
    fun openMfi(): KswI2cPort? {
        val fd = if (loaded) i2cOpen() else return null
        if (fd < 0) return null
        val owned = NativeFd(fd, ::fdClose)
        return object : KswI2cPort {
            override fun write(bytes: ByteArray) = owned.use { i2cWrite(it, bytes) } ?: false
            override fun read(count: Int) = owned.use { i2cRead(it, count) }
            override fun close() = owned.close()
        }
    }

    fun openControl(): ZjControlPort? {
        val fd = if (loaded) ptyOpen() else return null
        if (fd < 0) return null
        val owned = NativeFd(fd, ::fdClose)
        return object : ZjControlPort {
            override fun read(timeoutMs: Int) = owned.use { ptyRead(it, timeoutMs) }
            override fun write(bytes: ByteArray) = owned.use { ptyWrite(it, bytes) } ?: false
            override fun close() = owned.close()
        }
    }

    private external fun i2cOpen(): Int
    private external fun i2cWrite(fd: Int, bytes: ByteArray): Boolean
    private external fun i2cRead(fd: Int, count: Int): ByteArray?
    private external fun ptyOpen(): Int
    private external fun ptyRead(fd: Int, timeoutMs: Int): ByteArray?
    private external fun ptyWrite(fd: Int, bytes: ByteArray): Boolean
    private external fun fdClose(fd: Int)
}

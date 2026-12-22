// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import java.io.IOException

/** /dev/i2c-5 as the app sees it; [isI2cBus5] checks the device number, not the name. */
data class KswNodeState(val isI2cBus5: Boolean, val uid: Int, val gid: Int, val mode: Int)

enum class KswRootResult { GRANTED, ALREADY_OWNED, UNEXPECTED_NODE, ADB_UNAVAILABLE, ADBD_IS_ROOT, SU_UNAVAILABLE, FIREWALL_FAILED, CHOWN_FAILED;

    /** May go better a little later, as the unit is still starting. The other failures need a restart of the unit. */
    val mayPass: Boolean get() = this == ADB_UNAVAILABLE || this == SU_UNAVAILABLE || this == FIREWALL_FAILED || this == CHOWN_FAILED
}

/** Asks again for something that the unit may not have ready yet after its start. */
object KswRetry {
    val WAITS_MS = longArrayOf(3_000, 5_000, 10_000, 20_000, 30_000)
    private const val STEP_MS = 500L

    /** The first answer of [attempt], or null once it has none after the last wait, [again] says no or nobody [wanted] it any more. */
    fun <T : Any> first(wanted: () -> Boolean, again: () -> Boolean, sleep: (Long) -> Unit, attempt: () -> T?): T? {
        for (wait in WAITS_MS) {
            if (!wanted()) return null
            attempt()?.let { return it }
            if (!again()) return null
            for (step in 0 until wait / STEP_MS) {
                if (!wanted()) return null
                sleep(STEP_MS)
            }
        }
        return if (wanted()) attempt() else null
    }
}

data class KswRootOutcome(val result: KswRootResult, val totalMs: Long, val detail: String) {
    val ok: Boolean get() = result == KswRootResult.GRANTED || result == KswRootResult.ALREADY_OWNED
}

interface KswRootMark {
    /** The hotspot rule was confirmed since this boot. A restart removes the rule and must also clear this. */
    var hotspotBlocked: Boolean
}

/**
 * Everything this app does as root on a KSW unit, only with the user's switch on, once after each restart: block port
 * 5555 on the hotspot ([BLOCK_HOTSPOT]), then one chown of /dev/i2c-5 to this app's user, done only with the rule
 * confirmed. Apart from these only `id -u` is ever run.
 *
 * Each command gets root for itself alone from the firmware's `su`, which only adbd's shell user may run. adbd is never
 * restarted ("adb root"): that kills whatever other apps started through it. KSW-ToolKit runs its relay for the car's
 * serial line that way, and without it the unit no longer hears the car and its touch screen stays dead.
 */
class KswRootStep(
    private val adb: KswAdbPort,
    private val node: () -> KswNodeState?,
    private val uid: Int,
    private val mark: KswRootMark,
    private val now: () -> Long,
    /** When true, re-verify/reinstate the live hotspot firewall rule even if the per-boot marker is set (RC5-22). */
    private val verifyFirewall: Boolean = false,
) {
    fun run(): KswRootOutcome {
        val t0 = now()
        fun outcome(r: KswRootResult, detail: String) = KswRootOutcome(r, now() - t0, detail)

        val before = node() ?: return outcome(KswRootResult.UNEXPECTED_NODE, "no /dev/i2c-5")
        if (!before.isI2cBus5) return outcome(KswRootResult.UNEXPECTED_NODE, "/dev/i2c-5 is not I2C bus 5")
        val wanted = KswNodeState(true, uid, MEDIA, MODE)
        val ours = before == wanted
        if (ours && mark.hotspotBlocked && !verifyFirewall) return outcome(KswRootResult.ALREADY_OWNED, "already ours, root not used")
        if (!ours && before != KswNodeState(true, MEDIA, MEDIA, MODE)) {
            return outcome(KswRootResult.UNEXPECTED_NODE, "owner ${before.uid}:${before.gid} mode ${before.mode.toString(8)}")
        }
        when (val user = shell("id -u")) {
            SHELL -> Unit
            // Left so by someone else. Only a restart of adbd or of the unit ends it, and the first is not ours to do.
            ROOT -> return outcome(KswRootResult.ADBD_IS_ROOT, "adbd itself runs as root; restart the unit")
            else -> return outcome(KswRootResult.ADB_UNAVAILABLE, "no answer from adbd on port 5555 (${user ?: "none"})")
        }
        val su = shell("$SU id -u")
        if (su != ROOT) return outcome(KswRootResult.SU_UNAVAILABLE, "no root from su: ${su ?: "no answer"}")

        val rule = shell("$SU sh -c '$BLOCK_HOTSPOT'")
        if (rule != BLOCKED) return outcome(KswRootResult.FIREWALL_FAILED, "hotspot rule not confirmed, chip left alone: ${rule ?: "no answer"}")
        mark.hotspotBlocked = true
        val text = if (ours) "" else shell("$SU chown $uid:$MEDIA $PATH").orEmpty()
        val after = node()
        return if (after == wanted) outcome(KswRootResult.GRANTED, "ok, port 5555 blocked on the hotspot")
        else outcome(KswRootResult.CHOWN_FAILED, "hotspot blocked, owner is still ${after?.uid}:${after?.gid} $text".trim())
    }

    private fun shell(command: String): String? = try { adb.shell(command).trim() } catch (_: IOException) { null }

    companion object {
        const val PATH = "/dev/i2c-5"
        const val MEDIA = 1013
        const val BLOCKED = "blocked4 blocked6"
        const val SU = "/system/xbin/su 0"

        // Until the next restart, devices on the Wi-Fi Direct hotspot (p2p0) cannot open adbd's port. The home Wi-Fi
        // (wlan0) and this unit itself (lo) are unaffected. Added once, then read back from the kernel.
        private const val RULE = "INPUT -i p2p+ -p tcp --dport 5555 -j DROP"
        /** Goes between single quotes, so it must not contain one. */
        const val BLOCK_HOTSPOT =
            "for n in 4 6; do t=iptables; [ \$n = 6 ] && t=ip6tables; " +
                "\$t -w 2 -C $RULE 2>/dev/null || \$t -w 2 -I $RULE; " +
                "\$t -w 2 -C $RULE && echo -n \"blocked\$n \"; done 2>&1"
        const val MODE = 0b110_110_000 // 0660
        const val ROOT = "0"
        const val SHELL = "2000"
    }
}

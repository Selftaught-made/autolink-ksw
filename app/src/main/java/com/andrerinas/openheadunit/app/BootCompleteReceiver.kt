package com.andrerinas.openheadunit.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import com.andrerinas.openheadunit.main.FloatingButtonManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Corroboration rules for exported boot/wake broadcasts.
 *
 * Standard Android boot broadcasts are OS-protected. Custom OEM QuickBoot/ACC actions are not
 * protected on every ROM, so when AapService is already running on a continuously awake device
 * we require real wake/sleep/ACC-off corroboration before burning boot-loop strikes or raising UI.
 */
internal object BootWakeCorroborationPolicy {
    const val COLD_BOOT_WINDOW_MS = 120_000L

    fun shouldAccept(
        action: String?,
        serviceRunning: Boolean,
        accPowerIsOff: Boolean,
        recentSleepOrWake: Boolean,
        uptimeMs: Long,
    ): Boolean {
        if (action == null) return false
        if (BootCompleteReceiver.isSystemBootAction(action)) return true
        if (!BootCompleteReceiver.isOemWakeAction(action)) return false
        return !serviceRunning || accPowerIsOff || recentSleepOrWake || uptimeMs in 0 until COLD_BOOT_WINDOW_MS
    }
}

class BootCompleteReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in BOOT_ACTIONS) return

        val liveService = AapService.instance
        val nowMs = SystemClock.elapsedRealtime()
        if (!BootWakeCorroborationPolicy.shouldAccept(
                action = action,
                serviceRunning = liveService != null,
                accPowerIsOff = AccPowerState.isOff,
                recentSleepOrWake = liveService?.hasRecentWakeEvidence(nowMs) == true,
                uptimeMs = nowMs,
            )
        ) {
            AppLog.w("Boot auto-start: ignoring uncorroborated OEM wake action=$action while service is already awake")
            return
        }

        AppLog.i("Boot auto-start: received action=$action")

        val isLocked = !isUserUnlocked(context)

        if (isLocked) {
            AppLog.w("BootCompleteReceiver: Device is locked. Deferring boot start until user unlock (trigger=$action).")
            deferUntilUserUnlocked(context, action)
            return
        }

        // Clear any stale deferred locked-boot action once an unlocked boot broadcast arrives directly.
        clearDeferredUnlockWatcher(context)
        dispatchUnlockedBoot(context, action)
    }

    internal fun dispatchUnlockedBoot(context: Context, action: String) {
        val settings = Settings(context)
        val bootEnabled = Settings.isAutoStartOnBootEnabled(context)
        val screenOnEnabled = Settings.isAutoStartOnScreenOnEnabled(context)
        // Listen is not read: the boot start must survive detection off.
        val usbEnabled = Settings.isAutoStartOnUsbEnabled(context) && Settings.isUsbConnectOnPlugInEnabled(context)
        val wifiEnabled = Settings.isAutoStartOnWifiEnabled(context)
        val floatingButtonEnabled = settings.enableFloatingButton

        if (floatingButtonEnabled) {
            AppLog.i("Boot auto-start: starting floating button overlay (trigger=$action)")
            FloatingButtonManager.update(context)
        }

        if (bootEnabled) {
            // Take a strike before starting. The service clears it once this run has lasted long
            // enough to count as healthy; if the device dies first, the strike stands and the next
            // boot is one closer to pausing wireless bring-up. Counted here rather than in the
            // service because only this side knows the start came from a boot — EXTRA_BOOT_START
            // does not reach AapService until onStartCommand, after onCreate has already run.
            val previousStrikes = Settings.getBootLoopStrikes(context)
            val boot = Settings.currentBootNumber(context)
            val countedBoot = Settings.getBootLoopCountedBoot(context)
            val strikes = BootLoopPolicy.strikesAfterStart(previousStrikes, boot, countedBoot)
            Settings.setBootLoopStrikes(context, strikes)
            Settings.setBootLoopCountedBoot(context, boot)
            AppLog.i("Boot auto-start: starting AapService with BOOT_START (trigger=$action, boot-start #$strikes since the last healthy run)")
            val serviceIntent = Intent(context, AapService::class.java).apply {
                putExtra(EXTRA_BOOT_START, true)
                putExtra(EXTRA_BOOT_TRIGGER_ACTION, action)
            }
            // A refused start never runs the service that clears the strike, so give it back.
            if (!startService(context, serviceIntent, action)) {
                Settings.setBootLoopStrikes(context, previousStrikes)
                Settings.setBootLoopCountedBoot(context, countedBoot)
            }
        } else if (screenOnEnabled) {
            // "Start on screen on" needs the service alive to register its dynamic
            // SCREEN_ON receiver. On Quick Boot devices this is a real reboot, so
            // the service must be started after boot to listen for future SCREEN_ON.
            AppLog.i("Boot auto-start: screen-on auto-start enabled, starting AapService to register SCREEN_ON receiver (trigger=$action)")
            val serviceIntent = Intent(context, AapService::class.java)
            startService(context, serviceIntent, action)
        } else if (usbEnabled) {
            // On hibernating head units, USB_DEVICE_ATTACHED may not fire after wake.
            // Start the service in the background so it can register its UsbReceiver
            // and check for already-connected USB devices.
            AppLog.i("Boot auto-start: USB auto-start enabled, starting AapService to check USB (trigger=$action)")
            val serviceIntent = Intent(context, AapService::class.java).apply {
                this.action = AapService.ACTION_CHECK_USB
            }
            startService(context, serviceIntent, action)
        } else if (wifiEnabled) {
            // Start the service to listen for WiFi connectivity changes dynamically.
            AppLog.i("Boot auto-start: WiFi auto-start enabled, starting AapService to listen for WiFi (trigger=$action)")
            val serviceIntent = Intent(context, AapService::class.java)
            startService(context, serviceIntent, action)
        } else if (!floatingButtonEnabled) {
            AppLog.i("Boot auto-start: disabled, skipping")
        }
    }

    // From API 31 a background start can be refused, and API 35 also sends the boot broadcasts
    // when a stopped app first starts, without the boot exemption. Log it rather than crash.
    private fun startService(context: Context, intent: Intent, trigger: String?): Boolean = try {
        ContextCompat.startForegroundService(context, intent)
        true
    } catch (e: IllegalStateException) {
        AppLog.w("Boot auto-start: Android refused to start AapService (trigger=$trigger): ${e.message}")
        false
    }

    companion object {
        const val EXTRA_BOOT_START = "com.andrerinas.openheadunit.EXTRA_BOOT_START"
        const val EXTRA_BOOT_TRIGGER_ACTION = "com.andrerinas.openheadunit.EXTRA_BOOT_TRIGGER_ACTION"

        private val SYSTEM_BOOT_ACTIONS = setOf(
            // Standard Android boot (protected system broadcasts)
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
        )

        private val OEM_WAKE_ACTIONS = setOf(
            // Generic / OEM quick boot
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            // MediaTek IPO (Instant Power On)
            "com.mediatek.intent.action.QUICKBOOT_POWERON",
            "com.mediatek.intent.action.BOOT_IPO",
            // FYT / GLSX head units (ACC ignition wake)
            "com.fyt.boot.ACCON",
            "com.glsx.boot.ACCON",
            "android.intent.action.ACTION_MT_COMMAND_SLEEP_OUT",
            // Microntek / MTCD / PX3 head units (ACC wake)
            "com.cayboy.action.ACC_ON",
            "com.carboy.action.ACC_ON",
            // XYAuto head units (ACC wake)
            "xy.android.acc.on",
            // Autochips / MediaTek QuickBoot units (ACC wake)
            "autochips.intent.action.QB_POWERON",
        )

        private val BOOT_ACTIONS = SYSTEM_BOOT_ACTIONS + OEM_WAKE_ACTIONS

        fun isSystemBootAction(action: String?): Boolean = action != null && action in SYSTEM_BOOT_ACTIONS

        fun isOemWakeAction(action: String?): Boolean = action != null && action in OEM_WAKE_ACTIONS

        private val pendingLockedBootAction = AtomicReference<String?>(null)
        private val unlockWatcherRegistered = AtomicBoolean(false)
        @Volatile private var unlockWatcherContext: Context? = null

        private val dynamicUnlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_USER_UNLOCKED) {
                    onUserUnlocked(context)
                }
            }
        }

        internal fun isUserUnlocked(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager ?: return true
            return um.isUserUnlocked
        }

        /**
         * Android 8+ drops manifest-declared ACTION_USER_UNLOCKED implicit broadcasts, so when
         * LOCKED_BOOT_COMPLETED fires before user 0 unlocks, register a one-shot dynamic
         * RECEIVER_EXPORTED watcher on applicationContext and re-check unlock immediately after
         * registration to avoid missing an in-flight unlock transition.
         */
        internal fun deferUntilUserUnlocked(context: Context, action: String) {
            pendingLockedBootAction.set(action)
            val appCtx = context.applicationContext ?: context
            if (unlockWatcherRegistered.compareAndSet(false, true)) {
                unlockWatcherContext = appCtx
                try {
                    ContextCompat.registerReceiver(
                        appCtx,
                        dynamicUnlockReceiver,
                        IntentFilter(Intent.ACTION_USER_UNLOCKED),
                        ContextCompat.RECEIVER_EXPORTED,
                    )
                } catch (e: Exception) {
                    unlockWatcherRegistered.set(false)
                    unlockWatcherContext = null
                    AppLog.w("BootCompleteReceiver: failed to register dynamic ACTION_USER_UNLOCKED watcher: ${e.message}")
                }
            }
            if (isUserUnlocked(appCtx)) {
                onUserUnlocked(appCtx)
            }
        }

        /**
         * Called when user 0 unlocks (either by our dynamic watcher or by [com.andrerinas.openheadunit.App]).
         * Atomically consumes any deferred locked-boot action and starts the unlocked boot path immediately.
         */
        fun onUserUnlocked(context: Context) {
            if (!isUserUnlocked(context)) return
            val deferredAction = pendingLockedBootAction.getAndSet(null)
            clearDeferredUnlockWatcher(context)
            if (deferredAction != null) {
                val appCtx = context.applicationContext ?: context
                (appCtx as? com.andrerinas.openheadunit.App)?.ensureUnlockedInit()
                AppLog.i("BootCompleteReceiver: user unlocked — executing deferred boot start (original=$deferredAction)")
                BootCompleteReceiver().dispatchUnlockedBoot(appCtx, Intent.ACTION_USER_UNLOCKED)
            }
        }

        internal fun clearDeferredUnlockWatcher(context: Context? = null) {
            pendingLockedBootAction.set(null)
            if (unlockWatcherRegistered.compareAndSet(true, false)) {
                val ctx = unlockWatcherContext ?: context?.applicationContext ?: context
                unlockWatcherContext = null
                if (ctx != null) {
                    runCatching { ctx.unregisterReceiver(dynamicUnlockReceiver) }
                }
            }
        }

        internal fun hasPendingLockedBootForTest(): Boolean = pendingLockedBootAction.get() != null
    }
}

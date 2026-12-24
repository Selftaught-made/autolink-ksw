package com.andrerinas.openheadunit.utils

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.res.Resources
import android.database.ContentObserver
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SystemSettings
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.contract.LocationUpdateIntent
import com.andrerinas.openheadunit.location.LocationHolder
import java.util.Calendar

class NightModeManager(
    private val context: Context,
    private val settings: Settings,
    private val onUpdate: (Boolean) -> Unit,
    /** CR7-11: when true (CarPlay instance), unresolved sensor/signal readings suppress live emission instead of sending a bogus false. */
    private val suppressUnresolved: Boolean = false,
    /** CR7-11 / O8: when true (CarPlay instance), Auto without a stored/fixed place follows Android dark mode until a location arrives. */
    private val fallbackSystemWhenNoPlaceInAuto: Boolean = false,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val systemDarkProvider: () -> Boolean = {
        (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    },
) : SensorEventListener {

    constructor(
        context: Context,
        settings: Settings,
        onUpdate: (Boolean) -> Unit,
    ) : this(context = context, settings = settings, onUpdate = onUpdate, suppressUnresolved = false)

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)
    private var nightModeCalculator = NightMode(settings, false, clockMs)
    
    // State
    private var lastEmittedValue: Boolean? = null
    private var currentLux: Float = -1f
    private var currentBrightness: Int = -1
    private var isFirstSensorReading = true
    private var isSensorRegistered = false
    private var isObserverRegistered = false
    private var isCarSignalObserverRegistered = false
    private var isSystemCallbacksRegistered = false
    private var isLocationPrefListenerRegistered = false
    private var themeSignalUri: android.net.Uri? = null
    
    private val handler = Handler(Looper.getMainLooper())

    // Debouncing
    private var pendingValue: Boolean? = null
    private val debounceRunnable = Runnable {
        pendingValue?.let { newValue ->
            if (lastEmittedValue != newValue) {
                lastEmittedValue = newValue
                onUpdate(newValue)
            }
        }
    }

    private val brightnessObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            update()
        }
    }

    // Separate observer instance for the car-signal key so unregister doesn't
    // accidentally remove the brightness observer when switching modes.
    // Car ILL+ is a binary signal already debounced by the car hardware, so emit
    // immediately instead of going through the 2s sensor-noise debounce.
    private val carSignalObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            update(debounce = false)
        }
    }

    // The unit's own theme key flips once per switch: emit immediately.
    private val themeSignalObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            update(debounce = false)
        }
    }

    private val systemThemeCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            update(debounce = false)
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() {}
    }

    /** CR7-11 / O8: switches CarPlay Auto immediately when the first real GPS fix is stored, independent of receiver order. */
    private val locationPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if ((key == "last-loc-latitude" || key == "last-loc-longitude") && hasUsableAutoPlace()) {
            val oldLux = currentLux
            val oldBright = currentBrightness
            nightModeCalculator = NightMode(settings, true, clockMs)
            nightModeCalculator.currentLux = oldLux
            nightModeCalculator.currentBrightness = oldBright
            refreshListeners()
            update(debounce = false)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == LocationUpdateIntent.action) {
                // Keep the sensor values when recreating the calculator
                val oldLux = currentLux
                val oldBright = currentBrightness
                nightModeCalculator = NightMode(settings, true, clockMs)
                nightModeCalculator.currentLux = oldLux
                nightModeCalculator.currentBrightness = oldBright
                if (fallbackSystemWhenNoPlaceInAuto) refreshListeners()
            }
            update()
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(LocationUpdateIntent.action)
        }
        
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        if (fallbackSystemWhenNoPlaceInAuto && !isLocationPrefListenerRegistered) {
            runCatching {
                context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
                    .registerOnSharedPreferenceChangeListener(locationPrefListener)
                isLocationPrefListenerRegistered = true
            }
        }
        
        // Initial setup of sensors/observers based on current settings
        refreshListeners()

        // Initial update immediately
        // Reset lastEmittedValue to ensure initial state is sent
        lastEmittedValue = null
        update(debounce = false)
    }

    fun stop() {
        try { context.unregisterReceiver(receiver) } catch (e: Exception) {}
        if (isSensorRegistered) {
            sensorManager?.unregisterListener(this)
            isSensorRegistered = false
        }
        if (isObserverRegistered) {
            context.contentResolver.unregisterContentObserver(brightnessObserver)
            isObserverRegistered = false
        }
        if (isCarSignalObserverRegistered) {
            context.contentResolver.unregisterContentObserver(carSignalObserver)
            isCarSignalObserverRegistered = false
        }
        if (isSystemCallbacksRegistered) {
            context.unregisterComponentCallbacks(systemThemeCallbacks)
            isSystemCallbacksRegistered = false
        }
        if (isLocationPrefListenerRegistered) {
            runCatching {
                context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
                    .unregisterOnSharedPreferenceChangeListener(locationPrefListener)
            }
            isLocationPrefListenerRegistered = false
        }
        if (themeSignalUri != null) {
            context.contentResolver.unregisterContentObserver(themeSignalObserver)
            themeSignalUri = null
        }
        handler.removeCallbacks(debounceRunnable)
    }

    fun resendCurrentState() {
        // Force a fresh check and SEND even if value hasn't changed (e.g. new connection)
        nightModeCalculator = NightMode(settings, true, clockMs)
        nightModeCalculator.currentLux = currentLux
        nightModeCalculator.currentBrightness = currentBrightness
        
        refreshListeners()
        lastEmittedValue = null // Invalidate cache to force emission
        update(debounce = false)
    }

    /** CR7-11: single source of truth for connect `/info` value; falls back to last known value or Android dark mode if unresolved. */
    fun resolveNowForConnect(): Boolean {
        nightModeCalculator = NightMode(settings, settings.hasStoredLastKnownLocation, clockMs).also {
            it.currentLux = currentLux
            it.currentBrightness = currentBrightness
        }
        return evaluateNightMode() ?: lastEmittedValue ?: systemDarkProvider()
    }

    private fun hasUsableAutoPlace(): Boolean =
        settings.useFixedSunriseLocation || settings.hasStoredLastKnownLocation

    private fun refreshListeners() {
        // 1. Light Sensor
        if (settings.nightMode == Settings.NightMode.LIGHT_SENSOR) {
            if (!isSensorRegistered && lightSensor != null && sensorManager != null) {
                sensorManager.registerListener(this, lightSensor, SensorManager.SENSOR_DELAY_NORMAL)
                isSensorRegistered = true
            }
        } else {
            if (isSensorRegistered) {
                sensorManager?.unregisterListener(this)
                isSensorRegistered = false
            }
        }

        // 2. Brightness Observer
        if (settings.nightMode == Settings.NightMode.SCREEN_BRIGHTNESS) {
            if (!isObserverRegistered) {
                context.contentResolver.registerContentObserver(
                    SystemSettings.System.getUriFor(SystemSettings.System.SCREEN_BRIGHTNESS),
                    false,
                    brightnessObserver
                )
                if (Build.VERSION.SDK_INT >= 28) {
                    context.contentResolver.registerContentObserver(
                        SystemSettings.System.getUriFor("screen_brightness_float"),
                        false,
                        brightnessObserver
                    )
                }
                isObserverRegistered = true
            }
        } else {
            if (isObserverRegistered) {
                context.contentResolver.unregisterContentObserver(brightnessObserver)
                isObserverRegistered = false
            }
        }

        // 3. Car Headlight Signal Observer (Settings.System.car_mode; mapping may be calibrated)
        if (settings.nightMode == Settings.NightMode.CAR_SIGNAL) {
            if (!isCarSignalObserverRegistered) {
                context.contentResolver.registerContentObserver(
                    SystemSettings.System.getUriFor("car_mode"),
                    false,
                    carSignalObserver
                )
                isCarSignalObserverRegistered = true
            }
        } else {
            if (isCarSignalObserverRegistered) {
                context.contentResolver.unregisterContentObserver(carSignalObserver)
                isCarSignalObserverRegistered = false
            }
        }

        // 5. System theme signal (the head unit's own theme key); follows the chosen profile
        val wantedSignalUri = if (settings.nightMode == Settings.NightMode.SYSTEM_SIGNAL) {
            try { settings.themeSignalProfile?.uri() } catch (_: Exception) { null }
        } else null
        if (themeSignalUri != wantedSignalUri) {
            if (themeSignalUri != null) {
                context.contentResolver.unregisterContentObserver(themeSignalObserver)
                themeSignalUri = null
            }
            if (wantedSignalUri != null) {
                try {
                    context.contentResolver.registerContentObserver(wantedSignalUri, false, themeSignalObserver)
                    themeSignalUri = wantedSignalUri
                } catch (e: Exception) {
                    AppLog.w("NightModeManager: cannot observe theme signal: ${e.message}")
                }
            }
        }

        // 4. System dark theme (also observed when CarPlay Auto has no place yet, until a location arrives)
        val needsSystemCallbacks = settings.nightMode == Settings.NightMode.SYSTEM ||
            (fallbackSystemWhenNoPlaceInAuto && settings.nightMode == Settings.NightMode.AUTO && !hasUsableAutoPlace())
        if (needsSystemCallbacks) {
            if (!isSystemCallbacksRegistered) {
                context.registerComponentCallbacks(systemThemeCallbacks)
                isSystemCallbacksRegistered = true
            }
        } else {
            if (isSystemCallbacksRegistered) {
                context.unregisterComponentCallbacks(systemThemeCallbacks)
                isSystemCallbacksRegistered = false
            }
        }
    }

    /** Evaluates the current night mode, returning null only when [suppressUnresolved] is enabled and the source has no real reading yet. */
    private fun evaluateNightMode(): Boolean? {
        val threshold = settings.nightModeThresholdLux
        val thresholdBrightness = settings.nightModeThresholdBrightness

        return when (settings.nightMode) {
            Settings.NightMode.LOCATION -> {
                com.andrerinas.openheadunit.location.GeofenceLocation
                    .resolveNight(context, settings)
            }
            Settings.NightMode.LIGHT_SENSOR -> {
                if (currentLux >= 0) {
                    val hyst = 10.0f // 5 Lux buffer
                    val currentIsNight = lastEmittedValue ?: false
                    if (currentIsNight) currentLux < (threshold + hyst) else currentLux < threshold
                } else {
                    if (suppressUnresolved) null else false
                }
            }
            Settings.NightMode.SCREEN_BRIGHTNESS -> {
                currentBrightness = readBrightness()
                if (currentBrightness >= 0) {
                    val hyst = 10
                    val currentIsNight = lastEmittedValue ?: false
                    val isNight = if (currentIsNight) {
                        currentBrightness < (thresholdBrightness + hyst)
                    } else {
                        currentBrightness < thresholdBrightness
                    }
                    AppLog.d("NightModeManager: SCREEN_BRIGHTNESS brightness=$currentBrightness threshold=$thresholdBrightness isNight=$isNight")
                    isNight
                } else {
                    AppLog.w("NightModeManager: SCREEN_BRIGHTNESS read failed; keeping previous state")
                    if (suppressUnresolved) null else (lastEmittedValue ?: false)
                }
            }
            Settings.NightMode.CAR_SIGNAL -> {
                val carMode = try {
                    SystemSettings.System.getInt(context.contentResolver, "car_mode")
                } catch (_: Exception) { -1 }
                if (carMode >= 0) {
                    val isNight = settings.resolveCarSignalNight(carMode)
                    AppLog.d("NightModeManager: CAR_SIGNAL car_mode=$carMode invert=${settings.carSignalInvert} isNight=$isNight")
                    isNight
                } else {
                    AppLog.w("NightModeManager: CAR_SIGNAL key 'car_mode' not present; keeping previous state")
                    if (suppressUnresolved) null else (lastEmittedValue ?: false)
                }
            }
            Settings.NightMode.SYSTEM_SIGNAL -> {
                val profile = settings.themeSignalProfile
                val value = profile?.read(context.contentResolver)
                val resolved = profile?.resolve(value)
                    ?: ThemeSignalProfile.wallpaperIsDark(context).takeIf { profile != null }
                AppLog.d("NightModeManager: SYSTEM_SIGNAL key=${profile?.key} value=$value resolved=$resolved")
                if (resolved != null) resolved else if (suppressUnresolved) null else (lastEmittedValue ?: false)
            }
            Settings.NightMode.SYSTEM -> {
                val isNight = systemDarkProvider()
                AppLog.d("NightModeManager: SYSTEM isNight=$isNight")
                isNight
            }
            Settings.NightMode.AUTO -> {
                if (fallbackSystemWhenNoPlaceInAuto && !hasUsableAutoPlace()) {
                    systemDarkProvider()
                } else {
                    nightModeCalculator.current
                }
            }
            else -> {
                nightModeCalculator.current
            }
        }
    }

    // Made public so Service can force an update
    fun update(debounce: Boolean = true) {
        val isNight = evaluateNightMode() ?: return

        // Apply
        if (debounce) {
            if (pendingValue != isNight) {
                pendingValue = isNight
                handler.removeCallbacks(debounceRunnable)
                handler.postDelayed(debounceRunnable, 2000)
            }
        } else {
            // Immediate update
            handler.removeCallbacks(debounceRunnable) // Cancel any pending debounce
            if (lastEmittedValue != isNight) {
                lastEmittedValue = isNight
                onUpdate(isNight)
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_LIGHT) {
            val newLux = event.values[0]
            
            // Only update if value changed significantly or it's the first reading
            if (kotlin.math.abs(newLux - currentLux) >= 1.0f || isFirstSensorReading) {
                currentLux = newLux
                nightModeCalculator.currentLux = currentLux
                
                if (isFirstSensorReading) {
                    isFirstSensorReading = false
                    update(debounce = false)
                } else {
                    update()
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun readBrightness(): Int {
        // On API 28+ (Android 9+) the brightness slider primarily writes to
        // `screen_brightness_float` (0.0..1.0). The legacy integer SCREEN_BRIGHTNESS
        // may be stale, missing (when slider hits 0), or driven by auto-brightness,
        // which on some Android 10 ROMs makes it diverge from the slider. Prefer the
        // float when available and fall back to the integer otherwise.
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                val f = SystemSettings.System.getFloat(
                    context.contentResolver, "screen_brightness_float"
                )
                if (!f.isNaN()) {
                    return (f * 255f).toInt().coerceIn(0, 255)
                }
            } catch (_: Exception) { /* fall through to integer */ }
        }
        return try {
            SystemSettings.System.getInt(
                context.contentResolver, SystemSettings.System.SCREEN_BRIGHTNESS
            ).coerceIn(0, 255)
        } catch (_: Exception) { -1 }
    }
}
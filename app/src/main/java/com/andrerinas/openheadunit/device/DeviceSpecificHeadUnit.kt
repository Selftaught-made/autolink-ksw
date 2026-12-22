package com.andrerinas.openheadunit.device

import android.content.Context
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswReverseCameraHack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswReverseSource
import com.andrerinas.openheadunit.utils.Settings

class DeviceSpecificHeadUnitSettings(context: Context) {
    private val preferences = context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)

    var modelKey: String
        get() = preferences.getString(KEY_MODEL, null) ?: "none"
        set(value) {
            preferences.edit().putString(KEY_MODEL, value).apply()
        }

    fun isEnabled(hack: DeviceHackDefinition): Boolean =
        preferences.getBoolean(hack.preferenceKey, false)

    fun setEnabled(hack: DeviceHackDefinition, enabled: Boolean) {
        preferences.edit().putBoolean(hack.preferenceKey, enabled).apply()
    }

    companion object {
        private const val KEY_MODEL = "device-specific-head-unit-model"
    }
}

data class DeviceHackDefinition(
    val id: String,
    val titleResId: Int,
    val descriptionResId: Int,
    val helpResId: Int? = null,
    val preferenceKey: String,
    val checkingResId: Int,
    val unavailableResId: Int,
    val isAvailable: (Context) -> Boolean,
    val scope: DeviceHackScope,
    val create: (Context, ProjectionVideoControl) -> DeviceHack
)

data class DeviceProfile(
    val id: String,
    val titleResId: Int,
    val hacks: List<DeviceHackDefinition>
)

object DeviceProfiles {
    val all = listOf(
        DeviceProfile("none", R.string.device_specific_model_none, emptyList()),
        DeviceProfile(
            "adayo_haval",
            R.string.device_specific_model_adayo_haval,
            listOf(DeviceHackDefinition(
                id = AdayoReverseCameraHack.ID,
                titleResId = R.string.device_specific_pause_projection_reverse,
                descriptionResId = R.string.device_specific_pause_projection_reverse_summary,
                helpResId = R.string.device_specific_pause_projection_reverse_help,
                // Keep the original preference key so existing installations retain their choice.
                preferenceKey = "device-specific-pause-projection-on-reverse",
                checkingResId = R.string.device_specific_mcu_checking,
                unavailableResId = R.string.device_specific_mcu_unavailable,
                isAvailable = { AdayoMcuGearSource.canAccessMcu() },
                scope = DeviceHackScope.PROJECTION_SESSION,
                create = { _, video -> AdayoReverseCameraHack(video) }
            ))
        ),
        DeviceProfile(
            "lynk_co",
            R.string.device_specific_model_lynk_co,
            listOf(DeviceHackDefinition(
                id = LynkCoWifiHack.ID,
                titleResId = R.string.device_specific_lynk_co_wifi,
                descriptionResId = R.string.device_specific_lynk_co_wifi_summary,
                helpResId = R.string.device_specific_lynk_co_wifi_help,
                preferenceKey = "device-specific-lynk-co-wifi-ipcp",
                checkingResId = R.string.device_specific_mcu_checking,
                unavailableResId = R.string.device_specific_mcu_unavailable,
                // Nothing to probe: the flag is either in this ROM's WifiManager or it is not,
                // and in the latter case the hack simply does nothing.
                isAvailable = { true },
                scope = DeviceHackScope.SERVICE,
                create = { context, _ -> LynkCoWifiHack(context) }
            ))
        ),
        DeviceProfile(
            "tengshi_mainui",
            R.string.device_specific_model_tengshi,
            listOf(DeviceHackDefinition(
                id = TengshiAudioHandbackHack.ID,
                titleResId = R.string.device_specific_tengshi_sound,
                descriptionResId = R.string.device_specific_tengshi_sound_summary,
                helpResId = R.string.device_specific_tengshi_sound_help,
                preferenceKey = "device-specific-tengshi-audio-handback",
                checkingResId = R.string.device_specific_mcu_checking,
                unavailableResId = R.string.device_specific_mcu_unavailable,
                // Nothing to probe: without MainUI the request is never sent.
                isAvailable = { true },
                // The projection screen can resume before the session starts, so not PROJECTION_SESSION.
                scope = DeviceHackScope.SERVICE,
                create = { _, _ -> TengshiAudioHandbackHack() }
            ), DeviceHackDefinition(
                id = TengshiReverseCameraHack.ID,
                titleResId = R.string.device_specific_pause_projection_reverse,
                descriptionResId = R.string.device_specific_pause_projection_reverse_summary,
                helpResId = R.string.device_specific_pause_projection_reverse_tengshi_help,
                preferenceKey = "device-specific-tengshi-pause-projection-on-reverse",
                checkingResId = R.string.device_specific_mainui_checking,
                unavailableResId = R.string.device_specific_mainui_unavailable,
                isAvailable = { TengshiMainUiReverseSource.canReach(it) },
                scope = DeviceHackScope.SERVICE,
                create = { context, video -> TengshiReverseCameraHack(video, TengshiMainUiReverseSource(context)) }
            ))
        )
    )

    /** Whether [id] is on for the selected model. A key left on under another model reads false. */
    fun isHackOn(settings: DeviceSpecificHeadUnitSettings, id: String): Boolean =
        selected(settings).hacks.any { it.id == id && settings.isEnabled(it) }

    fun selected(settings: DeviceSpecificHeadUnitSettings): DeviceProfile =
        all.firstOrNull { it.id == settings.modelKey } ?: all.first()

    fun enabledHacks(context: Context, settings: DeviceSpecificHeadUnitSettings): List<DeviceHackSpec> =
        selected(settings).hacks.filter { settings.isEnabled(it) }.map { hack ->
            DeviceHackSpec(hack.id, scope = hack.scope, create = { video -> hack.create(context, video) })
        } + automaticHacks(isHackOn(settings, TengshiReverseCameraHack.ID), KswReverseCameraHack.applies())

    /**
     * Hacks picked by the unit itself rather than by a model choice: the KSW reverse hold on a KSW unit, as it only
     * reads. Never beside the Tengshi reverse hold, as both arm the one [ReverseCameraHold].
     */
    internal fun automaticHacks(tengshiReverseOn: Boolean, kswUnit: Boolean): List<DeviceHackSpec> =
        if (tengshiReverseOn || !kswUnit) emptyList()
        else listOf(DeviceHackSpec(KswReverseCameraHack.ID) { KswReverseCameraHack(KswReverseSource()) })

    /** Whether some reverse source is configured for this unit, for the hold before it arms. */
    fun reverseHoldConfigured(settings: DeviceSpecificHeadUnitSettings): Boolean =
        isHackOn(settings, TengshiReverseCameraHack.ID) || KswReverseCameraHack.applies()
}

package com.andrerinas.openheadunit.connection.carplaynative

import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxMessages
import com.andrerinas.openheadunit.connection.carplaynative.airplay.InfoPlist
import com.andrerinas.openheadunit.utils.CarPlayDpiPolicy
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.SystemOptimizer

/** What this unit tells the phone about itself. */
class CarPlayNativeProduct(
    val name: String,
    val modelIdentifier: String,
    val manufacturer: String,
    val firmwareVersion: String,
    val hardwareVersion: String,
)

/**
 * User-configurable session options forwarded into the CarPlay `/info` plist.
 * Pure data class so unit tests can verify every setting without an Android Context.
 */
data class CarPlayNativeOptions(
    val rightHandDrive: Boolean = false,
    val nightMode: Boolean = false,
    val disableAudioOutput: Boolean = false,
    val fps: Int = DEFAULT_FPS,
    val overrideDpi: Int = 0,
    val displaySizePreset: SystemOptimizer.DisplaySizePreset? = null,
    val showOemIcon: Boolean = true,
    val oemIcons: List<InfoPlist.Icon> = emptyList(),
) {
    companion object {
        const val DEFAULT_FPS = 60
        const val MIN_FPS = 15
        const val MAX_FPS = 60

        fun fromSettings(
            settings: Settings,
            systemNightNow: Boolean,
            displaySizePreset: SystemOptimizer.DisplaySizePreset,
            oemIcons: List<InfoPlist.Icon> = emptyList(),
        ): CarPlayNativeOptions {
            val night = when (settings.nightMode) {
                Settings.NightMode.NIGHT -> true
                Settings.NightMode.DAY -> false
                else -> systemNightNow
            }
            val showOem = !settings.hideExitButton
            return CarPlayNativeOptions(
                rightHandDrive = settings.rightHandDrive,
                nightMode = night,
                disableAudioOutput = !settings.enableAudioSink,
                fps = settings.fpsLimit,
                overrideDpi = settings.carPlayDpi,
                displaySizePreset = displaySizePreset,
                showOemIcon = showOem,
                oemIcons = if (showOem) oemIcons else emptyList(),
            )
        }
    }
}

/**
 * Pure frame-rate policy for native CarPlay `/info` negotiation.
 *
 * When a hardware H.264 decoder explicitly reports `sustains == false` for a requested rate above
 * 30fps (e.g. Snapdragon 625 `OMX.qcom.video.decoder.avc` at `1920x720@60`):
 * - If 30fps is reported sustained (`sustainsCapFps == true`), step down to 30fps ([Reason.CAPPED_SUSTAINS_30]).
 * - If 30fps is also unreported or reported `false`, step down to 30fps as an explicit unverified
 *   conservative best-effort fallback ([Reason.CAPPED_BEST_EFFORT_UNPROVEN_30]) rather than advertising
 *   a 60fps rate the decoder explicitly reported it cannot sustain. Callers log a warning so hardware
 *   validation is never mistaken for proven 30fps support.
 * - Unknown (`null`) or `true` at the requested rate leaves the user's rate untouched.
 */
object CarPlayFpsPolicy {
    const val CAP_FPS = 30

    enum class Reason {
        WITHIN_CAP,
        REQUESTED_SUSTAINED,
        CAPABILITY_UNKNOWN,
        CAPPED_SUSTAINS_30,
        CAPPED_BEST_EFFORT_UNPROVEN_30,
    }

    data class Decision(val fps: Int, val reason: Reason)

    fun decide(
        requestedFps: Int,
        sustainsRequestedFps: Boolean? = null,
        sustainsCapFps: Boolean? = null,
    ): Decision {
        val clamped = requestedFps.coerceIn(CarPlayNativeOptions.MIN_FPS, CarPlayNativeOptions.MAX_FPS)
        if (clamped <= CAP_FPS) return Decision(clamped, Reason.WITHIN_CAP)
        return when (sustainsRequestedFps) {
            true -> Decision(clamped, Reason.REQUESTED_SUSTAINED)
            null -> Decision(clamped, Reason.CAPABILITY_UNKNOWN)
            false -> if (sustainsCapFps == true) {
                Decision(CAP_FPS, Reason.CAPPED_SUSTAINS_30)
            } else {
                Decision(CAP_FPS, Reason.CAPPED_BEST_EFFORT_UNPROVEN_30)
            }
        }
    }

    fun effectiveFps(
        requestedFps: Int,
        sustainsRequestedFps: Boolean? = null,
        sustainsCapFps: Boolean? = null,
    ): Int = decide(requestedFps, sustainsRequestedFps, sustainsCapFps).fps
}

/** The /info input of a session. Stage 2 plays media in LPCM only, so it offers no HEVC, no cluster, no AAC on 102 and no Opus; over Wi-Fi it has both. */
object CarPlayNativeInfo {
    const val SOURCE_VERSION = "950.7.1"
    const val WIRELESS_SOURCE_VERSION = "320.17"
    private const val ENTERTAINMENT_SAMPLE_RATE = 48_000

    fun config(
        product: CarPlayNativeProduct,
        deviceId: String,
        displayWidth: Int,
        displayHeight: Int,
        densityDpi: Int,
        options: CarPlayNativeOptions = CarPlayNativeOptions(),
        wireless: Boolean = false,
        offerOpus: Boolean = false,
        offerEld: Boolean = true,
        eldOutput: Boolean = true,
        overKswModule: Boolean = false,
        sustainsRequestedFps: Boolean? = null,
        sustains30Fps: Boolean? = null,
    ): InfoPlist.Config {
        val (width, height) = CarPlayBoxMessages.openSize(displayWidth, displayHeight)
        val effectiveDpi = CarPlayDpiPolicy.effectiveDpi(
            storedCarPlayDpi = options.overrideDpi,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            systemDensityDpi = densityDpi,
            preset = options.displaySizePreset,
        )
        val effectiveFps = CarPlayFpsPolicy.effectiveFps(
            requestedFps = options.fps,
            sustainsRequestedFps = sustainsRequestedFps,
            sustainsCapFps = sustains30Fps,
        ).toLong()
        return InfoPlist.Config(
            deviceName = product.name,
            deviceId = deviceId,
            btMac = deviceId,
            sourceVersion = if (wireless) WIRELESS_SOURCE_VERSION else SOURCE_VERSION,
            model = product.modelIdentifier,
            manufacturer = product.manufacturer,
            hevc = false,
            main = InfoPlist.Display(
                widthPixels = width.toLong(),
                heightPixels = height.toLong(),
                widthPhysicalMm = InfoPlist.mmAtDpi(width.toLong(), effectiveDpi.toDouble()),
                fps = effectiveFps,
                viewArea = InfoPlist.Insets(),
                uiNight = options.nightMode,
                mapNight = options.nightMode,
            ),
            cluster = null,
            entertainmentSampleRate = ENTERTAINMENT_SAMPLE_RATE,
            disableAudioOutput = options.disableAudioOutput,
            oemLabel = product.name,
            icons = if (options.showOemIcon) options.oemIcons else emptyList(),
            rightHandDrive = options.rightHandDrive,
            appearanceSetting = 1,
            offerMainHighMedia = wireless,
            offerOpus = offerOpus,
            offerEld = offerEld,
            eldOutput = eldOutput,
            wirelessMediaAudio = wireless,
            kswMainMedia = wireless && overKswModule && !options.disableAudioOutput,
            kswModule = wireless && overKswModule,
        )
    }
}

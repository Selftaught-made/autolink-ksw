// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayAudioRouting
import com.andrerinas.openheadunit.connection.carplaynative.airplay.InfoPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Aligns KSW wireless CarPlay `/info`, mDNS, and iAP2 `StartSession` metadata with the LIVI
 * reference handshake (`features = InfoPlist.FEATURES`, `sourceVersion = 950.7.1`,
 * `keepAliveLowPower = true`, 48 kHz AAC-LC media + multi-rate PCM/Opus audio formats).
 *
 * Follows LIVI (https://github.com/f-io/LIVI), crate `livi-cp` (`info.rs`) and `livi-core-proto`
 * (`features.rs`), and xcertplay (`AirPlayInfoPlist.kt`).
 */
internal object KswAudioProfile {
    const val SOURCE_VERSION = CarPlayNativeInfo.SOURCE_VERSION
    const val MDNS_FEATURES = "0x44540380,0x61"
    const val MDNS_PROTOCOL_VERSION = "1.1"
    const val PCM = 0xc3fcL
    const val MONO = 0x4154L
    const val MEDIA_AAC_48K = 0x800000L
    private const val OPUS = 0x70000000L
    private val LEGACY_KEYS = setOf("protocolVersion", "limitedUI")

    fun eligible(config: InfoPlist.Config): Boolean =
        config.kswMainMedia &&
            config.wirelessMediaAudio &&
            !config.disableAudioOutput &&
            config.entertainmentSampleRate == 48000 &&
            config.offerOpus

    fun supported(check: (rate: Int, channels: Int, input: Boolean) -> Boolean): Boolean {
        for (shift in 2..15) {
            val bit = 1L shl shift
            if (bit and PCM == 0L) continue
            val format = AirPlayAudioRouting.formatFor(bit)
            if (format.codec != AirPlayAudioRouting.Codec.LPCM ||
                format.sampleRate == 44100 ||
                !check(format.sampleRate, format.channels, false)
            ) {
                return false
            }
            if (bit and MONO != 0L && (format.channels != 1 || !check(format.sampleRate, 1, true))) {
                return false
            }
        }
        return true
    }

    fun platformSupportsPcm(): Boolean = supported { rate, channels, input ->
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val min = if (input) {
            AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, encoding)
        } else {
            AudioTrack.getMinBufferSize(
                rate,
                if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO,
                encoding,
            )
        }
        if (min <= 0) AppLog.w("KswCarPlay: unsupported PCM rate=$rate channels=$channels input=$input")
        min > 0
    }

    fun encode(config: InfoPlist.Config, pcmSupported: Boolean): ByteArray =
        if (pcmSupported && eligible(config)) {
            BinaryPlist.encode(apply(InfoPlist.build(config, referenceAudio = true)))
        } else {
            InfoPlist.encode(config, referenceAudio = true)
        }

    private fun apply(base: PlistValue.Dict): PlistValue.Dict {
        val rows = base["audioFormats"]?.asItems ?: return base
        val updated = rows.map { item ->
            val row = item as PlistValue.Dict
            val type = row["type"]?.asLong
            val purpose = row["audioType"]?.asText
            if (type == 102L && purpose == "media") {
                return@map PlistValue.Dict(row.entries.map { field ->
                    if (field.first == "audioOutputFormats") field.first to PlistValue.Integer(MEDIA_AAC_48K) else field
                })
            }
            val extra = when (purpose) {
                "compatibility" -> 0L
                "default" -> OPUS
                "alert", "telephony", "speechRecognition" -> if (type == 100L) OPUS else return@map item
                else -> return@map item
            }
            if (type != 100L && type != 101L) return@map item
            val output = if (purpose == "telephony" || purpose == "speechRecognition") MONO else PCM
            PlistValue.Dict(row.entries.map { (key, value) ->
                key to when (key) {
                    "audioOutputFormats" -> PlistValue.Integer(output or extra)
                    "audioInputFormats" -> PlistValue.Integer(MONO or extra)
                    else -> value
                }
            })
        }
        return PlistValue.Dict(base.entries.mapNotNull {
            when {
                it.first in LEGACY_KEYS -> null
                it.first == "audioFormats" -> it.first to PlistValue.Items(updated)
                it.first == "keepAliveLowPower" -> it.first to PlistValue.Bool(true)
                it.first == "sourceVersion" -> it.first to PlistValue.Text(SOURCE_VERSION)
                it.first == "features" -> it.first to PlistValue.Integer(InfoPlist.FEATURES)
                else -> it
            }
        })
    }
}

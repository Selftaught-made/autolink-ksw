// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeProduct
import com.andrerinas.openheadunit.connection.carplaynative.airplay.InfoPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KswAudioProfileTest {
    private val product = CarPlayNativeProduct("Open Headunit", "OHU", "Open Headunit", "4.2.1", "1")

    private fun kswConfig(
        offerOpus: Boolean = true,
        disableAudioOutput: Boolean = false,
        overKswModule: Boolean = true,
    ): InfoPlist.Config = CarPlayNativeInfo.config(
        product = product,
        deviceId = "AA:BB:CC:DD:EE:FF",
        displayWidth = 1920,
        displayHeight = 720,
        densityDpi = 240,
        options = CarPlayNativeOptions(disableAudioOutput = disableAudioOutput),
        wireless = true,
        offerOpus = offerOpus,
        offerEld = false,
        eldOutput = false,
        overKswModule = overKswModule,
    )

    @Test
    fun encodeMatchesValidatedLiviHandshakeWhenPcmSupported() {
        val bytes = KswAudioProfile.encode(kswConfig(), pcmSupported = true)
        val root = BinaryPlist.decode(bytes) as PlistValue.Dict

        assertEquals(CarPlayNativeInfo.SOURCE_VERSION, root["sourceVersion"]?.asText)
        assertEquals("950.7.1", root["sourceVersion"]?.asText)
        assertEquals(InfoPlist.FEATURES, root["features"]?.asLong)
        assertEquals(0x6144540380L, root["features"]?.asLong)
        assertEquals(true, root["keepAliveLowPower"]?.asBool)
        assertNull(root["protocolVersion"])
        assertNull(root["limitedUI"])

        val rows = root["audioFormats"]!!.asItems!!.map { it as PlistValue.Dict }
        fun row(type: Long, purpose: String) =
            rows.single { it["type"]?.asLong == type && it["audioType"]?.asText == purpose }

        // Dedicated media streams: type 100 48kHz stereo PCM, type 102 48kHz AAC-LC only (0x800000)
        assertEquals(0x8000L, row(100L, "media")["audioOutputFormats"]?.asLong)
        assertEquals(0x800000L, row(102L, "media")["audioOutputFormats"]?.asLong)

        // Compatibility & default rows on types 100 (duplex) and 101 (output-only)
        assertEquals(0xc3fcL, row(100L, "compatibility")["audioOutputFormats"]?.asLong)
        assertEquals(0x4154L, row(100L, "compatibility")["audioInputFormats"]?.asLong)
        assertEquals(0x7000c3fcL, row(100L, "default")["audioOutputFormats"]?.asLong)
        assertEquals(0x70004154L, row(100L, "default")["audioInputFormats"]?.asLong)
        assertEquals(0xc3fcL, row(101L, "compatibility")["audioOutputFormats"]?.asLong)
        assertNull(row(101L, "compatibility")["audioInputFormats"])
        assertEquals(0x7000c3fcL, row(101L, "default")["audioOutputFormats"]?.asLong)
        assertNull(row(101L, "default")["audioInputFormats"])

        // Alert (output-only), telephony (duplex), and speechRecognition (duplex) on type 100
        assertEquals(0x7000c3fcL, row(100L, "alert")["audioOutputFormats"]?.asLong)
        assertNull(row(100L, "alert")["audioInputFormats"])
        assertEquals(0x70004154L, row(100L, "telephony")["audioOutputFormats"]?.asLong)
        assertEquals(0x70004154L, row(100L, "telephony")["audioInputFormats"]?.asLong)
        assertEquals(0x70004154L, row(100L, "speechRecognition")["audioOutputFormats"]?.asLong)
        assertEquals(0x70004154L, row(100L, "speechRecognition")["audioInputFormats"]?.asLong)
    }

    @Test
    fun fallsBackToReferenceEncodeWhenPcmUnsupportedOrIneligible() {
        val cfg = kswConfig()
        val fallback = KswAudioProfile.encode(cfg, pcmSupported = false)
        assertTrue(fallback.contentEquals(InfoPlist.encode(cfg, referenceAudio = true)))

        assertFalse(KswAudioProfile.eligible(kswConfig(offerOpus = false)))
        assertFalse(KswAudioProfile.eligible(kswConfig(disableAudioOutput = true)))
        assertFalse(KswAudioProfile.eligible(kswConfig(overKswModule = false)))
    }

    @Test
    fun supportedRejectsMissingOutputOrMonoInput() {
        assertTrue(KswAudioProfile.supported { _, _, _ -> true })
        assertFalse(KswAudioProfile.supported { rate, _, input -> !(rate == 16000 && input) })
        assertFalse(KswAudioProfile.supported { rate, ch, input -> !(rate == 48000 && ch == 2 && !input) })
    }
}

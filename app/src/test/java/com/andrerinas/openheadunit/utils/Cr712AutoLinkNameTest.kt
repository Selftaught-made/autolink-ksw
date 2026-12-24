// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.utils

import android.app.Application
import android.content.Context
import android.os.Build
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.HfpAtResponder
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zbt.ZbtProbe
import com.andrerinas.openheadunit.main.OnboardingActivity
import com.andrerinas.openheadunit.secondscreen.rtp.RtpDestinationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * CR7-12 tests: rename visible "Open Headunit" / "OpenHU" strings to "AutoLink", migrate default
 * vehicleDisplayName on read & settings restore while preserving user-customized names, keep
 * OpenHeadunit1,1 / credits / licence / ESP32 relay / OpenHeadunitLogs / upstream links untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr712AutoLinkNameTest {

    @Test
    fun `vehicleDisplayName defaults to AutoLink, migrates old default on read and restore, and preserves custom names`() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val settings = Settings(ctx)

        // Fresh default is AutoLink
        assertEquals("AutoLink", settings.vehicleDisplayName)

        // Old saved default "Open Headunit" migrates automatically to "AutoLink"
        prefs.edit().putString("vehicle-display-name", "Open Headunit").commit()
        assertEquals("AutoLink", settings.vehicleDisplayName)

        // User-customized vehicle name survives read
        prefs.edit().putString("vehicle-display-name", "My Custom Car").commit()
        assertEquals("My Custom Car", settings.vehicleDisplayName)

        // Backup restore containing old default "Open Headunit" migrates to "AutoLink"
        val oldDefaultJson = """{"format":"${SettingsBackupManager.FORMAT}","version":1,"settings":{"vehicle-display-name":"Open Headunit"}}"""
        SettingsBackupManager.importFromJson(ctx, oldDefaultJson, applyTheme = false)
        assertEquals("AutoLink", settings.vehicleDisplayName)

        // Backup restore containing custom vehicle name preserves it
        val customJson = """{"format":"${SettingsBackupManager.FORMAT}","version":1,"settings":{"vehicle-display-name":"Touring Wagon"}}"""
        SettingsBackupManager.importFromJson(ctx, customJson, applyTheme = false)
        assertEquals("Touring Wagon", settings.vehicleDisplayName)
    }

    @Test
    fun `HFP AT responder, RTP SDP, ZbtProbe verdicts, and OnboardingActivity NOT_A_MANUFACTURER use AutoLink`() {
        assertEquals(listOf("""+CGMI: "AutoLink"""", "OK"), HfpAtResponder.responsesFor("AT+CGMI"))
        assertEquals(listOf("""+CGMM: "AutoLink"""", "OK"), HfpAtResponder.responsesFor("AT+CGMM"))
        assertTrue(RtpDestinationPolicy.sdp("127.0.0.1", 5000).contains("s=AutoLink second screen"))
        assertTrue(ZbtProbe.busyCarrierVerdict().startsWith("AutoLink "))
        assertTrue(ZbtProbe.carrierTookOverVerdict().startsWith("AutoLink "))

        val notMfgField = OnboardingActivity::class.java.getDeclaredField("NOT_A_MANUFACTURER").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val notMfg = notMfgField.get(null) as Set<String>
        assertTrue("NOT_A_MANUFACTURER must include autolink", "autolink" in notMfg)
        assertTrue("NOT_A_MANUFACTURER must keep open headunit", "open headunit" in notMfg)
    }

    @Test
    fun `visible string resources contain no old Open Headunit or OpenHU name outside explicit keep list`() {
        val allowedNames = setOf(
            // Credits, licence, modified-fork notice, upstream URLs
            "about_carplay_credit",
            "about_license_summary",
            "about_fork_notice",
            "about_credits",
            "about_copyright",
            "about_open_source",
            "github_issues_url",
            "rename_notice_title",
            "rename_notice_message",
            // Log folder OpenHeadunitLogs
            "log_location_help",
            "export_logs_help",
            "logs_exported_to",
            // ESP32 relay BLE/BT names OpenHU-BT-Relay*
            "bt_relay_help",
            "bt_relay_scan_help",
            "bt_relay_setup_help",
            "esp32_relay_name",
        )
        val resDir = File("src/main/res/values")
        val files = listOf(File(resDir, "strings.xml"), File(resDir, "strings_executive.xml")).filter { it.exists() }
        assertTrue("expected values/strings.xml to exist", files.isNotEmpty())
        val offenders = mutableListOf<String>()
        val dbf = DocumentBuilderFactory.newInstance()
        for (file in files) {
            val doc = dbf.newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i)
                val name = el.attributes?.getNamedItem("name")?.nodeValue ?: continue
                if (name in allowedNames) continue
                val text = el.textContent ?: continue
                // Skip strings that ONLY mention kept identifiers (OpenHU-BT-Relay, OpenHeadunitLogs, github.com/..., credits/fork/licence)
                val stripped = text
                    .replace(Regex("OpenHU-BT-Relay[\\w-]*"), "")
                    .replace("OpenHeadunitLogs", "")
                    .replace(Regex("https?://\\S+"), "")
                val isCreditOrLicense = name.contains("credit", ignoreCase = true) ||
                    name.contains("license", ignoreCase = true) ||
                    name.contains("licence", ignoreCase = true) ||
                    name.contains("copyright", ignoreCase = true) ||
                    name.contains("fork", ignoreCase = true)
                if (isCreditOrLicense) continue
                if (stripped.contains("Open Headunit", ignoreCase = true) ||
                    stripped.contains("OpenHeadunit", ignoreCase = true) ||
                    Regex("\\bOpenHU\\b", RegexOption.IGNORE_CASE).containsMatchIn(stripped)
                ) {
                    offenders += "${file.name}:$name = $text"
                }
            }
        }
        assertTrue("Found old app name in visible strings:\n${offenders.joinToString("\n")}", offenders.isEmpty())
    }
}

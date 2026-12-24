package com.andrerinas.openheadunit.connection.usb

import android.app.Application
import android.content.Context
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.Settings.ConnectionKind
import com.andrerinas.openheadunit.utils.Settings.ConnectionMode
import com.andrerinas.openheadunit.utils.SettingsBackupManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@ConscryptMode(ConscryptMode.Mode.OFF)
class Up04UsbSelectionGateTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val oldClock = UsbUserAsk.clock
    private var nowMs = 1_000L

    @Before
    fun setUp() {
        UsbUserAsk.clock = { nowMs }
        UsbUserAsk.resetForTest()
    }

    @After
    fun tearDown() {
        UsbUserAsk.resetForTest()
        UsbUserAsk.clock = oldClock
    }

    @Test
    fun `wifi only refuses a charging phone while empty selection and explicit user request still connect`() {
        val settings = Settings(context)
        settings.connectionModes = setOf(ConnectionMode.WIFI)
        assertFalse(settings.showsUsb())
        assertFalse(Settings.isUsbSelected(context))

        // Charging phone plugged in automatically: refused.
        assertEquals(
            UsbSelectionPolicy.AutoVerdict.REFUSE,
            UsbSelectionPolicy.automaticVerdict(
                usbSelected = settings.showsUsb(),
                userRequested = false,
                userAskAgeMs = UsbUserAsk.ageMs(),
            )
        )
        assertTrue(UsbSelectionPolicy.refusesRequest(usbSelected = settings.showsUsb(), userRequested = true, usbNamed = false))

        // User explicitly asks for USB: allowed immediately and via UsbUserAsk during re-enumeration.
        assertEquals(
            UsbSelectionPolicy.AutoVerdict.PASS,
            UsbSelectionPolicy.automaticVerdict(
                usbSelected = settings.showsUsb(),
                userRequested = true,
                userAskAgeMs = UsbUserAsk.ageMs(),
            )
        )
        assertFalse(UsbSelectionPolicy.refusesRequest(usbSelected = settings.showsUsb(), userRequested = true, usbNamed = true))

        UsbUserAsk.stamp()
        nowMs += 5_000L
        assertEquals(
            UsbSelectionPolicy.AutoVerdict.PASS_ON_ASK,
            UsbSelectionPolicy.automaticVerdict(
                usbSelected = settings.showsUsb(),
                userRequested = false,
                userAskAgeMs = UsbUserAsk.ageMs(),
            )
        )
        nowMs += UsbSelectionPolicy.USER_ASK_WINDOW_MS + 1L
        assertEquals(
            UsbSelectionPolicy.AutoVerdict.REFUSE,
            UsbSelectionPolicy.automaticVerdict(
                usbSelected = settings.showsUsb(),
                userRequested = false,
                userAskAgeMs = UsbUserAsk.ageMs(),
            )
        )

        // Empty selection means nothing chosen yet -> USB is still allowed.
        settings.connectionModes = emptySet()
        assertTrue(settings.showsUsb())
        assertTrue(Settings.isUsbSelected(context))
        assertEquals(
            UsbSelectionPolicy.AutoVerdict.PASS,
            UsbSelectionPolicy.automaticVerdict(
                usbSelected = settings.showsUsb(),
                userRequested = false,
                userAskAgeMs = null,
            )
        )
    }

    @Test
    fun `settings restore keeps credential and locked-boot copies equal`() {
        val settings = Settings(context)
        settings.connectionModes = setOf(ConnectionMode.WIFI)
        assertFalse(settings.showsUsb())
        assertFalse(Settings.isUsbSelected(context))
        val wifiOnlyBackup = SettingsBackupManager.exportFromContext(context)

        settings.connectionModes = setOf(ConnectionMode.USB, ConnectionMode.WIFI)
        assertTrue(settings.showsUsb())
        assertTrue(Settings.isUsbSelected(context))
        val withUsbBackup = SettingsBackupManager.exportFromContext(context)

        // Restoring Wi-Fi only updates the locked-boot mirror to false.
        SettingsBackupManager.importFromJson(context, wifiOnlyBackup, applyTheme = false)
        assertFalse(settings.showsUsb())
        assertEquals(settings.showsUsb(), Settings.isUsbSelected(context))

        // Restoring USB+Wi-Fi updates the locked-boot mirror back to true.
        SettingsBackupManager.importFromJson(context, withUsbBackup, applyTheme = false)
        assertTrue(settings.showsUsb())
        assertEquals(settings.showsUsb(), Settings.isUsbSelected(context))
    }

    @Test
    fun `updating an existing install with USB chosen keeps USB allowed`() {
        val settings = Settings(context)
        // Legacy install before connection-modes existed with USB_CABLE chosen.
        settings.primaryConnection = ConnectionKind.USB_CABLE
        assertTrue(settings.showsUsb())
        assertTrue(Settings.isUsbSelected(context))
    }
}

package com.andrerinas.openheadunit.aap

import android.os.SystemClock
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.messages.VideoFocusEvent
import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.andrerinas.openheadunit.decoder.audio.MicRecorder
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class Up02VideoFocusExitTest {

    private val oldLogger = AppLog.LOGGER

    @Before
    fun setUp() {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) = Unit
        }
        AapProjectionActivity.userMovedToHome = false
        AapProjectionActivity.coveredByOtherApp = false
    }

    @After
    fun tearDown() {
        AapProjectionActivity.userMovedToHome = false
        AapProjectionActivity.coveredByOtherApp = false
        AppLog.LOGGER = oldLogger
    }

    private fun runExitAction(action: Settings.ExitAction): List<AapMessage> =
        mockStatic(SystemClock::class.java).use {
            val settings = mock<Settings>()
            whenever(settings.aaExitAction).thenReturn(action)
            val component = mock<AppComponent>()
            whenever(component.settings).thenReturn(settings)
            val app = mock<App>()
            App::class.java.getDeclaredField("component\$delegate")
                .apply { isAccessible = true }
                .set(app, lazyOf(component))
            whenever(app.applicationContext).thenReturn(app)

            val transport = mock<AapTransport>()
            whenever(transport.context).thenReturn(app)
            val sent = mutableListOf<AapMessage>()
            doAnswer { inv ->
                sent += inv.arguments[0] as AapMessage
                Unit
            }.whenever(transport).send(any<AapMessage>())

            val control = AapControlMedia(transport, mock<MicRecorder>(), mock<AapAudio>())
            val req = Media.VideoFocusRequestNotification.newBuilder()
                .setMode(Media.VideoFocusMode.VIDEO_FOCUS_NATIVE)
                .build()
            val msg = AapMessage(
                Channel.ID_VID,
                Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_REQUEST_VALUE,
                req
            )
            control.execute(msg)
            sent
        }

    @Test
    fun `leaving to App Home via AA car icon releases video focus`() {
        val sent = runExitAction(Settings.ExitAction.APP_HOME)
        assertEquals(1, sent.size)
        val focus = sent.single()
        assertTrue(focus is VideoFocusEvent)
        val proto = focus.parse(Media.VideoFocusNotification.newBuilder()).build()
        assertEquals(Media.VideoFocusMode.VIDEO_FOCUS_NATIVE, proto.mode)
        assertTrue(!proto.unsolicited)
        assertTrue(AapProjectionActivity.userMovedToHome)
    }

    @Test
    fun `leaving to OEM launcher via AA car icon releases video focus`() {
        val sent = runExitAction(Settings.ExitAction.OEM_LAUNCHER)
        assertEquals(1, sent.size)
        val focus = sent.single()
        assertTrue(focus is VideoFocusEvent)
        val proto = focus.parse(Media.VideoFocusNotification.newBuilder()).build()
        assertEquals(Media.VideoFocusMode.VIDEO_FOCUS_NATIVE, proto.mode)
        assertTrue(!proto.unsolicited)
        assertTrue(AapProjectionActivity.userMovedToHome)
    }

    @Test
    fun `leaving by tiles or home releases video focus while reverse camera, call screen and keyboard do not`() {
        var now = 10_000L
        val reverseHold = ReverseCameraHold()
        reverseHold.arm(now, freshMs = 5_000L)

        // Reverse camera engaged: must NOT release video focus even with no recent touch.
        reverseHold.record(1, now)
        assertFalse(
            VideoFocusReleasePolicy.shouldReleaseOnSurfaceLost(
                coverFollowsTouch = false,
                sessionConnected = true,
                activityEnding = false,
                pipActive = false,
                focusCycleInFlight = false,
                userMovedToHome = false,
                reverseCameraActive = reverseHold.status(now) == ReverseCameraHold.Status.REVERSE,
                callScreenActive = false,
            )
        )

        // Reverse clears on the controlled clock.
        now += 1_000L
        reverseHold.record(0, now)
        assertEquals(ReverseCameraHold.Status.NOT_REVERSE, reverseHold.status(now))

        // Call screen covering projection: must NOT release video focus.
        assertFalse(
            VideoFocusReleasePolicy.shouldReleaseOnSurfaceLost(
                coverFollowsTouch = false,
                sessionConnected = true,
                activityEnding = false,
                pipActive = false,
                focusCycleInFlight = false,
                userMovedToHome = false,
                reverseCameraActive = false,
                callScreenActive = true,
            )
        )

        // Phone keyboard covering projection right after a touch: must NOT release video focus.
        assertFalse(
            VideoFocusReleasePolicy.shouldReleaseOnSurfaceLost(
                coverFollowsTouch = VideoFocusReleasePolicy.coverFollowsTouch(now - 500L, now),
                sessionConnected = true,
                activityEnding = false,
                pipActive = false,
                focusCycleInFlight = false,
                userMovedToHome = false,
                reverseCameraActive = false,
                callScreenActive = false,
            )
        )

        // Leaving to tiles / App Home right after a touch: MUST release video focus.
        assertTrue(
            VideoFocusReleasePolicy.shouldReleaseOnSurfaceLost(
                coverFollowsTouch = VideoFocusReleasePolicy.coverFollowsTouch(now - 500L, now),
                sessionConnected = true,
                activityEnding = false,
                pipActive = false,
                focusCycleInFlight = false,
                userMovedToHome = true,
                reverseCameraActive = false,
                callScreenActive = false,
            )
        )
    }
}

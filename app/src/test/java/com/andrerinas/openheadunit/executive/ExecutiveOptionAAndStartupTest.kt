// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.main.MainViewModel
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class ExecutiveOptionAAndStartupTest {

    @Test
    fun `splash overlay is skipped when Executive Launcher is enabled and preserved when OFF`() {
        assertTrue(
            "Executive Launcher ON must skip OpenHU splash overlay",
            MainActivity.shouldSkipSplashOverlay(launchSource = null, executiveLauncherEnabled = true),
        )
        assertTrue(
            "Boot auto-start with Executive Launcher ON must skip OpenHU splash overlay",
            MainActivity.shouldSkipSplashOverlay(launchSource = "Boot auto-start", executiveLauncherEnabled = true),
        )
        assertTrue(
            "Bluetooth auto-start must still skip splash overlay when Executive Launcher is OFF",
            MainActivity.shouldSkipSplashOverlay(
                launchSource = MainActivity.LAUNCH_SOURCE_BLUETOOTH,
                executiveLauncherEnabled = false,
            ),
        )
        assertFalse(
            "Normal launch with Executive Launcher OFF must preserve classic splash overlay",
            MainActivity.shouldSkipSplashOverlay(launchSource = null, executiveLauncherEnabled = false),
        )
    }

    @Test
    fun `shouldShowDeviceLabel suppresses blank and protocol-duplicate labels while keeping custom names`() {
        assertFalse(ExecutiveLauncherFragment.shouldShowDeviceLabel(null, ProjectionProtocol.ANDROID_AUTO))
        assertFalse(ExecutiveLauncherFragment.shouldShowDeviceLabel("   ", ProjectionProtocol.ANDROID_AUTO))
        assertFalse(ExecutiveLauncherFragment.shouldShowDeviceLabel("Android Auto", ProjectionProtocol.ANDROID_AUTO))
        assertFalse(ExecutiveLauncherFragment.shouldShowDeviceLabel(" android auto ", ProjectionProtocol.ANDROID_AUTO))
        assertFalse(ExecutiveLauncherFragment.shouldShowDeviceLabel("CarPlay", ProjectionProtocol.CARPLAY))
        assertFalse(ExecutiveLauncherFragment.shouldShowDeviceLabel("carplay", ProjectionProtocol.CARPLAY))

        assertTrue(ExecutiveLauncherFragment.shouldShowDeviceLabel("Android Phone", ProjectionProtocol.ANDROID_AUTO))
        assertTrue(ExecutiveLauncherFragment.shouldShowDeviceLabel("Driver B iPhone", ProjectionProtocol.CARPLAY))
    }

    @Test
    @Config(qualifiers = "w1280dp-h480dp-hdpi")
    fun `Executive Option A header removes OpenHU branding, enlarges clock, and applies Option A palette`() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.setTheme(R.style.AppTheme)
        val root = LayoutInflater.from(ctx).inflate(R.layout.fragment_executive_launcher, null) as FrameLayout

        val primary = root.findViewById<TextView>(R.id.exec_brand_primary)
        val accent = root.findViewById<TextView>(R.id.exec_brand_accent)
        val subtitle = root.findViewById<TextView>(R.id.exec_brand_subtitle)
        val clock = root.findViewById<TextClock>(R.id.exec_clock)
        val hairline = root.findViewById<View>(R.id.exec_ambient_hairline)

        assertEquals("BMW", primary.text.toString())
        assertEquals("X5", accent.text.toString())
        assertEquals(View.GONE, subtitle.visibility)
        assertEquals("h:mm a", clock.format12Hour?.toString())
        assertEquals("h:mm a", clock.format24Hour?.toString())
        val expectedMinClockPx = 26f * ctx.resources.displayMetrics.scaledDensity
        assertTrue(
            "Enlarged clock textSize (${clock.textSize}px) should be >= ${expectedMinClockPx}px",
            clock.textSize >= expectedMinClockPx,
        )
        assertNotNull(hairline)
        assertEquals(View.VISIBLE, hairline.visibility)

        assertEquals(Color.parseColor("#07090E"), ContextCompat.getColor(ctx, R.color.exec_bg_top))
        assertEquals(Color.parseColor("#78D5FF"), ContextCompat.getColor(ctx, R.color.exec_text_accent))
        assertEquals(Color.parseColor("#E3CAA0"), ContextCompat.getColor(ctx, R.color.exec_card_border_active))
    }

    @Test
    @Config(qualifiers = "w1280dp-h480dp-hdpi")
    fun `Executive tile layout contains authentic AA and CarPlay vector drawables and keeps badge ID`() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.setTheme(R.style.AppTheme)
        val tile = LayoutInflater.from(ctx).inflate(R.layout.item_executive_profile_tile, null) as FrameLayout

        val icon = tile.findViewById<ImageView>(R.id.exec_tile_protocol_icon)
        val badge = tile.findViewById<TextView>(R.id.exec_tile_protocol_badge)
        assertNotNull("Protocol icon ImageView must exist", icon)
        assertNotNull("Legacy badge TextView ID must be preserved", badge)
        assertEquals(View.GONE, badge.visibility)

        assertNotNull(ContextCompat.getDrawable(ctx, R.drawable.ic_executive_logo_aa))
        assertNotNull(ContextCompat.getDrawable(ctx, R.drawable.ic_executive_logo_cp))
    }

    @Test
    fun `AppComponent initializes heavy subsystems lazily so suExecutor does not construct VideoDecoder or CommManager`() {
        val fakeApp = org.mockito.kotlin.mock<App>()
        val component = AppComponent(fakeApp)

        // Accessing suExecutor alone must not initialize videoDecoder, commManager, or executiveLauncher.
        assertNotNull(component.suExecutor)

        fun isLazyInitialized(fieldName: String): Boolean {
            val f = AppComponent::class.java.getDeclaredField("${fieldName}\$delegate")
            f.isAccessible = true
            val lazy = f.get(component) as Lazy<*>
            return lazy.isInitialized()
        }

        assertTrue("suExecutor should be initialized after access", isLazyInitialized("suExecutor"))
        assertFalse("videoDecoder must stay uninitialized during cold App.onCreate", isLazyInitialized("videoDecoder"))
        assertFalse("commManager must stay uninitialized during cold App.onCreate", isLazyInitialized("commManager"))
        assertFalse("executiveLauncher must stay uninitialized until UI needs it", isLazyInitialized("executiveLauncher"))
    }

    @Test
    fun `MainViewModel register offloads initial USB device enumeration to ioDispatcher`() {
        val realApp = RuntimeEnvironment.getApplication()
        shadowOf(realApp).grantPermissions("${realApp.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val appProxy = org.mockito.Mockito.mock(
            App::class.java,
            org.mockito.Mockito.withSettings().defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo<Any>(realApp)),
        )
        val vm = MainViewModel(appProxy)
        val workerThreadName = AtomicReference<String>()
        val ranLatch = CountDownLatch(1)
        val singleThread = Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-usb-io-worker").apply { isDaemon = true }
        }
        try {
            vm.ioDispatcher = singleThread.asCoroutineDispatcher()
            vm.usbDevices.observeForever {
                ranLatch.countDown()
            }
            vm.register()
            // Wait for the background coroutine dispatched to singleThread to finish before idling main looper.
            singleThread.submit { workerThreadName.set(Thread.currentThread().name) }.get(3, TimeUnit.SECONDS)
            shadowOf(realApp.mainLooper).idle()
            assertTrue("usbDevices LiveData must receive async postValue", ranLatch.await(3, TimeUnit.SECONDS))
            assertEquals("test-usb-io-worker", workerThreadName.get())
            assertNotNull(vm.usbDevices.value)
        } finally {
            singleThread.shutdownNow()
        }
    }

    @Test
    fun `MainViewModel generation fence drops stale USB refresh and ignores posts after onCleared`() {
        val realApp = RuntimeEnvironment.getApplication()
        shadowOf(realApp).grantPermissions("${realApp.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val appProxy = org.mockito.Mockito.mock(
            App::class.java,
            org.mockito.Mockito.withSettings().defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo<Any>(realApp)),
        )
        val vm = MainViewModel(appProxy)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val posts = java.util.concurrent.CopyOnWriteArrayList<List<com.andrerinas.openheadunit.connection.usb.UsbDeviceCompat>>()
        val pool = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "test-usb-race-worker").apply { isDaemon = true }
        }
        try {
            var calls = 0
            val gatingDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    val callNum = synchronized(this) { ++calls }
                    pool.execute {
                        if (callNum == 1) {
                            firstStarted.countDown()
                            releaseFirst.await(3, TimeUnit.SECONDS)
                        }
                        block.run()
                    }
                }
            }
            vm.ioDispatcher = gatingDispatcher
            vm.usbDevices.observeForever { posts.add(it) }

            // Launch first refresh and block it before completion.
            vm.register()
            assertTrue("First refresh must start on worker", firstStarted.await(3, TimeUnit.SECONDS))

            // Trigger a second refresh via detach, then clear ViewModel before first finishes.
            val onCleared = androidx.lifecycle.ViewModel::class.java.getDeclaredMethod("onCleared")
            onCleared.isAccessible = true
            onCleared.invoke(vm)

            // Release the blocked first refresh — generation fence must prevent postValue after onCleared.
            releaseFirst.countDown()
            pool.shutdown()
            assertTrue("Worker pool must drain", pool.awaitTermination(3, TimeUnit.SECONDS))
            shadowOf(realApp.mainLooper).idle()
            assertEquals("Stale/cancelled USB refresh must not post after onCleared", 0, posts.size)
        } finally {
            releaseFirst.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `ExecutiveLauncherFragment cold fade-in policy plays once and respects animator setting`() {
        ExecutiveLauncherFragment.resetColdFadeInForTest()
        assertTrue(ExecutiveLauncherFragment.shouldRunColdFadeIn(alreadyPlayed = false, animatorsEnabled = true))
        assertFalse(ExecutiveLauncherFragment.shouldRunColdFadeIn(alreadyPlayed = true, animatorsEnabled = true))
        assertFalse(ExecutiveLauncherFragment.shouldRunColdFadeIn(alreadyPlayed = false, animatorsEnabled = false))
    }

    @Test
    fun `ExecutiveLauncherFragment settleColdFadeIn resets partial alpha on stop or destroy`() {
        val ctx = RuntimeEnvironment.getApplication()
        val fragment = ExecutiveLauncherFragment()
        val fakeRoot = FrameLayout(ctx).apply { alpha = 0.25f }

        val runningField = ExecutiveLauncherFragment::class.java.getDeclaredField("coldFadeInRunning")
        runningField.isAccessible = true
        runningField.setBoolean(fragment, true)

        val settle = ExecutiveLauncherFragment::class.java.getDeclaredMethod("settleColdFadeIn", View::class.java)
        settle.isAccessible = true
        settle.invoke(fragment, fakeRoot)

        assertEquals("Partial alpha must settle to 1f immediately on stop/destroy", 1f, fakeRoot.alpha, 0.0001f)
        assertFalse("coldFadeInRunning flag must clear after settle", runningField.getBoolean(fragment))
    }

    @Test
    @Config(qualifiers = "w1280dp-h480dp-hdpi")
    fun `compactTileIfOverflowing skips View GONE device label instead of wasting margin budget`() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.setTheme(R.style.AppTheme)
        val tile = LayoutInflater.from(ctx).inflate(R.layout.item_executive_profile_tile, null) as FrameLayout
        val contentCol = tile.getChildAt(0) as LinearLayout
        val deviceLabel = tile.findViewById<TextView>(R.id.exec_tile_device_label)
        val density = ctx.resources.displayMetrics.density
        val largeGoneMargin = (12 * density).toInt()
        (deviceLabel.layoutParams as LinearLayout.LayoutParams).topMargin = largeGoneMargin
        deviceLabel.visibility = View.GONE

        // Force an overflow condition by measuring/laying out into a tight height.
        val tightHeight = (150 * density).toInt()
        val widthPx = (400 * density).toInt()
        tile.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(tightHeight, View.MeasureSpec.EXACTLY),
        )
        tile.layout(0, 0, widthPx, tightHeight)

        // Force overflow on statusRow bottom so compaction runs past avatar/padding into child margins.
        val avatarRing = contentCol.getChildAt(0)
        avatarRing.layoutParams = avatarRing.layoutParams.apply {
            width = (48 * density).toInt()
            height = (48 * density).toInt()
        }
        contentCol.setPadding(0, 0, 0, 0)
        val statusRow = contentCol.getChildAt(contentCol.childCount - 1)
        statusRow.layout(statusRow.left, statusRow.top, statusRow.right, contentCol.height + (6 * density).toInt())

        val changed = ExecutiveLauncherFragment.compactTileIfOverflowing(tile)
        assertTrue("Compaction should adjust visible child margins on overflow", changed)
        assertEquals(
            "View.GONE device label topMargin must remain untouched so height budget goes to visible children",
            largeGoneMargin,
            (deviceLabel.layoutParams as LinearLayout.LayoutParams).topMargin,
        )
    }

    @Test
    fun `splash_background uses pure pitch-black backdrop for zero-flicker handoff`() {
        val ctx = RuntimeEnvironment.getApplication()
        val drawable = ContextCompat.getDrawable(ctx, R.drawable.splash_background)
        assertNotNull(drawable)
        val shape = drawable as? android.graphics.drawable.GradientDrawable
        assertNotNull("splash_background should be a solid pitch-black GradientDrawable", shape)
        assertEquals(Color.BLACK, shape!!.color?.defaultColor)
    }
}

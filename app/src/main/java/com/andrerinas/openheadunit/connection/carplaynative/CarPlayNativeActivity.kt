package com.andrerinas.openheadunit.connection.carplaynative

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.main.ExitActionPolicy
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCarPlay
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswIdriveReturn
import com.andrerinas.openheadunit.app.SurfaceActivity
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxViewFit
import com.andrerinas.openheadunit.connection.carplaynative.airplay.CarPlayHidInput
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.ExternalBtTransportPolicy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.contract.KeyIntent
import com.andrerinas.openheadunit.decoder.video.DecoderStopPolicy
import com.andrerinas.openheadunit.decoder.video.VideoSurfaceKind
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.CarLauncherManager
import com.andrerinas.openheadunit.utils.IntentFilters
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.SystemUI
import com.andrerinas.openheadunit.view.IProjectionView
import com.andrerinas.openheadunit.view.ProjectionView
import kotlinx.coroutines.launch

/** Shows a native CarPlay session full screen. It follows the native session and holds no session state. */
class CarPlayNativeActivity : SurfaceActivity(), IProjectionView.Callbacks {

    private val settings: Settings by lazy { Settings(this) }
    private val videoDecoder by lazy { App.provide(this).videoDecoder }
    private val wiredManager: CarPlayNativeManager? get() = AapService.instance?.carPlayNativeManagerIfMade
    private val wirelessManager: com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager?
        get() = AapService.instance?.carPlayWirelessManagerIfMade
    private var usingWireless = false
    private val touch = CarPlayNativeTouch()
    private lateinit var container: FrameLayout
    private lateinit var projectionView: ProjectionView
    private var loadingOverlay: android.view.View? = null
    private var ownedSurface: Surface? = null
    private var isKeyEventReceiverRegistered = false
    private var callCover: KswCallCover? = null
    private var idriveReturn: KswIdriveReturn? = null
    private var leavingOnPurpose = false
    private val stopDispatched = java.util.concurrent.atomic.AtomicBoolean(false)
    private val isKsw by lazy { KswCarPlay.available(this) }
    private val loggedKeys = HashSet<Int>()

    private val keyEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val event = IntentCompat.getParcelableExtra(intent, KeyIntent.extraEvent, KeyEvent::class.java) ?: return
            if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                dispatchCarPlayKey(event.keyCode, event.action == KeyEvent.ACTION_DOWN, "broadcast")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // After super.onCreate, as AapProjectionActivity does: the window must exist before it locks.
        requestedOrientation = if (settings.screenOrientation == Settings.ScreenOrientation.AUTO) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR
        } else {
            settings.screenOrientation.androidOrientation
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_carplay_box)
        container = findViewById(R.id.carplay_box_container)
        projectionView = findViewById(R.id.carplay_box_view)
        loadingOverlay = findViewById(R.id.carplay_loading_overlay)
        findViewById<android.view.View>(R.id.carplay_loading_cancel)?.setOnClickListener {
            stopSessionAsync(CarPlayNativeManager.USER_EXIT)
            finishSafely()
        }
        if (KswCarPlay.wanted(this)) {
            // Checked when it acts: only a session that still runs is brought back.
            // The session is named by how many had ended: one that ended and another that began is not raised for the first.
            callCover = KswCallCover(
                applicationContext.contentResolver,
                { settings.raiseProjectionDuringCall && (wirelessManager?.isLive == true || wiredManager?.isLive == true) },
                { wirelessManager?.ends?.value to wiredManager?.ends?.value },
            ) {
                AapService.instance?.raiseCarPlayNative()
            }.also { it.start() }
            idriveReturn = KswIdriveReturn(
                session = { wirelessManager?.ends?.value },
            ) {
                if (wirelessManager?.isLive == true) AapService.instance?.raiseCarPlayNative()
            }
        }
        projectionView.appliesProjectionScale = false
        SystemUI.apply(window, container, settings.fullscreenMode, notesCanvas = false)
        container.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                val size = if (usingWireless) wirelessManager?.videoSize?.value else wiredManager?.videoSize?.value
                if (size != null) fitView(size.first, size.second)
            }
        }

        val wired = wiredManager
        val wireless = wirelessManager
        usingWireless = wired?.isLive != true && wireless?.isLive == true
        // Read before the live check, so an end between the two still moves the counter past this value.
        val startEnds = if (usingWireless) wireless?.ends?.value ?: 0 else wired?.ends?.value ?: 0
        val startUiRequests = if (usingWireless) wireless?.hostUiRequests?.value ?: 0 else wired?.hostUiRequests?.value ?: 0
        val live = if (usingWireless) wireless?.isLive == true else wired?.isLive == true
        if (!live) {
            AppLog.i("CarPlayNativeActivity: no live native session, closing")
            finishSafely()
            return
        }
        val initialSize = if (usingWireless) wireless?.videoSize?.value else wired?.videoSize?.value
        loadingOverlay?.visibility = if (initialSize == null) android.view.View.VISIBLE else android.view.View.GONE

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                showExitDialog()
            }
        })
        container.setOnTouchListener { _, event -> onTouch(event) }
        projectionView.addCallback(this)

        if (usingWireless && wireless != null) {
            lifecycleScope.launch {
                wireless.phase.collect { if (CarPlayNativeScreenPolicy.finish(it, wireless.isLive)) finishSafely() }
            }
            lifecycleScope.launch {
                wireless.ends.collect { if (CarPlayNativeScreenPolicy.finishOnEnds(startEnds, it)) finishSafely() }
            }
            lifecycleScope.launch {
                wireless.hostUiRequests.collect { if (it > startUiRequests) handleOemReturn() }
            }
            lifecycleScope.launch {
                wireless.videoSize.collect { size ->
                    if (size != null) {
                        fitView(size.first, size.second)
                        hideLoadingOverlay()
                    }
                }
            }
        } else if (wired != null) {
            lifecycleScope.launch {
                wired.phase.collect { if (CarPlayNativeScreenPolicy.finish(it, wired.isLive)) finishSafely() }
            }
            lifecycleScope.launch {
                wired.ends.collect { if (CarPlayNativeScreenPolicy.finishOnEnds(startEnds, it)) finishSafely() }
            }
            lifecycleScope.launch {
                wired.hostUiRequests.collect { if (it > startUiRequests) handleOemReturn() }
            }
            lifecycleScope.launch {
                wired.videoSize.collect { size ->
                    if (size != null) {
                        fitView(size.first, size.second)
                        hideLoadingOverlay()
                    }
                }
            }
        }
    }

    private data class ExitOption(val titleResId: Int, val iconResId: Int, val iconColor: Int)

    private fun handleOemReturn() {
        leavingOnPurpose = true
        when (settings.aaExitAction) {
            com.andrerinas.openheadunit.utils.Settings.ExitAction.OEM_LAUNCHER -> {
                AppLog.i("CarPlayNativeActivity: OEM return -> OEM launcher (keeping CarPlay alive)")
                if (isKsw && CarLauncherManager.isDefaultLauncher(this)) {
                    val kswIntent = packageManager.getLaunchIntentForPackage(KSW_LAUNCHER_PACKAGE)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (kswIntent != null) {
                        try {
                            startActivity(kswIntent)
                            return
                        } catch (_: Exception) {
                            // Fall through to CATEGORY_HOME / moveTaskToBack(true).
                        }
                    }
                }
                try {
                    startActivity(
                        Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_HOME)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (_: Exception) {
                    moveTaskToBack(true)
                }
            }
            com.andrerinas.openheadunit.utils.Settings.ExitAction.APP_HOME -> {
                AppLog.i("CarPlayNativeActivity: OEM return -> Open Headunit home (keeping CarPlay alive)")
                AapService.instance?.markCarPlayTilesChosen()
                startActivity(
                    Intent(this, com.andrerinas.openheadunit.main.MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
            com.andrerinas.openheadunit.utils.Settings.ExitAction.DISCONNECT -> {
                AppLog.i("CarPlayNativeActivity: OEM return -> disconnecting CarPlay session")
                AapService.instance?.markCarPlayTilesChosen()
                stopSessionAsync(CarPlayNativeManager.USER_EXIT)
                finishSafely()
            }
        }
    }

    private fun showExitDialog() {
        val exitScale = settings.uiScaleExitDialogPercent / 100f
        val dialogContext = if (exitScale != 1f && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.JELLY_BEAN_MR1) {
            androidx.appcompat.view.ContextThemeWrapper(this, theme).apply {
                val configuration = android.content.res.Configuration(this@CarPlayNativeActivity.resources.configuration)
                configuration.densityDpi = (this@CarPlayNativeActivity.resources.displayMetrics.densityDpi * exitScale).toInt()
                applyOverrideConfiguration(configuration)
            }
        } else {
            this
        }
        val builder = com.google.android.material.dialog.MaterialAlertDialogBuilder(dialogContext, R.style.DarkAlertDialog)
        val dialogInflater = android.view.LayoutInflater.from(builder.context)
        val options = buildList {
            add(ExitOption(R.string.exit_dialog_stop, R.drawable.ic_stop, android.graphics.Color.RED))
            // As in Android Auto's menu: with an external Bluetooth module there is nothing that this could switch.
            if (usingWireless && settings.showsWifi() &&
                !ExternalBtTransportPolicy.usesExternalModule(NativeAaHandshakeManager.transportRoute(this@CarPlayNativeActivity))
            ) {
                add(ExitOption(R.string.switch_driver, R.drawable.ic_phone, android.graphics.Color.LTGRAY))
            }
            add(ExitOption(R.string.exit_dialog_background, R.drawable.ic_home, android.graphics.Color.LTGRAY))
        }
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount(): Int = options.size
            override fun getItem(position: Int): Any = options[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val view = convertView ?: dialogInflater.inflate(R.layout.dialog_exit_item, parent, false)
                val option = options[position]
                view.findViewById<android.widget.TextView>(R.id.text).setText(option.titleResId)
                view.findViewById<android.widget.ImageView>(R.id.icon).apply {
                    setImageResource(option.iconResId)
                    setColorFilter(option.iconColor)
                }
                return view
            }
        }
        builder
            .setTitle(R.string.exit_dialog_title_carplay)
            .setAdapter(adapter) { _, which ->
                when (options[which].titleResId) {
                    R.string.exit_dialog_stop -> {
                        AapService.instance?.markCarPlayTilesChosen()
                        stopSessionAsync(CarPlayNativeManager.USER_EXIT)
                        if (ExitActionPolicy.dialogStop(settings.exitStopsEverything) == ExitActionPolicy.Action.STOP_SERVICE) {
                            ContextCompat.startForegroundService(this, Intent(this, AapService::class.java).apply {
                                action = AapService.ACTION_STOP_SERVICE
                            })
                        }
                        finishSafely()
                    }
                    R.string.switch_driver -> {
                        AapService.instance?.markCarPlayTilesChosen()
                        val switchIntent = Intent(this, AapService::class.java).apply {
                            action = AapService.ACTION_NATIVE_AA_SWITCH_DEVICE
                        }
                        androidx.core.content.ContextCompat.startForegroundService(this, switchIntent)
                        finishSafely()
                    }
                    R.string.exit_dialog_background -> {
                        // Leave the session running and return to the app home screen.
                        AapService.instance?.markCarPlayTilesChosen()
                        finishSafely()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun finishSafely() {
        if (!isFinishing && !isDestroyed) finish()
    }

    private fun stopSessionAsync(reason: String) {
        leavingOnPurpose = true
        // Guard Mockito CALLS_REAL_METHODS unit tests where Kotlin field initializers do not run.
        val guard: java.util.concurrent.atomic.AtomicBoolean? = stopDispatched
        if (guard != null && !guard.compareAndSet(false, true)) return
        val wireless = if (usingWireless) wirelessManager else null
        val wired = if (!usingWireless) wiredManager else null
        if (wireless == null && wired == null) return
        // CR1-12: Always dispatch off Main outside AapService.serviceScope so an immediate
        // ACTION_STOP_SERVICE (cancelling serviceScope) can never abort stopSession(USER_EXIT)
        // before the user-exit hold is recorded.
        Thread({ runCatching { wireless?.stopSession(reason) ?: wired?.stop(reason) } }, "carplay-stop").apply {
            isDaemon = true
        }.start()
    }

    private fun hideLoadingOverlay() {
        val overlay = loadingOverlay ?: return
        if (overlay.visibility != android.view.View.VISIBLE) return
        overlay.animate()
            .alpha(0f)
            .setDuration(200L)
            .withEndAction {
                overlay.visibility = android.view.View.GONE
                overlay.alpha = 1f
            }
            .start()
    }

    private fun fitView(videoW: Int, videoH: Int) {
        container.post {
            val (w, h) = CarPlayBoxViewFit.size(container.width, container.height, videoW, videoH, settings.videoFitMode)
            val lp = projectionView.layoutParams as FrameLayout.LayoutParams
            if (lp.width != w || lp.height != h) {
                lp.width = w
                lp.height = h
                projectionView.layoutParams = lp
            }
        }
    }

    private fun onTouch(event: MotionEvent): Boolean {
        val size = if (usingWireless) wirelessManager?.videoSize?.value else wiredManager?.videoSize?.value
        if (size == null) return true
        val ending = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        val lifting = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val points = (0 until event.pointerCount).map { i ->
            CarPlayNativeTouch.Point(event.getPointerId(i), event.getX(i), event.getY(i), down = !ending && i != lifting)
        }
        val contacts = touch.contacts(points, container.width.toFloat(), container.height.toFloat(), size.first, size.second, settings.videoFitMode)
        if (contacts.isNotEmpty()) {
            if (usingWireless) wirelessManager?.sendTouch(contacts) else wiredManager?.sendTouch(contacts)
        }
        if (ending) touch.reset()
        return true
    }

    override fun onSurfaceCreated(surface: Surface) = Unit

    override fun onSurfaceChanged(surface: Surface, width: Int, height: Int, kind: VideoSurfaceKind) {
        videoDecoder.setSurface(surface)
        ownedSurface = surface
        if (usingWireless) wirelessManager?.onSurfaceReady(width, height) else wiredManager?.onSurfaceReady(width, height)
    }

    override fun onSurfaceDestroyed(surface: Surface) {
        videoDecoder.detachSurfaceIfCurrent(surface, DecoderStopPolicy.REASON_SURFACE_DESTROYED)
        if (ownedSurface === surface) ownedSurface = null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if ((event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) &&
            dispatchCarPlayKey(event.keyCode, event.action == KeyEvent.ACTION_DOWN, "activity")
        ) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun dispatchCarPlayKey(keyCode: Int, isDown: Boolean, origin: String): Boolean {
        val btLink = App.provide(this).commManager.btMediaLinkForKeys()
        val report = CarPlayHidInput.reportForKey(
            keyCode, isDown, settings.mediaKeyRouting, btLink, settings.keyBindings,
            knobTurnsAsUpDown = isKsw,
        ) ?: return false
        val sent = if (usingWireless) {
            wirelessManager?.sendHidReport(report.uid, report.bytes) == true
        } else {
            wiredManager?.sendHidReport(report.uid, report.bytes) == true
        }
        if (isDown && loggedKeys.add(keyCode)) {
            AppLog.i("CarPlayNative: key $keyCode goes to the iPhone as ${report.bytes.joinToString(",")}, sent=$sent")
        }
        return sent
    }

    override fun onResume() {
        super.onResume()
        isInFrontForHomeKey = true
        AapService.instance?.clearCarPlayTilesChosen()
        callCover?.onUncovered()
        leavingOnPurpose = false
        idriveReturn?.onResumed()
        if (::container.isInitialized) {
            SystemUI.apply(window, container, settings.fullscreenMode, notesCanvas = false)
        }
        if (!isKeyEventReceiverRegistered) {
            ContextCompat.registerReceiver(this, keyEventReceiver, IntentFilters.keyEvent, ContextCompat.RECEIVER_EXPORTED)
            isKeyEventReceiverRegistered = true
        }
        App.provide(this).carKeysManager.onSessionStarted(this)
    }

    override fun onPause() {
        if (isKeyEventReceiverRegistered) {
            runCatching { unregisterReceiver(keyEventReceiver) }
            isKeyEventReceiverRegistered = false
        }
        App.provide(this).carKeysManager.onSessionEnded()
        if (!isFinishing) callCover?.onCovered()
        idriveReturn?.onPaused(onPurpose = isFinishing || leavingOnPurpose)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        idriveReturn?.onFocus(hasFocus)
        if (hasFocus && ::container.isInitialized) {
            SystemUI.apply(window, container, settings.fullscreenMode, notesCanvas = false)
        }
    }

    override fun onStop() {
        isInFrontForHomeKey = false
        super.onStop()
    }

    override fun onDestroy() {
        isInFrontForHomeKey = false
        callCover?.stop()
        idriveReturn?.stop()
        ownedSurface?.let { videoDecoder.detachSurfaceIfCurrent(it, DecoderStopPolicy.REASON_SURFACE_DESTROYED) }
        ownedSurface = null
        projectionView.removeCallback(this)
        super.onDestroy()
    }

    companion object {
        private const val KSW_LAUNCHER_PACKAGE = "com.wits.ksw"

        /**
         * CR7-09: true while CarPlayNativeActivity is in the foreground up until [onStop],
         * allowing [com.andrerinas.openheadunit.main.MainActivity.onNewIntent] to recognize
         * an explicit HOME key press away from CarPlay and keep the driver tiles visible.
         */
        @Volatile
        internal var isInFrontForHomeKey: Boolean = false

        fun intent(context: Context): Intent =
            Intent(context, CarPlayNativeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

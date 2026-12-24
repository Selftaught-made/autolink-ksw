// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Outline
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.LruCache
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCarPlay
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.connection.wifi.MacAddressPolicy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppPeerIdentityStore
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.main.MainViewModel
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.BluetoothHelper
import com.andrerinas.openheadunit.utils.ToastUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Pure native Android Views Executive V2 multi-driver launcher fragment (no WebView).
 *
 * Preserves the approved Executive V2 visual design while enforcing:
 * - Off-Main bounded avatar decoding + LRU cache + picker-launch generation fencing (R13).
 * - Explicit **OpenHU Settings** route to full `settingsFragment` separate from Connection Settings (R14).
 * - Explicit sentinel in Preferred Driver spinner so unset/deleted Preferred never silently selects index 0 (R14).
 * - Safe tile deletion via Edit (pencil) → Remove Profile → confirmation with ownership fencing (E13/R13).
 * - Protocol-filtered Bluetooth anchor picker referencing existing verified stores directly even when
 *   native launcher is stopped (R9).
 */
@RequiresApi(Build.VERSION_CODES.N)
class ExecutiveLauncherFragment : Fragment(), MainActivity.KeyListener {

    private enum class Panel { LAUNCHER, SETTINGS, EDITOR }

    private val controller: ExecutiveLauncherController
        get() = App.provide(requireContext()).executiveLauncher

    private val mainViewModel: MainViewModel by activityViewModels()
    private val isKswKnob: Boolean by lazy { KswCarPlay.available(requireContext()) }

    private var activePanel: Panel = Panel.LAUNCHER
    private var currentPage: Int = 0
    private var lastSnapshot: LauncherSnapshot? = null
    private var renderedPageProfileIds: List<String> = emptyList()
    private var renderedPageTiles: List<ProfileTileState> = emptyList()
    private var lastRenderedPage: Int = -1
    private var coldFadeInRunning: Boolean = false

    // Settings panel draft state
    private var draftMode: ConnectionMode = ConnectionMode.DEFAULT
    private var draftPreferredId: String? = null
    private var preferredSpinnerIds: List<String?> = emptyList()
    private var renderedPreferredIds: List<String?>? = null

    private val ovalOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(v: View, outline: Outline) {
            outline.setOval(0, 0, v.width, v.height)
        }
    }

    private val panelBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when (activePanel) {
                Panel.SETTINGS -> showPanel(Panel.LAUNCHER, focusTarget = view?.findViewById(R.id.exec_btn_settings))
                Panel.EDITOR -> {
                    editorPhotoRequestGen++
                    pickerInFlight = false
                    pendingStoragePermGen = 0L
                    pendingStoragePermName = null
                    clearPendingEditorDraft()
                    discardUnsavedDraftPhotos(keepFileName = null)
                    showPanel(Panel.LAUNCHER)
                }
                Panel.LAUNCHER -> Unit
            }
        }
    }

    // Editor panel draft state + picker-launch request generation fence (R13)
    private var editingProfileId: String? = null
    private var editorOriginalProfile: DriverProfile? = null
    private var editorProtocol: ProjectionProtocol = ProjectionProtocol.ANDROID_AUTO
    private var editorPhotoFileName: String? = null
    private var editorInitialPhotoFileName: String? = null
    private var editorOriginalPhotoFileName: String? = null
    private var editorInitialOriginalPhotoFileName: String? = null
    private var avatarCropDialog: androidx.appcompat.app.AlertDialog? = null

    // CR7-15: drawing-only focus highlight idle hide (8 s) without clearFocus()
    internal var focusHighlightHidden: Boolean = false
        private set
    private var wakeConsumedKeyCode: Int? = null
    internal var accessibilityEnabledProvider: (() -> Boolean)? = null
    private val focusHideHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val focusHideRunnable = Runnable { hideFocusHighlightIfAllowed() }
    private var globalFocusListener: android.view.ViewTreeObserver.OnGlobalFocusChangeListener? = null
    private val unsavedDraftPhotos = ArrayList<String>()
    private var editorPhotoRequestGen: Long = 0L
    private var pendingPickerLaunchGen: Long = 0L
    private var pendingStoragePermGen: Long = 0L
    private var pendingStoragePermName: String? = null
    private var storagePermissionPermanentlyDenied: Boolean = false
    private var pickerInFlight: Boolean = false
    private var editorPersistInFlight: Boolean = false
    private var pickerLaunchedAtMs: Long = 0L
    private var restoreEditorOnViewCreated: Boolean = false
    private var pendingDraftDriverName: String? = null
    private var pendingDraftDeviceLabel: String? = null
    private var pendingDraftAnchorMac: String? = null
    private var pendingDraftAnchorSelectionSaved: Boolean = false
    private var enrollmentDialog: androidx.appcompat.app.AlertDialog? = null
    private var removeProfileDialog: androidx.appcompat.app.AlertDialog? = null
    private var localPhotoDialog: androidx.appcompat.app.AlertDialog? = null
    private var editorAnchors: List<AnchorChoice> = emptyList()

    private val avatarCache = object : LruCache<String, Bitmap>(ExecutiveProfileStore.MAX_PROFILES * 2) {}

    private data class AnchorChoice(
        val label: String,
        val bluetoothAddress: String?,
        val wppDeviceId: String? = null,
        val isProtocolVerified: Boolean = false,
    ) {
        override fun toString(): String = label
    }

    private val pickPhotoLauncher = registerForActivityResult(ExecutivePickImageContract()) { uri ->
        val launchedGen = pendingPickerLaunchGen
        val elapsedSinceLaunch = if (pickerLaunchedAtMs > 0L) {
            (SystemClock.elapsedRealtime() - pickerLaunchedAtMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        pickerInFlight = false
        pickerLaunchedAtMs = 0L
        if (!isAdded) return@registerForActivityResult
        if (uri == null) {
            // Broken KSW stub DocumentsUI can match the intent then abort immediately with RESULT_CANCELED.
            if (elapsedSinceLaunch < STUB_PICKER_ABORT_MS &&
                launchedGen == editorPhotoRequestGen &&
                activePanel == Panel.EDITOR
            ) {
                showLocalPhotoFallbackDialog(launchedGen)
            }
            return@registerForActivityResult
        }
        importSelectedPhotoUri(uri, launchedGen)
    }

    private val requestReadStorageLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val launchedGen = pendingStoragePermGen
        val requestedPermission = pendingStoragePermName
        pendingStoragePermGen = 0L
        pendingStoragePermName = null
        if (!isAdded || view == null || activePanel != Panel.EDITOR || launchedGen == 0L || launchedGen != editorPhotoRequestGen) {
            return@registerForActivityResult
        }
        if (granted) {
            storagePermissionPermanentlyDenied = false
            showLocalPhotoFallbackDialog(launchedGen, allowPermissionRequest = false)
        } else {
            val canAskAgain = requestedPermission != null && shouldShowRequestPermissionRationale(requestedPermission)
            if (!canAskAgain) {
                storagePermissionPermanentlyDenied = true
            }
            val deniedNoticeRes = if (storagePermissionPermanentlyDenied) {
                R.string.executive_storage_permission_blocked
            } else {
                R.string.executive_storage_permission_denied
            }
            showLocalPhotoFallbackDialog(
                launchedGen = launchedGen,
                allowPermissionRequest = false,
                postScanNoticeRes = deniedNoticeRes,
            )
        }
    }

    private fun importSelectedPhotoUri(uri: Uri, launchedGen: Long) {
        if (!isAdded || launchedGen != editorPhotoRequestGen || activePanel != Panel.EDITOR) return
        // R13 / N12 / CR7-13: import bounded 1024 px original + face-centered 512 px square avatar, then offer drag/zoom crop.
        val profileKey = editingProfileId ?: "new"
        val appCtx = requireContext().applicationContext
        val storeRef = controller.store
        viewLifecycleOwner.lifecycleScope.launch {
            var imported: ExecutivePhotoProcessor.ImportedPhoto? = null
            var adopted = false
            try {
                withContext(Dispatchers.IO) {
                    imported = ExecutivePhotoProcessor.importOriginalAndAutoCrop(appCtx, uri, profileKey)
                }
                if (!isAdded || activePanel != Panel.EDITOR || launchedGen != editorPhotoRequestGen) {
                    return@launch
                }
                val result = imported
                if (result != null) {
                    unsavedDraftPhotos.add(result.originalFileName)
                    unsavedDraftPhotos.add(result.croppedFileName)
                    editorOriginalPhotoFileName = result.originalFileName
                    editorPhotoFileName = result.croppedFileName
                    adopted = true
                    renderEditorAvatar()
                    openCropDialogForCurrentOriginal(result.originalFileName, result.proposedCrop, launchedGen)
                } else {
                    ToastUtils.showToast(requireContext(), getString(R.string.exec_photo_load_failed), android.widget.Toast.LENGTH_SHORT, force = true)
                }
            } finally {
                if (!adopted && imported != null) {
                    val toDrop = imported!!
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        storeRef.deletePhotoIfUnreferenced(toDrop.croppedFileName)
                        storeRef.deletePhotoIfUnreferenced(toDrop.originalFileName)
                    }
                }
            }
        }
    }

    private fun openCropDialogForCurrentOriginal(
        originalFileName: String,
        initialCrop: ExecutivePhotoProcessor.CropRect?,
        launchedGen: Long,
    ) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val profileKey = editingProfileId ?: "new"
        val storeRef = controller.store
        viewLifecycleOwner.lifecycleScope.launch {
            val origBmp = withContext(Dispatchers.IO) {
                storeRef.photoFileFor(originalFileName)?.let { ExecutivePhotoProcessor.decodeBoundedFile(it) }
            } ?: return@launch
            if (!isAdded || activePanel != Panel.EDITOR || launchedGen != editorPhotoRequestGen) {
                origBmp.recycle()
                return@launch
            }
            val seedCrop = initialCrop ?: ExecutivePhotoProcessor.proposeFaceOrCenterCrop(origBmp)
            avatarCropDialog?.dismiss()
            avatarCropDialog = ExecutiveAvatarCropDialog.show(requireContext(), origBmp, seedCrop) { chosenCrop ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val rendered = withContext(Dispatchers.IO) {
                        ExecutivePhotoProcessor.renderCroppedAvatar(appCtx, originalFileName, chosenCrop, profileKey)
                    }
                    if (!isAdded || activePanel != Panel.EDITOR || launchedGen != editorPhotoRequestGen) {
                        if (rendered != null) {
                            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                storeRef.deletePhotoIfUnreferenced(rendered)
                            }
                        }
                        return@launch
                    }
                    if (rendered != null) {
                        unsavedDraftPhotos.add(rendered)
                        editorPhotoFileName = rendered
                        renderEditorAvatar()
                    }
                }
            }.also { dlg ->
                dlg.setOnDismissListener {
                    if (avatarCropDialog === dlg) avatarCropDialog = null
                    runCatching { if (!origBmp.isRecycled) origBmp.recycle() }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            storagePermissionPermanentlyDenied = savedInstanceState.getBoolean(
                STATE_STORAGE_PERM_PERMANENTLY_DENIED,
                false,
            )
        }
        if (savedInstanceState?.getBoolean(STATE_EDITOR_STATE_SAVED) == true) {
            activePanel = Panel.EDITOR
            restoreEditorOnViewCreated = true
            editingProfileId = savedInstanceState.getString(STATE_EDITING_PROFILE_ID)
            editorProtocol = ProjectionProtocol.fromWire(savedInstanceState.getString(STATE_EDITOR_PROTOCOL))
            editorPhotoFileName = savedInstanceState.getString(STATE_EDITOR_PHOTO_FILE)
            editorInitialPhotoFileName = savedInstanceState.getString(STATE_EDITOR_INITIAL_PHOTO_FILE)
            editorOriginalPhotoFileName = savedInstanceState.getString(STATE_EDITOR_ORIGINAL_PHOTO_FILE)
            editorInitialOriginalPhotoFileName = savedInstanceState.getString(STATE_EDITOR_INITIAL_ORIGINAL_PHOTO_FILE)
            unsavedDraftPhotos.clear()
            savedInstanceState.getStringArrayList(STATE_UNSAVED_DRAFT_PHOTOS)?.let(unsavedDraftPhotos::addAll)
            editorPhotoRequestGen = savedInstanceState.getLong(STATE_EDITOR_PHOTO_REQUEST_GEN, 0L)
            pendingPickerLaunchGen = savedInstanceState.getLong(STATE_PENDING_PICKER_LAUNCH_GEN, 0L)
            pendingStoragePermGen = savedInstanceState.getLong(STATE_PENDING_STORAGE_PERM_GEN, 0L)
            pendingStoragePermName = savedInstanceState.getString(STATE_PENDING_STORAGE_PERM_NAME)
            pickerInFlight = savedInstanceState.getBoolean(STATE_PICKER_IN_FLIGHT, false)
            pickerLaunchedAtMs = savedInstanceState.getLong(STATE_PICKER_LAUNCHED_AT_MS, 0L)
            pendingDraftDriverName = savedInstanceState.getString(STATE_EDITOR_DRIVER_NAME)
            pendingDraftDeviceLabel = savedInstanceState.getString(STATE_EDITOR_DEVICE_LABEL)
            pendingDraftAnchorMac = savedInstanceState.getString(STATE_EDITOR_ANCHOR_MAC)
            pendingDraftAnchorSelectionSaved = savedInstanceState.getBoolean(
                STATE_EDITOR_ANCHOR_SAVED,
                pendingDraftAnchorMac != null,
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STORAGE_PERM_PERMANENTLY_DENIED, storagePermissionPermanentlyDenied)
        if (activePanel == Panel.EDITOR) {
            outState.putBoolean(STATE_EDITOR_STATE_SAVED, true)
            outState.putString(STATE_EDITING_PROFILE_ID, editingProfileId)
            outState.putString(STATE_EDITOR_PROTOCOL, editorProtocol.wireValue)
            val currentName = view?.findViewById<EditText>(R.id.exec_editor_driver_name)?.text?.toString()
                ?: pendingDraftDriverName
            val currentLabel = view?.findViewById<EditText>(R.id.exec_editor_device_label)?.text?.toString()
                ?: pendingDraftDeviceLabel
            val (hasAnchorSelection, currentAnchorMac) = captureCurrentAnchorDraft()
            outState.putString(STATE_EDITOR_DRIVER_NAME, currentName)
            outState.putString(STATE_EDITOR_DEVICE_LABEL, currentLabel)
            outState.putBoolean(STATE_EDITOR_ANCHOR_SAVED, hasAnchorSelection)
            outState.putString(STATE_EDITOR_ANCHOR_MAC, currentAnchorMac)
            outState.putString(STATE_EDITOR_PHOTO_FILE, editorPhotoFileName)
            outState.putString(STATE_EDITOR_INITIAL_PHOTO_FILE, editorInitialPhotoFileName)
            outState.putString(STATE_EDITOR_ORIGINAL_PHOTO_FILE, editorOriginalPhotoFileName)
            outState.putString(STATE_EDITOR_INITIAL_ORIGINAL_PHOTO_FILE, editorInitialOriginalPhotoFileName)
            outState.putStringArrayList(STATE_UNSAVED_DRAFT_PHOTOS, ArrayList(unsavedDraftPhotos))
            outState.putLong(STATE_EDITOR_PHOTO_REQUEST_GEN, editorPhotoRequestGen)
            outState.putLong(STATE_PENDING_PICKER_LAUNCH_GEN, pendingPickerLaunchGen)
            outState.putLong(STATE_PENDING_STORAGE_PERM_GEN, pendingStoragePermGen)
            outState.putString(STATE_PENDING_STORAGE_PERM_NAME, pendingStoragePermName)
            outState.putBoolean(STATE_PICKER_IN_FLIGHT, pickerInFlight)
            outState.putLong(STATE_PICKER_LAUNCHED_AT_MS, pickerLaunchedAtMs)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_executive_launcher, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, panelBackCallback)
        installFocusMasks(view)
        val focusListener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { oldFocus, newFocus ->
            if (newFocus != null && newFocus !== oldFocus) {
                showFocusHighlightAndRestartTimer()
            }
        }
        globalFocusListener = focusListener
        view.viewTreeObserver.addOnGlobalFocusChangeListener(focusListener)
        val shouldRestoreEditor = restoreEditorOnViewCreated ||
            (activePanel == Panel.EDITOR && (pickerInFlight || pendingStoragePermGen != 0L))
        restoreEditorOnViewCreated = false
        if (shouldRestoreEditor) {
            restoreEditorPanelUi(view)
        } else {
            showPanel(Panel.LAUNCHER)
            maybeStartColdFadeIn(view, savedInstanceState)
        }

        view.findViewById<View>(R.id.exec_btn_exit_home).setOnClickListener { exitToKswHome() }
        view.findViewById<View>(R.id.exec_btn_settings).setOnClickListener { openSettingsPanel() }
        view.findViewById<View>(R.id.exec_btn_add_device).setOnClickListener { openEditorPanel(null) }
        view.findViewById<View>(R.id.exec_btn_prev_page).setOnClickListener {
            if (currentPage > 0) {
                currentPage--
                lastSnapshot?.let(::renderLauncher)
            }
        }
        view.findViewById<View>(R.id.exec_btn_next_page).setOnClickListener {
            val snap = lastSnapshot ?: return@setOnClickListener
            val maxPage = ((snap.tiles.size - 1).coerceAtLeast(0)) / TILES_PER_PAGE
            if (currentPage < maxPage) {
                currentPage++
                renderLauncher(snap)
            }
        }
        view.findViewById<View>(R.id.exec_btn_contextual_action).setOnClickListener {
            val snap = lastSnapshot ?: return@setOnClickListener
            when {
                snap.canCancel -> controller.onUserCancel()
                snap.canDisconnect -> controller.onUserDisconnect()
            }
        }

        // Settings panel controls (R14: explicit OpenHU Settings route; never swallow navigation failures)
        view.findViewById<View>(R.id.exec_btn_open_app_settings).setOnClickListener {
            try {
                findNavController().navigate(R.id.settingsFragment)
            } catch (e: Exception) {
                AppLog.e("ExecutiveLauncher: failed to open OpenHU Settings", e)
                ToastUtils.showToast(requireContext(), "Unable to open AutoLink Settings", android.widget.Toast.LENGTH_SHORT, force = true)
            }
        }
        view.findViewById<View>(R.id.exec_settings_cancel).setOnClickListener {
            showPanel(Panel.LAUNCHER, focusTarget = view.findViewById(R.id.exec_btn_settings))
        }
        view.findViewById<View>(R.id.exec_settings_save).setOnClickListener { saveSettingsDraft() }

        // Editor panel controls (R13 / N12: prevent overlapping picker launches; bump generation before launch/remove)
        view.findViewById<View>(R.id.exec_editor_choose_photo).setOnClickListener {
            if (pickerInFlight || pendingStoragePermGen != 0L) return@setOnClickListener
            val ctx = requireContext()
            val bestIntent = ExecutivePickImageContract.resolveBestPickerIntent(ctx)
            val gen = ++editorPhotoRequestGen
            if (bestIntent != null) {
                pickerInFlight = true
                pendingPickerLaunchGen = gen
                pickerLaunchedAtMs = SystemClock.elapsedRealtime()
                try {
                    pickPhotoLauncher.launch(Unit)
                } catch (e: Exception) {
                    pickerInFlight = false
                    pickerLaunchedAtMs = 0L
                    AppLog.w("ExecutiveLauncher: photo picker launch failed: ${e.javaClass.simpleName}: ${e.message}")
                    showLocalPhotoFallbackDialog(gen)
                }
            } else {
                pickerInFlight = false
                pickerLaunchedAtMs = 0L
                showLocalPhotoFallbackDialog(gen)
            }
        }
        view.findViewById<View?>(R.id.exec_editor_avatar_img)?.setOnClickListener {
            val orig = editorOriginalPhotoFileName
            if (!orig.isNullOrBlank() && activePanel == Panel.EDITOR) {
                openCropDialogForCurrentOriginal(orig, null, editorPhotoRequestGen)
            }
        }
        view.findViewById<View>(R.id.exec_editor_remove_photo).setOnClickListener {
            editorPhotoRequestGen++ // Invalidates any slower in-flight import!
            pendingStoragePermGen = 0L
            pendingStoragePermName = null
            editorPhotoFileName = null
            editorOriginalPhotoFileName = null
            renderEditorAvatar()
        }
        view.findViewById<View>(R.id.exec_editor_proto_aa).setOnClickListener {
            if (editingProfileId == null && editorProtocol != ProjectionProtocol.ANDROID_AUTO) {
                editorProtocol = ProjectionProtocol.ANDROID_AUTO
                updateEditorProtocolButtons()
                populateBluetoothAnchors(null)
            }
        }
        view.findViewById<View>(R.id.exec_editor_proto_cp).setOnClickListener {
            if (editingProfileId == null && editorProtocol != ProjectionProtocol.CARPLAY) {
                editorProtocol = ProjectionProtocol.CARPLAY
                updateEditorProtocolButtons()
                populateBluetoothAnchors(null)
            }
        }
        view.findViewById<View>(R.id.exec_editor_cancel).setOnClickListener {
            editorPhotoRequestGen++
            pickerInFlight = false
            pendingStoragePermGen = 0L
            pendingStoragePermName = null
            clearPendingEditorDraft()
            discardUnsavedDraftPhotos(keepFileName = null)
            showPanel(Panel.LAUNCHER)
        }
        view.findViewById<View>(R.id.exec_editor_save).setOnClickListener { saveEditorProfile() }
        view.findViewById<View>(R.id.exec_editor_remove).setOnClickListener { confirmRemoveEditingProfile() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    controller.snapshot.collect { snap ->
                        lastSnapshot = snap
                        renderLauncher(snap)
                    }
                }
                launch {
                    controller.enrollmentCandidate.collect { candidate ->
                        enrollmentDialog?.dismiss()
                        enrollmentDialog = null
                        if (candidate == null) return@collect
                        val addressInput = if (candidate.unverifiedWppIdentity != null) {
                            EditText(requireContext()).apply {
                                hint = "Bluetooth address"
                                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                                setSingleLine(true)
                            }
                        } else null
                        val builder = MaterialAlertDialogBuilder(requireContext())
                            .setTitle("Confirm ${candidate.driverName}'s phone")
                            .setMessage(if (addressInput != null) {
                                "On your phone, open Settings → About device → Status and find its Bluetooth address. Enter the full address shown on the phone, then tap your driver again to connect."
                            } else {
                                "Check that this is the phone you selected (Bluetooth ···${candidate.address.takeLast(5)}). Confirm only if you recognize it, then tap the driver again to connect."
                            })
                            .setPositiveButton("Confirm phone", null)
                            .setNegativeButton("Cancel") { _, _ -> controller.dismissEnrollment(candidate) }
                            .setOnCancelListener { controller.dismissEnrollment(candidate) }
                        if (addressInput != null) builder.setView(addressInput)
                        enrollmentDialog = builder.show().also { dialog ->
                            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                                controller.confirmEnrollment(candidate, addressInput?.text?.toString()).onFailure {
                                    if (addressInput != null) addressInput.error = it.message
                                    else ToastUtils.showToast(requireContext(), it.message ?: "Could not confirm phone", android.widget.Toast.LENGTH_LONG, force = true)
                                }.onSuccess { dialog.dismiss() }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        mainViewModel.homeShowsBringUp.value = true
    }

    override fun onStop() {
        cancelFocusHideTimer()
        settleColdFadeIn(view)
        mainViewModel.homeShowsBringUp.value = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        (activity as? MainActivity)?.keyListener = this
        if (!focusHighlightHidden) restartFocusHideTimer()
    }

    override fun onPause() {
        cancelFocusHideTimer()
        wakeConsumedKeyCode = null
        (activity as? MainActivity)?.let { if (it.keyListener === this) it.keyListener = null }
        super.onPause()
    }

    override fun onDestroyView() {
        cancelFocusHideTimer()
        wakeConsumedKeyCode = null
        focusHighlightHidden = false
        globalFocusListener?.let { listener ->
            view?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(listener)
        }
        globalFocusListener = null
        settleColdFadeIn(view)
        enrollmentDialog?.dismiss()
        enrollmentDialog = null
        removeProfileDialog?.dismiss()
        removeProfileDialog = null
        localPhotoDialog?.dismiss()
        localPhotoDialog = null
        avatarCropDialog?.dismiss()
        avatarCropDialog = null
        panelBackCallback.isEnabled = false
        val preserveEditor = activePanel == Panel.EDITOR &&
            (pickerInFlight || pendingStoragePermGen != 0L || activity?.isChangingConfigurations == true)
        if (preserveEditor) {
            // Preserve editor draft and generation across external picker/permission round-trips and config changes.
            restoreEditorOnViewCreated = true
            pendingDraftDriverName = view?.findViewById<EditText>(R.id.exec_editor_driver_name)?.text?.toString()
                ?: pendingDraftDriverName
            pendingDraftDeviceLabel = view?.findViewById<EditText>(R.id.exec_editor_device_label)?.text?.toString()
                ?: pendingDraftDeviceLabel
            val (hasAnchorSelection, currentAnchorMac) = captureCurrentAnchorDraft()
            pendingDraftAnchorSelectionSaved = hasAnchorSelection
            pendingDraftAnchorMac = currentAnchorMac
        } else {
            pickerInFlight = false
            pickerLaunchedAtMs = 0L
            pendingStoragePermGen = 0L
            pendingStoragePermName = null
            restoreEditorOnViewCreated = false
            activePanel = Panel.LAUNCHER
            editorPhotoRequestGen++
            clearPendingEditorDraft()
            discardUnsavedDraftPhotos(keepFileName = null)
        }
        renderedPageProfileIds = emptyList()
        renderedPageTiles = emptyList()
        renderedPreferredIds = null
        lastRenderedPage = -1
        avatarCache.evictAll()
        super.onDestroyView()
    }

    private fun maybeStartColdFadeIn(rootView: View, savedInstanceState: Bundle?) {
        if (savedInstanceState != null || !shouldRunColdFadeIn(coldFadeInPlayed.get(), animatorsEnabled())) {
            return
        }
        if (!coldFadeInPlayed.compareAndSet(false, true)) return
        coldFadeInRunning = true
        rootView.alpha = 0f
        rootView.animate()
            .alpha(1f)
            .setDuration(COLD_FADE_IN_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction {
                coldFadeInRunning = false
                rootView.alpha = 1f
            }
            .start()
    }

    private fun settleColdFadeIn(rootView: View?) {
        if (coldFadeInRunning || (rootView != null && rootView.alpha < 1f)) {
            coldFadeInRunning = false
            rootView?.animate()?.cancel()
            rootView?.alpha = 1f
        }
    }

    private fun animatorsEnabled(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.animation.ValueAnimator.areAnimatorsEnabled()
        } else {
            true
        }

    private fun showPanel(panel: Panel, focusTarget: View? = null) {
        activePanel = panel
        panelBackCallback.isEnabled = (panel != Panel.LAUNCHER)
        showFocusHighlightAndRestartTimer()
        val root = view ?: return
        root.findViewById<View>(R.id.exec_panel_launcher).visibility = if (panel == Panel.LAUNCHER) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.exec_panel_settings).visibility = if (panel == Panel.SETTINGS) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.exec_panel_editor).visibility = if (panel == Panel.EDITOR) View.VISIBLE else View.GONE
        if (!root.isInTouchMode) {
            root.post {
                if (!isAdded || view !== root || activePanel != panel) return@post
                val target = focusTarget ?: defaultFocusForPanel(panel, root)
                if (target != null) focusForRotary(target)
            }
        }
    }

    private fun defaultFocusForPanel(panel: Panel, root: View): View? = when (panel) {
        Panel.LAUNCHER -> {
            val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
            val activeIdx = renderedPageTiles.indexOfFirst { it.isActiveTarget }
            val tileIdx = ExecutiveRotaryFocusPolicy.defaultTileIndex(activeIdx, tilesRow.childCount)
            if (tileIdx >= 0) tilesRow.getChildAt(tileIdx) else root.findViewById<View>(R.id.exec_btn_add_device)?.takeIf { it.isEnabled }
        }
        Panel.SETTINGS -> {
            val list = root.findViewById<LinearLayout>(R.id.exec_settings_mode_list)
            val checkedIdx = ConnectionMode.entries.indexOf(draftMode).coerceAtLeast(0)
            if (checkedIdx < list.childCount) list.getChildAt(checkedIdx) else root.findViewById(R.id.exec_settings_save)
        }
        Panel.EDITOR -> root.findViewById(R.id.exec_editor_driver_name)
    }

    private fun renderLauncher(snap: LauncherSnapshot) {
        val root = view ?: return
        root.findViewById<TextView>(R.id.exec_mode_summary).text = snap.activeModeSummary

        val totalPages = if (snap.tiles.isEmpty()) 1 else (snap.tiles.size + TILES_PER_PAGE - 1) / TILES_PER_PAGE
        if (currentPage >= totalPages) currentPage = (totalPages - 1).coerceAtLeast(0)

        val emptyState = root.findViewById<View>(R.id.exec_empty_state)
        val tilesStage = root.findViewById<View>(R.id.exec_tiles_stage)
        val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
        val prevBtn = root.findViewById<View>(R.id.exec_btn_prev_page)
        val nextBtn = root.findViewById<View>(R.id.exec_btn_next_page)
        val pageIndicator = root.findViewById<TextView>(R.id.exec_page_indicator)

        if (snap.tiles.isEmpty()) {
            emptyState.visibility = View.VISIBLE
            tilesStage.visibility = View.GONE
            prevBtn.visibility = View.GONE
            nextBtn.visibility = View.GONE
            prevBtn.isEnabled = false
            prevBtn.isFocusable = false
            nextBtn.isEnabled = false
            nextBtn.isFocusable = false
            pageIndicator.text = ""
            if (renderedPageProfileIds.isNotEmpty() || tilesRow.childCount > 0) {
                tilesRow.removeAllViews()
            }
            renderedPageProfileIds = emptyList()
            renderedPageTiles = emptyList()
            lastRenderedPage = 0
        } else {
            emptyState.visibility = View.GONE
            tilesStage.visibility = View.VISIBLE
            val showPaging = totalPages > 1
            prevBtn.visibility = if (showPaging) View.VISIBLE else View.GONE
            nextBtn.visibility = if (showPaging) View.VISIBLE else View.GONE
            prevBtn.isEnabled = showPaging && currentPage > 0
            prevBtn.isFocusable = prevBtn.isEnabled
            nextBtn.isEnabled = showPaging && currentPage < totalPages - 1
            nextBtn.isFocusable = nextBtn.isEnabled
            prevBtn.alpha = if (prevBtn.isEnabled) 1f else 0.35f
            nextBtn.alpha = if (nextBtn.isEnabled) 1f else 0.35f
            pageIndicator.text = if (showPaging) "Page ${currentPage + 1} / $totalPages" else ""

            val start = currentPage * TILES_PER_PAGE
            val pageTiles = snap.tiles.drop(start).take(TILES_PER_PAGE)
            val pageIds = pageTiles.map { it.profile.id }

            // Rebuild only when the visible page's profile IDs or child count changed; otherwise
            // update changed tiles in place to avoid inflation/avatar churn and preserve iDrive focus.
            if (pageIds != renderedPageProfileIds || tilesRow.childCount != pageTiles.size) {
                val focused = root.findFocus()
                val focusedWasEdit = focused?.id == R.id.exec_tile_edit_btn
                val focusedProfileId = focused?.let { f ->
                    val card = if (focusedWasEdit) f.parent as? View else f
                    card?.tag as? String
                }
                tilesRow.removeAllViews()
                val inflater = LayoutInflater.from(requireContext())
                val gapPx = (18 * resources.displayMetrics.density).toInt()
                val focusElevPx = 8f * resources.displayMetrics.density
                pageTiles.forEachIndexed { idx, tileState ->
                    val card = inflater.inflate(R.layout.item_executive_profile_tile, tilesRow, false)
                    val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    if (idx > 0) lp.marginStart = gapPx
                    card.layoutParams = lp
                    card.tag = tileState.profile.id
                    card.setOnFocusChangeListener { v, hasFocus ->
                        applyTileFocusVisual(v, hasFocus && !focusHighlightHidden, focusElevPx)
                    }
                    // Responsive height-budget guard: if font scaling or system insets squeeze a tile
                    // below its natural content height on 480dp displays, compact the avatar ring and
                    // vertical spacing so neither the avatar nor the bottom status line clips.
                    card.addOnLayoutChangeListener { tileView, _, _, _, _, _, _, _, _ ->
                        val resized = sizeAvatarForTile(tileView)
                        val compacted = compactTileIfOverflowing(tileView)
                        if (resized || compacted) {
                            tileView.post { tileView.requestLayout() }
                        }
                    }
                    bindTile(card, tileState, previous = null)
                    installFocusMasks(card)
                    tilesRow.addView(card)
                }
                renderedPageProfileIds = pageIds
                renderedPageTiles = pageTiles
                lastRenderedPage = currentPage
                showFocusHighlightAndRestartTimer()
                if (!root.isInTouchMode && activePanel == Panel.LAUNCHER) {
                    val restoreIdx = focusedProfileId?.let { id -> pageIds.indexOf(id) }?.takeIf { it >= 0 }
                        ?: ExecutiveRotaryFocusPolicy.defaultTileIndex(
                            pageTiles.indexOfFirst { it.isActiveTarget },
                            pageTiles.size,
                        )
                    if (restoreIdx in 0 until tilesRow.childCount) {
                        val card = tilesRow.getChildAt(restoreIdx)
                        val target = if (focusedWasEdit && focusedProfileId == pageIds.getOrNull(restoreIdx)) {
                            card.findViewById(R.id.exec_tile_edit_btn) ?: card
                        } else card
                        focusForRotary(target)
                    }
                }
            } else if (renderedPageTiles != pageTiles || lastRenderedPage != currentPage) {
                pageTiles.forEachIndexed { idx, tileState ->
                    val prev = renderedPageTiles.getOrNull(idx)
                    if (prev != tileState) {
                        bindTile(tilesRow.getChildAt(idx), tileState, prev)
                    }
                }
                renderedPageTiles = pageTiles
                lastRenderedPage = currentPage
            }
        }

        val addBtn = root.findViewById<View>(R.id.exec_btn_add_device)
        addBtn.isEnabled = snap.tiles.size < ExecutiveProfileStore.MAX_PROFILES
        addBtn.isFocusable = addBtn.isEnabled
        addBtn.alpha = if (addBtn.isEnabled) 1f else 0.45f

        val ctxBtn = root.findViewById<TextView>(R.id.exec_btn_contextual_action)
        when {
            snap.canCancel -> {
                ctxBtn.visibility = View.VISIBLE
                ctxBtn.isFocusable = true
                ctxBtn.setText(R.string.executive_cancel)
            }
            snap.canDisconnect -> {
                ctxBtn.visibility = View.VISIBLE
                ctxBtn.isFocusable = true
                ctxBtn.setText(R.string.executive_disconnect)
            }
            else -> {
                ctxBtn.visibility = View.INVISIBLE
                ctxBtn.isFocusable = false
            }
        }

        val footerDot = root.findViewById<View>(R.id.exec_footer_dot)
        val dotColor = when (snap.footerTone) {
            FooterTone.NORMAL -> R.color.exec_dot_normal
            FooterTone.CONNECTED -> R.color.exec_dot_connected
            FooterTone.BUSY -> R.color.exec_dot_busy
            FooterTone.ERROR -> R.color.exec_dot_error
        }
        footerDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(requireContext(), dotColor))
        root.findViewById<TextView>(R.id.exec_footer_text).text = snap.footerMessage
    }

    private fun bindTile(card: View, tile: ProfileTileState, previous: ProfileTileState?) {
        val ctx = requireContext()
        val profile = tile.profile
        if (previous == null || previous.isActiveTarget != tile.isActiveTarget) {
            setMaskedBackgroundResource(
                card,
                if (tile.isActiveTarget) R.drawable.bg_executive_card_active else R.drawable.bg_executive_card_idle
            )
        }
        if (previous == null || previous.profile.driverName != profile.driverName) {
            card.findViewById<TextView>(R.id.exec_tile_driver_name).text = profile.driverName
        }
        if (previous == null ||
            previous.profile.deviceLabel != profile.deviceLabel ||
            previous.profile.protocol != profile.protocol
        ) {
            val deviceLabelView = card.findViewById<TextView>(R.id.exec_tile_device_label)
            deviceLabelView.text = profile.deviceLabel
            deviceLabelView.visibility =
                if (shouldShowDeviceLabel(profile.deviceLabel, profile.protocol)) View.VISIBLE else View.GONE
        }
        if (previous == null || previous.profile.protocol != profile.protocol) {
            val iconRes = if (profile.protocol == ProjectionProtocol.ANDROID_AUTO) {
                R.drawable.ic_executive_logo_aa
            } else {
                R.drawable.ic_executive_logo_cp
            }
            card.findViewById<ImageView?>(R.id.exec_tile_protocol_icon)?.setImageResource(iconRes)
            val badge = card.findViewById<TextView>(R.id.exec_tile_protocol_badge)
            badge.text = profile.protocol.badgeText
            badge.setBackgroundResource(
                if (profile.protocol == ProjectionProtocol.ANDROID_AUTO) R.drawable.bg_executive_badge_aa
                else R.drawable.bg_executive_badge_cp
            )
            card.findViewById<TextView>(R.id.exec_tile_protocol_name).text = profile.protocol.displayName
        }

        if (previous == null || previous.statusLabel != tile.statusLabel) {
            card.findViewById<TextView>(R.id.exec_tile_status_text).text = tile.statusLabel
        }
        if (previous == null || previous.status != tile.status) {
            val statusDot = card.findViewById<View>(R.id.exec_tile_status_dot)
            val statusText = card.findViewById<TextView>(R.id.exec_tile_status_text)
            val (dotRes, textRes) = when (tile.status) {
                TileStatus.CONNECTED -> R.color.exec_dot_connected to R.color.exec_status_connected
                TileStatus.CONNECTING -> R.color.exec_dot_busy to R.color.exec_text_accent
                TileStatus.ERROR -> R.color.exec_dot_error to R.color.exec_dot_error
                TileStatus.WAITING, TileStatus.IDLE -> R.color.exec_status_idle to R.color.exec_status_idle
            }
            statusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, dotRes))
            statusText.setTextColor(ContextCompat.getColor(ctx, textRes))
        }

        if (previous == null ||
            previous.profile.photoFileName != profile.photoFileName ||
            previous.profile.driverName != profile.driverName
        ) {
            val img = card.findViewById<ImageView>(R.id.exec_tile_avatar_img)
            val initials = card.findViewById<TextView>(R.id.exec_tile_avatar_initials)
            bindCircularAvatarAsync(img, initials, profile.photoFileName, profile.initials())
        }

        if (previous == null || previous.profile != profile) {
            card.setOnClickListener { controller.onUserTapProfile(profile.id) }
            card.findViewById<View>(R.id.exec_tile_edit_btn).setOnClickListener { openEditorPanel(profile) }
        }
    }

    /** R13: bounded off-Main decode + LRU cache for stored/legacy private avatars. */
    private fun bindCircularAvatarAsync(img: ImageView, initialsView: TextView, photoFileName: String?, fallbackInitials: String) {
        if (!photoFileName.isNullOrBlank() && img.tag == photoFileName && img.visibility == View.VISIBLE && img.drawable != null) {
            return
        }
        img.tag = photoFileName
        if (photoFileName.isNullOrBlank()) {
            showInitials(img, initialsView, fallbackInitials)
            return
        }
        avatarCache.get(photoFileName)?.let { cached ->
            showBitmap(img, initialsView, cached)
            return
        }
        showInitials(img, initialsView, fallbackInitials)
        val file = controller.store.photoFileFor(photoFileName) ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { ExecutivePhotoProcessor.decodeBoundedFile(file) }
            if (!isAdded || img.tag != photoFileName) return@launch
            if (bmp != null) {
                avatarCache.put(photoFileName, bmp)
                showBitmap(img, initialsView, bmp)
            }
        }
    }

    private fun showBitmap(img: ImageView, initialsView: TextView, bmp: Bitmap) {
        img.outlineProvider = ovalOutlineProvider
        img.clipToOutline = true
        img.setImageBitmap(bmp)
        img.visibility = View.VISIBLE
        initialsView.visibility = View.GONE
    }

    private fun showInitials(img: ImageView, initialsView: TextView, fallbackInitials: String) {
        img.setImageDrawable(null)
        img.visibility = View.GONE
        initialsView.text = fallbackInitials
        initialsView.visibility = View.VISIBLE
    }

    private fun exitToKswHome() {
        val ctx = context ?: return
        try {
            val launchIntent = ctx.packageManager.getLaunchIntentForPackage(KSW_LAUNCHER_PACKAGE)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
                return
            }
        } catch (e: Exception) {
            AppLog.w("ExecutiveLauncher: failed to launch $KSW_LAUNCHER_PACKAGE: ${e.message}")
        }
        // Keep AapService alive in background when returning home.
        try {
            activity?.moveTaskToBack(true)
        } catch (e: Exception) {
            AppLog.w("ExecutiveLauncher: failed to move task to back: ${e.message}")
        }
    }

    private fun openSettingsPanel() {
        val snap = lastSnapshot ?: controller.snapshot.value
        draftMode = snap.mode
        draftPreferredId = snap.preferredProfileId
        renderSettingsPanel(snap, resetSpinnerSelection = true)
        showPanel(Panel.SETTINGS)
    }

    private fun renderSettingsPanel(snap: LauncherSnapshot, resetSpinnerSelection: Boolean = false) {
        val root = view ?: return
        val container = root.findViewById<LinearLayout>(R.id.exec_settings_mode_list)
        val ctx = requireContext()
        val dp = resources.displayMetrics.density
        val modes = ConnectionMode.entries

        if (container.childCount != modes.size) {
            container.removeAllViews()
            for (mode in modes) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    val padH = (16 * dp).toInt()
                    val padV = (12 * dp).toInt()
                    setPadding(padH, padV, padH, padV)
                    val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    lp.bottomMargin = (8 * dp).toInt()
                    layoutParams = lp
                    isClickable = true
                    isFocusable = true
                    tag = mode
                }
                val radio = RadioButton(ctx).apply {
                    isClickable = false
                    isFocusable = false
                    buttonTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.exec_radio_tint))
                }
                val title = TextView(ctx).apply {
                    text = mode.label
                    textSize = 15f
                    setTextColor(ContextCompat.getColor(ctx, R.color.exec_text_primary))
                    val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    lp.marginStart = (10 * dp).toInt()
                    layoutParams = lp
                }
                val badge = TextView(ctx).apply {
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(ctx, R.color.exec_text_muted))
                }
                row.addView(radio)
                row.addView(title)
                row.addView(badge)
                row.setOnClickListener {
                    draftMode = mode
                    renderSettingsPanel(lastSnapshot ?: snap)
                }
                container.addView(row)
            }
        }

        // Update mode rows in place to preserve iDrive focus and eliminate view churn.
        for (i in modes.indices) {
            val mode = modes[i]
            val row = container.getChildAt(i) as? LinearLayout ?: continue
            val checked = mode == draftMode
            setMaskedBackgroundResource(
                row,
                if (checked) R.drawable.bg_executive_radio_row_checked else R.drawable.bg_executive_radio_row,
            )
            (row.getChildAt(0) as? RadioButton)?.isChecked = checked
            val cap = snap.capabilityNotes[mode] ?: CapabilitySupport.SUPPORTED
            (row.getChildAt(2) as? TextView)?.text = if (cap == CapabilitySupport.HARDWARE_LIMITED) "KSW passive" else ""
        }

        // R14: explicit sentinel at index 0 + ENROLLED profiles only; unset/deleted Preferred never silently picks index 0!
        val prefSection = root.findViewById<View>(R.id.exec_preferred_section)
        val showPreferred = draftMode == ConnectionMode.PREFERRED || draftMode == ConnectionMode.PREFERRED_WITH_FALLBACK
        val enrolledTiles = snap.tiles.filter { it.profile.enrollmentState == EnrollmentState.ENROLLED }
        val wasVisible = prefSection.visibility == View.VISIBLE
        prefSection.visibility = if (showPreferred) View.VISIBLE else View.GONE
        if (showPreferred) {
            val spinner = root.findViewById<Spinner>(R.id.exec_preferred_spinner)
            val ids = ArrayList<String?>(enrolledTiles.size + 1)
            ids += null
            for (t in enrolledTiles) ids += t.profile.id
            if (!wasVisible || renderedPreferredIds != ids || spinner.adapter == null) {
                val labels = ArrayList<String>(enrolledTiles.size + 1)
                labels += "— Choose preferred driver —"
                for (t in enrolledTiles) {
                    labels += "${t.profile.driverName} (${t.profile.protocol.badgeText})"
                }
                preferredSpinnerIds = ids
                renderedPreferredIds = ids
                spinner.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, labels)
                val idx = draftPreferredId?.let { ids.indexOf(it) }?.takeIf { it >= 0 } ?: 0
                spinner.setSelection(idx)
            } else if (resetSpinnerSelection) {
                val idx = draftPreferredId?.let { ids.indexOf(it) }?.takeIf { it >= 0 } ?: 0
                spinner.setSelection(idx)
            }
        }

        val note = root.findViewById<TextView>(R.id.exec_settings_capability_note)
        val bootHint = getString(R.string.executive_boot_autostart_note)
        note.text = when (draftMode) {
            ConnectionMode.FIRST_AVAILABLE ->
                "On KSW single-module hardware, First available admits the first enrolled phone that arrives on Bluetooth/Wi-Fi without passive multi-phone proximity probing.\n$bootHint"
            ConnectionMode.PREFERRED_WITH_FALLBACK ->
                "Tries the preferred driver first; after full retirement, allows one bounded fallback to another enrolled profile.\n$bootHint"
            else ->
                "Saving connection settings preserves any active projection session. Use AutoLink Settings for audio, display, wireless, and system preferences.\n$bootHint"
        }
    }

    // ---- BMW iDrive rotary wheel, tilt, and D-pad navigation ----

    private fun isAccessibilityServiceEnabled(): Boolean {
        accessibilityEnabledProvider?.let { return it() }
        val mgr = runCatching {
            context?.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
        }.getOrNull()
        return mgr?.isEnabled == true
    }

    private fun setMaskedBackgroundResource(target: View, resId: Int) {
        target.setBackgroundResource(resId)
        wrapViewFocusMask(target)
    }

    private fun wrapViewFocusMask(target: View) {
        val bg = target.background ?: return
        if (bg is FocusMaskDrawable) return
        target.background = FocusMaskDrawable(bg) { focusHighlightHidden }
        target.refreshDrawableState()
    }

    private fun installFocusMasks(root: View) {
        if (root.isFocusable) wrapViewFocusMask(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                installFocusMasks(root.getChildAt(i))
            }
        }
    }

    private fun refreshFocusMasks(root: View) {
        if (root.background is FocusMaskDrawable) {
            root.refreshDrawableState()
            root.invalidate()
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                refreshFocusMasks(root.getChildAt(i))
            }
        }
    }

    private fun applyTileFocusVisual(card: View, showFocused: Boolean, focusElevPx: Float) {
        card.animate().cancel()
        card.scaleX = if (showFocused) 1.015f else 1f
        card.scaleY = if (showFocused) 1.015f else 1f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            card.elevation = if (showFocused) focusElevPx else 0f
        }
    }

    private fun syncTileFocusVisuals(root: View) {
        val tilesRow = root.findViewById<LinearLayout?>(R.id.exec_tiles_row) ?: return
        val focusElevPx = 8f * resources.displayMetrics.density
        for (i in 0 until tilesRow.childCount) {
            val card = tilesRow.getChildAt(i)
            applyTileFocusVisual(card, card.isFocused && !focusHighlightHidden, focusElevPx)
        }
    }

    internal fun hideFocusHighlightIfAllowed() {
        val root = view ?: return
        if (isAccessibilityServiceEnabled()) return
        if (focusHighlightHidden) return
        focusHighlightHidden = true
        syncTileFocusVisuals(root)
        refreshFocusMasks(root)
    }

    internal fun showFocusHighlightAndRestartTimer() {
        val root = view
        val wasHidden = focusHighlightHidden
        focusHighlightHidden = false
        if (root != null && wasHidden) {
            syncTileFocusVisuals(root)
            refreshFocusMasks(root)
        }
        restartFocusHideTimer()
    }

    private fun restartFocusHideTimer() {
        focusHideHandler.removeCallbacks(focusHideRunnable)
        if (!isAccessibilityServiceEnabled()) {
            focusHideHandler.postDelayed(focusHideRunnable, FOCUS_HIDE_TIMEOUT_MS)
        }
    }

    private fun cancelFocusHideTimer() {
        focusHideHandler.removeCallbacks(focusHideRunnable)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || !isResumed || !isVisible || view == null ||
            enrollmentDialog?.isShowing == true ||
            removeProfileDialog?.isShowing == true ||
            localPhotoDialog?.isShowing == true ||
            avatarCropDialog?.isShowing == true
        ) {
            return false
        }
        val keyCode = event.keyCode
        val action = ExecutiveRotaryFocusPolicy.resolveAction(keyCode, isKswKnob)
        val isPress = ExecutiveRotaryFocusPolicy.isKnobPressKey(keyCode)
        val isKnobInput = action != ExecutiveRotaryFocusPolicy.Action.NONE || isPress

        // CR7-15: consume repeats and UP of the wake key that restored a hidden focus highlight.
        if (wakeConsumedKeyCode == keyCode) {
            if (event.action == KeyEvent.ACTION_UP) {
                wakeConsumedKeyCode = null
            }
            return true
        }

        // CR7-15: check hidden highlight BEFORE resolveAction so first turn OR press ONLY restores
        // the highlight at the exact same view (never moves focus, never connects).
        if (focusHighlightHidden && isKnobInput) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    showFocusHighlightAndRestartTimer()
                    wakeConsumedKeyCode = keyCode
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) return true
            return false
        }

        if (isKnobInput && event.action == KeyEvent.ACTION_DOWN) {
            restartFocusHideTimer()
        }

        if (action == ExecutiveRotaryFocusPolicy.Action.NONE) return false

        val focused = view?.findFocus()
        if (focused is EditText &&
            (action == ExecutiveRotaryFocusPolicy.Action.LEFT || action == ExecutiveRotaryFocusPolicy.Action.RIGHT)
        ) {
            return false
        }
        if (event.action == KeyEvent.ACTION_UP) return true
        if (event.action != KeyEvent.ACTION_DOWN) return false

        val root = view ?: return false
        return when (activePanel) {
            Panel.LAUNCHER -> handleLauncherKey(root, focused, action)
            Panel.SETTINGS -> handleSettingsKey(root, focused, action)
            Panel.EDITOR -> handleEditorKey(root, focused, action)
        }
    }

    private fun focusForRotary(target: View): Boolean {
        if (!target.isShown || !target.isEnabled || !target.isFocusable) return false
        showFocusHighlightAndRestartTimer()
        return if (target.isInTouchMode) target.requestFocusFromTouch() else target.requestFocus()
    }

    private fun launcherRotaryTargets(root: View): Pair<List<View>, Int> {
        val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
        val targets = ArrayList<View>()
        val tileCards = ArrayList<View>()
        for (i in 0 until tilesRow.childCount) {
            val card = tilesRow.getChildAt(i)
            if (card.isShown && card.isFocusable) {
                targets += card
                tileCards += card
            }
        }
        val nextBtn = root.findViewById<View>(R.id.exec_btn_next_page)
        if (nextBtn.isShown && nextBtn.isEnabled && nextBtn.isFocusable) targets += nextBtn
        val ctxBtn = root.findViewById<View>(R.id.exec_btn_contextual_action)
        if (ctxBtn.visibility == View.VISIBLE && ctxBtn.isFocusable) targets += ctxBtn
        val addBtn = root.findViewById<View>(R.id.exec_btn_add_device)
        if (addBtn.isShown && addBtn.isEnabled && addBtn.isFocusable) targets += addBtn
        val settingsBtn = root.findViewById<View>(R.id.exec_btn_settings)
        if (settingsBtn.isShown && settingsBtn.isFocusable) targets += settingsBtn
        val exitHomeBtn = root.findViewById<View>(R.id.exec_btn_exit_home)
        if (exitHomeBtn.isShown && exitHomeBtn.isFocusable) targets += exitHomeBtn
        val prevBtn = root.findViewById<View>(R.id.exec_btn_prev_page)
        if (prevBtn.isShown && prevBtn.isEnabled && prevBtn.isFocusable) targets += prevBtn
        for (card in tileCards) {
            val edit = card.findViewById<View>(R.id.exec_tile_edit_btn)
            if (edit != null && edit.isShown && edit.isFocusable) targets += edit
        }
        val activeTileIdx = renderedPageTiles.indexOfFirst { it.isActiveTarget }
        val defaultIdx = if (tileCards.isNotEmpty()) {
            ExecutiveRotaryFocusPolicy.defaultTileIndex(activeTileIdx, tileCards.size)
        } else {
            targets.indexOf(addBtn).takeIf { it >= 0 } ?: 0
        }
        return targets to defaultIdx
    }

    private fun handleLauncherKey(
        root: View,
        focused: View?,
        action: ExecutiveRotaryFocusPolicy.Action,
    ): Boolean {
        val (targets, defaultIdx) = launcherRotaryTargets(root)
        if (targets.isEmpty()) return false
        val currentIdx = focused?.let { targets.indexOf(it) } ?: -1

        if (action == ExecutiveRotaryFocusPolicy.Action.NEXT || action == ExecutiveRotaryFocusPolicy.Action.PREV) {
            val nextIdx = ExecutiveRotaryFocusPolicy.stepLinear(
                currentIndex = currentIdx,
                count = targets.size,
                forward = action == ExecutiveRotaryFocusPolicy.Action.NEXT,
                defaultIndex = defaultIdx,
            )
            return if (nextIdx in targets.indices) focusForRotary(targets[nextIdx]) else false
        }

        if (currentIdx < 0) {
            return focusForRotary(targets[defaultIdx.coerceIn(0, targets.lastIndex)])
        }

        val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
        val tileCards = (0 until tilesRow.childCount).map { tilesRow.getChildAt(it) }
        val prevBtn = root.findViewById<View>(R.id.exec_btn_prev_page)
        val nextBtn = root.findViewById<View>(R.id.exec_btn_next_page)
        val addBtn = root.findViewById<View>(R.id.exec_btn_add_device)
        val ctxBtn = root.findViewById<View>(R.id.exec_btn_contextual_action)
        val settingsBtn = root.findViewById<View>(R.id.exec_btn_settings)
        val exitHomeBtn = root.findViewById<View>(R.id.exec_btn_exit_home)

        val isEdit = focused?.id == R.id.exec_tile_edit_btn
        val tileIdx = when {
            isEdit -> tileCards.indexOfFirst { it === focused?.parent }
            else -> tileCards.indexOfFirst { it === focused }
        }

        val dest: View? = when (action) {
            ExecutiveRotaryFocusPolicy.Action.LEFT -> when {
                focused === settingsBtn && exitHomeBtn.isShown && exitHomeBtn.isFocusable -> exitHomeBtn
                tileIdx > 0 -> tileCards[tileIdx - 1]
                tileIdx == 0 && prevBtn.isShown && prevBtn.isEnabled -> prevBtn
                focused === nextBtn && tileCards.isNotEmpty() -> tileCards.last()
                focused === ctxBtn && addBtn.isEnabled -> addBtn
                else -> null
            }
            ExecutiveRotaryFocusPolicy.Action.RIGHT -> when {
                focused === exitHomeBtn && settingsBtn.isShown && settingsBtn.isFocusable -> settingsBtn
                tileIdx in 0 until tileCards.lastIndex -> tileCards[tileIdx + 1]
                tileIdx == tileCards.lastIndex && tileIdx >= 0 && nextBtn.isShown && nextBtn.isEnabled -> nextBtn
                focused === prevBtn && tileCards.isNotEmpty() -> tileCards.first()
                focused === addBtn && ctxBtn.visibility == View.VISIBLE -> ctxBtn
                else -> null
            }
            ExecutiveRotaryFocusPolicy.Action.UP -> when {
                isEdit -> settingsBtn
                tileIdx >= 0 -> tileCards[tileIdx].findViewById(R.id.exec_tile_edit_btn)
                focused === addBtn -> tileCards.firstOrNull() ?: settingsBtn
                focused === ctxBtn -> tileCards.lastOrNull() ?: settingsBtn
                focused === prevBtn || focused === nextBtn -> settingsBtn
                else -> null
            }
            ExecutiveRotaryFocusPolicy.Action.DOWN -> when {
                isEdit && tileIdx >= 0 -> tileCards[tileIdx]
                focused === settingsBtn || focused === exitHomeBtn -> {
                    val idx = ExecutiveRotaryFocusPolicy.defaultTileIndex(
                        renderedPageTiles.indexOfFirst { it.isActiveTarget },
                        tileCards.size,
                    )
                    if (idx >= 0) tileCards[idx] else addBtn.takeIf { it.isEnabled }
                }
                tileIdx >= 0 -> when {
                    ctxBtn.visibility == View.VISIBLE && tileIdx > 0 -> ctxBtn
                    addBtn.isEnabled -> addBtn
                    ctxBtn.visibility == View.VISIBLE -> ctxBtn
                    else -> null
                }
                focused === prevBtn -> addBtn.takeIf { it.isEnabled } ?: ctxBtn.takeIf { it.visibility == View.VISIBLE }
                focused === nextBtn -> ctxBtn.takeIf { it.visibility == View.VISIBLE } ?: addBtn.takeIf { it.isEnabled }
                else -> null
            }
            else -> null
        }
        return if (dest != null) focusForRotary(dest) else true
    }

    private fun handleSettingsKey(
        root: View,
        focused: View?,
        action: ExecutiveRotaryFocusPolicy.Action,
    ): Boolean {
        val list = root.findViewById<LinearLayout>(R.id.exec_settings_mode_list)
        val targets = ArrayList<View>()
        for (i in 0 until list.childCount) targets += list.getChildAt(i)
        val prefSection = root.findViewById<View>(R.id.exec_preferred_section)
        val prefSpinner = root.findViewById<View>(R.id.exec_preferred_spinner)
        if (prefSection.isShown) targets += prefSpinner
        val saveBtn = root.findViewById<View>(R.id.exec_settings_save)
        val cancelBtn = root.findViewById<View>(R.id.exec_settings_cancel)
        val openAppBtn = root.findViewById<View>(R.id.exec_btn_open_app_settings)
        targets += saveBtn
        targets += cancelBtn
        targets += openAppBtn

        val defaultIdx = ConnectionMode.entries.indexOf(draftMode).coerceAtLeast(0)
        val currentIdx = focused?.let { targets.indexOf(it) } ?: -1

        return when (action) {
            ExecutiveRotaryFocusPolicy.Action.NEXT,
            ExecutiveRotaryFocusPolicy.Action.DOWN -> {
                val idx = ExecutiveRotaryFocusPolicy.stepLinear(currentIdx, targets.size, forward = true, defaultIndex = defaultIdx)
                if (idx in targets.indices) focusForRotary(targets[idx]) else false
            }
            ExecutiveRotaryFocusPolicy.Action.PREV,
            ExecutiveRotaryFocusPolicy.Action.UP -> {
                val idx = ExecutiveRotaryFocusPolicy.stepLinear(currentIdx, targets.size, forward = false, defaultIndex = defaultIdx)
                if (idx in targets.indices) focusForRotary(targets[idx]) else false
            }
            ExecutiveRotaryFocusPolicy.Action.LEFT -> {
                if (focused === saveBtn) focusForRotary(cancelBtn)
                else if (currentIdx < 0) focusForRotary(targets[defaultIdx.coerceIn(0, targets.lastIndex)])
                else true
            }
            ExecutiveRotaryFocusPolicy.Action.RIGHT -> {
                if (focused === cancelBtn) focusForRotary(saveBtn)
                else if (currentIdx < 0) focusForRotary(targets[defaultIdx.coerceIn(0, targets.lastIndex)])
                else true
            }
            else -> false
        }
    }

    private fun handleEditorKey(
        root: View,
        focused: View?,
        action: ExecutiveRotaryFocusPolicy.Action,
    ): Boolean {
        val nameEt = root.findViewById<View>(R.id.exec_editor_driver_name)
        val labelEt = root.findViewById<View>(R.id.exec_editor_device_label)
        val aaBtn = root.findViewById<View>(R.id.exec_editor_proto_aa)
        val cpBtn = root.findViewById<View>(R.id.exec_editor_proto_cp)
        val btSpinner = root.findViewById<View>(R.id.exec_editor_bt_spinner)
        val choosePhoto = root.findViewById<View>(R.id.exec_editor_choose_photo)
        val removePhoto = root.findViewById<View>(R.id.exec_editor_remove_photo)
        val saveBtn = root.findViewById<View>(R.id.exec_editor_save)
        val cancelBtn = root.findViewById<View>(R.id.exec_editor_cancel)
        val removeBtn = root.findViewById<View>(R.id.exec_editor_remove)

        val targets = ArrayList<View>().apply {
            add(nameEt)
            add(labelEt)
            if (editingProfileId == null) {
                add(aaBtn)
                add(cpBtn)
            }
            add(btSpinner)
            add(choosePhoto)
            add(removePhoto)
            add(saveBtn)
            add(cancelBtn)
            if (removeBtn.isShown) add(removeBtn)
        }
        val currentIdx = focused?.let { targets.indexOf(it) } ?: -1

        return when (action) {
            ExecutiveRotaryFocusPolicy.Action.NEXT,
            ExecutiveRotaryFocusPolicy.Action.DOWN -> {
                val idx = ExecutiveRotaryFocusPolicy.stepLinear(currentIdx, targets.size, forward = true, defaultIndex = 0)
                if (idx in targets.indices) focusForRotary(targets[idx]) else false
            }
            ExecutiveRotaryFocusPolicy.Action.PREV,
            ExecutiveRotaryFocusPolicy.Action.UP -> {
                val idx = ExecutiveRotaryFocusPolicy.stepLinear(currentIdx, targets.size, forward = false, defaultIndex = 0)
                if (idx in targets.indices) focusForRotary(targets[idx]) else false
            }
            ExecutiveRotaryFocusPolicy.Action.LEFT -> when {
                focused === cpBtn && editingProfileId == null -> focusForRotary(aaBtn)
                focused === saveBtn -> focusForRotary(cancelBtn)
                focused === cancelBtn && removeBtn.isShown -> focusForRotary(removeBtn)
                currentIdx < 0 -> focusForRotary(nameEt)
                else -> true
            }
            ExecutiveRotaryFocusPolicy.Action.RIGHT -> when {
                focused === aaBtn && editingProfileId == null -> focusForRotary(cpBtn)
                focused === removeBtn -> focusForRotary(cancelBtn)
                focused === cancelBtn -> focusForRotary(saveBtn)
                currentIdx < 0 -> focusForRotary(nameEt)
                else -> true
            }
            else -> false
        }
    }

    private fun saveSettingsDraft() {
        val root = view ?: return
        val showPreferred = draftMode == ConnectionMode.PREFERRED || draftMode == ConnectionMode.PREFERRED_WITH_FALLBACK
        val chosenPreferred = if (showPreferred && preferredSpinnerIds.isNotEmpty()) {
            val spinner = root.findViewById<Spinner>(R.id.exec_preferred_spinner)
            preferredSpinnerIds.getOrNull(spinner.selectedItemPosition)
        } else {
            draftPreferredId
        }
        controller.saveConnectionSettings(draftMode, chosenPreferred)
        showPanel(Panel.LAUNCHER)
    }

    private fun requestPublicPhotoPermission(permission: String, launchedGen: Long): Boolean {
        if (!isAdded || view == null || activePanel != Panel.EDITOR || launchedGen != editorPhotoRequestGen) {
            return false
        }
        if (pendingStoragePermGen != 0L) return false
        pendingStoragePermGen = launchedGen
        pendingStoragePermName = permission
        return try {
            requestReadStorageLauncher.launch(permission)
            true
        } catch (e: Exception) {
            pendingStoragePermGen = 0L
            pendingStoragePermName = null
            AppLog.w("ExecutiveLauncher: $permission request failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun showLocalPhotoFallbackDialog(
        launchedGen: Long,
        allowPermissionRequest: Boolean = true,
        @StringRes postScanNoticeRes: Int? = null,
    ) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val lcOwner = viewLifecycleOwnerLiveData.value ?: return
        lcOwner.lifecycleScope.launch {
            val missingPermission = ExecutivePickImageContract.missingPublicPhotoPermission(appCtx)
            if (missingPermission == null) {
                storagePermissionPermanentlyDenied = false
            }
            val choices = withContext(Dispatchers.IO) {
                ExecutivePickImageContract.findLocalFallbackImageChoices(
                    context = appCtx,
                    includePublicStorage = (missingPermission == null),
                )
            }
            if (!isAdded || view == null || activePanel != Panel.EDITOR || launchedGen != editorPhotoRequestGen) {
                return@launch
            }
            val uiCtx = context ?: return@launch
            if (choices.isEmpty()) {
                if (allowPermissionRequest && missingPermission != null && !storagePermissionPermanentlyDenied) {
                    if (requestPublicPhotoPermission(missingPermission, launchedGen)) {
                        return@launch
                    }
                }
                val emptyToastRes = postScanNoticeRes ?: if (missingPermission != null && storagePermissionPermanentlyDenied) {
                    R.string.executive_storage_permission_blocked
                } else {
                    R.string.executive_no_local_photos
                }
                ToastUtils.showToast(
                    uiCtx,
                    getString(emptyToastRes),
                    android.widget.Toast.LENGTH_LONG,
                    force = true,
                )
                return@launch
            }
            val labels = choices.map { it.label }.toTypedArray()
            localPhotoDialog?.dismiss()
            val builder = MaterialAlertDialogBuilder(uiCtx)
                .setTitle(R.string.executive_choose_local_photo_title)
                .setItems(labels) { _, which ->
                    val selected = choices.getOrNull(which) ?: return@setItems
                    importSelectedPhotoUri(selected.uri, launchedGen)
                }
                .setNegativeButton(R.string.executive_cancel, null)
                .setOnDismissListener { dismissed ->
                    if (localPhotoDialog === dismissed) {
                        localPhotoDialog = null
                    }
                }
            if (missingPermission != null && !storagePermissionPermanentlyDenied) {
                builder.setPositiveButton(R.string.executive_allow_public_photos) { _, _ ->
                    if (!requestPublicPhotoPermission(missingPermission, launchedGen)) {
                        context?.let { errCtx ->
                            ToastUtils.showToast(
                                errCtx,
                                getString(R.string.executive_storage_permission_denied),
                                android.widget.Toast.LENGTH_LONG,
                                force = true,
                            )
                        }
                    }
                }
            }
            if (postScanNoticeRes != null) {
                ToastUtils.showToast(
                    uiCtx,
                    getString(postScanNoticeRes),
                    android.widget.Toast.LENGTH_LONG,
                    force = true,
                )
            }
            localPhotoDialog = builder.show()
        }
    }

    private fun captureCurrentAnchorDraft(): Pair<Boolean, String?> {
        val selectedChoice = view?.findViewById<Spinner>(R.id.exec_editor_bt_spinner)?.let { sp ->
            editorAnchors.getOrNull(sp.selectedItemPosition)
        }
        if (selectedChoice != null) {
            return true to selectedChoice.bluetoothAddress
        }
        return pendingDraftAnchorSelectionSaved to pendingDraftAnchorMac
    }

    private fun clearPendingEditorDraft() {
        pendingDraftDriverName = null
        pendingDraftDeviceLabel = null
        pendingDraftAnchorMac = null
        pendingDraftAnchorSelectionSaved = false
    }

    private fun restoreEditorPanelUi(root: View) {
        val existing = editingProfileId?.let { id ->
            controller.store.load().profiles.firstOrNull { it.id == id }
        }
        if (editorOriginalProfile == null) editorOriginalProfile = existing
        root.findViewById<TextView>(R.id.exec_editor_title).setText(
            if (editingProfileId == null) R.string.executive_profile_add_title else R.string.executive_profile_edit_title
        )
        root.findViewById<EditText>(R.id.exec_editor_driver_name).setText(pendingDraftDriverName ?: existing?.driverName.orEmpty())
        root.findViewById<EditText>(R.id.exec_editor_device_label).setText(pendingDraftDeviceLabel ?: existing?.deviceLabel.orEmpty())
        root.findViewById<View>(R.id.exec_editor_remove).visibility = if (editingProfileId != null) View.VISIBLE else View.GONE
        updateEditorProtocolButtons()
        val selectedAnchorMac = if (pendingDraftAnchorSelectionSaved) {
            pendingDraftAnchorMac
        } else {
            existing?.bluetoothAddress
        }
        populateBluetoothAnchors(existing = existing, selectedAnchorMac = selectedAnchorMac)
        renderEditorAvatar()
        showPanel(Panel.EDITOR)
    }

    private fun openEditorPanel(existing: DriverProfile?) {
        val root = view ?: return
        editorPhotoRequestGen++
        pickerInFlight = false
        pendingStoragePermGen = 0L
        pendingStoragePermName = null
        clearPendingEditorDraft()
        discardUnsavedDraftPhotos(keepFileName = null)
        editingProfileId = existing?.id
        editorOriginalProfile = existing
        editorProtocol = existing?.protocol ?: ProjectionProtocol.ANDROID_AUTO
        editorPhotoFileName = existing?.photoFileName
        editorInitialPhotoFileName = existing?.photoFileName
        editorOriginalPhotoFileName = existing?.originalPhotoFileName
        editorInitialOriginalPhotoFileName = existing?.originalPhotoFileName

        root.findViewById<TextView>(R.id.exec_editor_title).setText(
            if (existing == null) R.string.executive_profile_add_title else R.string.executive_profile_edit_title
        )
        root.findViewById<EditText>(R.id.exec_editor_driver_name).setText(existing?.driverName ?: "")
        root.findViewById<EditText>(R.id.exec_editor_device_label).setText(existing?.deviceLabel ?: "")
        root.findViewById<View>(R.id.exec_editor_remove).visibility = if (existing != null) View.VISIBLE else View.GONE

        updateEditorProtocolButtons()
        populateBluetoothAnchors(existing)
        renderEditorAvatar()
        showPanel(Panel.EDITOR)
    }

    private fun updateEditorProtocolButtons() {
        val root = view ?: return
        val aaBtn = root.findViewById<View>(R.id.exec_editor_proto_aa)
        val cpBtn = root.findViewById<View>(R.id.exec_editor_proto_cp)
        val locked = editingProfileId != null
        setMaskedBackgroundResource(
            aaBtn,
            if (editorProtocol == ProjectionProtocol.ANDROID_AUTO) R.drawable.bg_executive_radio_row_checked
            else R.drawable.bg_executive_radio_row
        )
        setMaskedBackgroundResource(
            cpBtn,
            if (editorProtocol == ProjectionProtocol.CARPLAY) R.drawable.bg_executive_radio_row_checked
            else R.drawable.bg_executive_radio_row
        )
        aaBtn.alpha = if (locked && editorProtocol != ProjectionProtocol.ANDROID_AUTO) 0.45f else 1f
        cpBtn.alpha = if (locked && editorProtocol != ProjectionProtocol.CARPLAY) 0.45f else 1f
    }

    /**
     * R9: populates protocol-specific verified identities directly from existing stores
     * (works even when Native AA launcher is currently stopped!), keeping OS-bonded fallback clearly labeled.
     */
    private fun populateBluetoothAnchors(
        existing: DriverProfile?,
        selectedAnchorMac: String? = existing?.bluetoothAddress,
    ) {
        val root = view ?: return
        val ctx = requireContext()
        val choices = ArrayList<AnchorChoice>()
        choices += AnchorChoice("Assign on next verified connection (Pending pairing)", null, null)

        val seenMacs = HashSet<String>()
        if (editorProtocol == ProjectionProtocol.ANDROID_AUTO) {
            val wppRecords = AapService.instance?.let { runCatching { it.verifiedWppPeerRecords() }.getOrNull() }
                ?: runCatching { WppPeerIdentityStore(ctx).allVerifiedRecords() }.getOrDefault(emptyList())
            for (rec in wppRecords) {
                if (rec.corroborated && seenMacs.add(rec.address)) {
                    choices += AnchorChoice(
                        label = "Verified Android Auto phone (···${rec.address.takeLast(5)})",
                        bluetoothAddress = rec.address,
                        wppDeviceId = rec.deviceId?.takeIf { rec.deviceIdCorroborated },
                        isProtocolVerified = true,
                    )
                }
            }
        } else {
            val knownCarPlay = runCatching { CarPlayWirelessManager.knownPhoneMacs(ctx) }.getOrDefault(emptyList())
            for (mac in knownCarPlay) {
                val clean = MacAddressPolicy.parse(mac, allowBare = true) ?: continue
                if (seenMacs.add(clean)) {
                    choices += AnchorChoice(
                        label = "Known CarPlay iPhone · confirm on connect (···${clean.takeLast(5)})",
                        bluetoothAddress = clean,
                        wppDeviceId = null,
                        isProtocolVerified = existing?.bluetoothAddress == clean && existing.carPlayPairingId != null,
                    )
                }
            }
        }
        // Only show bonded OS devices not already proven for the opposite protocol (labeled as unverified until 1st projection, N8).
        val oppositeMacs = if (editorProtocol == ProjectionProtocol.ANDROID_AUTO) {
            runCatching { CarPlayWirelessManager.knownPhoneMacs(ctx).mapNotNull { MacAddressPolicy.parse(it, allowBare = true) }.toSet() }
                .getOrDefault(emptySet())
        } else {
            runCatching { WppPeerIdentityStore(ctx).allVerifiedRecords().filter { it.corroborated }.map { it.address }.toSet() }
                .getOrDefault(emptySet())
        }
        if (BluetoothHelper.canReadPairedDevices(ctx)) {
            try {
                BluetoothHelper.getBluetoothAdapter(ctx)?.bondedDevices.orEmpty().forEach { dev ->
                    val clean = MacAddressPolicy.parse(dev.address, allowBare = true) ?: return@forEach
                    if (clean !in oppositeMacs && seenMacs.add(clean)) {
                        val name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Paired Bluetooth phone"
                        choices += AnchorChoice(
                            label = "$name · Paired BT (verify on 1st connect, ···${clean.takeLast(5)})",
                            bluetoothAddress = clean,
                            wppDeviceId = null,
                            isProtocolVerified = false,
                        )
                    }
                }
            } catch (_: SecurityException) {
                // The Bluetooth permission may have been revoked after the initial check.
            } catch (e: Exception) {
                AppLog.w("ExecutiveLauncher: could not enumerate paired Bluetooth phones: ${e.message}")
            }
        }
        if (existing?.bluetoothAddress != null && seenMacs.add(existing.bluetoothAddress)) {
            choices += AnchorChoice(
                label = "Bound device (···${existing.bluetoothAddress.takeLast(5)})",
                bluetoothAddress = existing.bluetoothAddress,
                wppDeviceId = existing.wppDeviceId,
                isProtocolVerified = existing.enrollmentState == EnrollmentState.ENROLLED,
            )
        }
        if (selectedAnchorMac != null && seenMacs.add(selectedAnchorMac)) {
            choices += AnchorChoice(
                label = "Selected device (···${selectedAnchorMac.takeLast(5)})",
                bluetoothAddress = selectedAnchorMac,
                wppDeviceId = null,
                isProtocolVerified = false,
            )
        }

        editorAnchors = choices
        val spinner = root.findViewById<Spinner>(R.id.exec_editor_bt_spinner)
        spinner.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, choices)
        val sel = selectedAnchorMac?.let { mac -> choices.indexOfFirst { it.bluetoothAddress == mac } } ?: 0
        spinner.setSelection(sel.coerceAtLeast(0))

        root.findViewById<TextView>(R.id.exec_editor_anchor_note).text =
            "Profiles reference existing verified Bluetooth identities and never duplicate link keys or pairing secrets."
    }

    private fun renderEditorAvatar() {
        val root = view ?: return
        val nameText = root.findViewById<EditText>(R.id.exec_editor_driver_name).text?.toString().orEmpty()
        val temp = DriverProfile("tmp", nameText.ifBlank { "Driver" }, "", editorProtocol, null)
        bindCircularAvatarAsync(
            root.findViewById(R.id.exec_editor_avatar_img),
            root.findViewById(R.id.exec_editor_avatar_initials),
            editorPhotoFileName,
            temp.initials(),
        )
    }

    private fun saveEditorProfile() {
        val root = view ?: return
        val name = root.findViewById<EditText>(R.id.exec_editor_driver_name).text?.toString()?.trim().orEmpty()
        if (name.isEmpty()) {
            ToastUtils.showToast(requireContext(), "Enter a driver name", android.widget.Toast.LENGTH_SHORT, force = true)
            return
        }
        val deviceLabel = root.findViewById<EditText>(R.id.exec_editor_device_label).text?.toString()?.trim().orEmpty()
            .ifEmpty { editorProtocol.displayName }
        val spinner = root.findViewById<Spinner>(R.id.exec_editor_bt_spinner)
        val anchor = editorAnchors.getOrNull(spinner.selectedItemPosition)
        val existing = editingProfileId?.let { id ->
            controller.store.load().profiles.firstOrNull { it.id == id }
        }
        // N8: never silently resurrect a profile removed while the editor was open!
        if (editingProfileId != null && existing == null) {
            ToastUtils.showToast(requireContext(), "This driver profile was already removed", android.widget.Toast.LENGTH_SHORT, force = true)
            editorPhotoRequestGen++
            pickerInFlight = false
            pendingStoragePermGen = 0L
            pendingStoragePermName = null
            clearPendingEditorDraft()
            discardUnsavedDraftPhotos(keepFileName = null)
            showPanel(Panel.LAUNCHER)
            return
        }
        val original = editorOriginalProfile
        if (existing != null && original != null &&
            (existing.bluetoothAddress != original.bluetoothAddress ||
                existing.wppDeviceId != original.wppDeviceId ||
                existing.carPlayPairingId != original.carPlayPairingId ||
                existing.protocol != original.protocol ||
                existing.enrollmentState != original.enrollmentState)
        ) {
            ToastUtils.showToast(requireContext(), "Phone identity changed. Reopen the driver editor.", android.widget.Toast.LENGTH_LONG, force = true)
            return
        }
        val anchorChanged = existing != null && existing.bluetoothAddress != anchor?.bluetoothAddress
        // N8: raw OS-bonded Bluetooth devices without protocol verification stay PENDING_PAIRING until 1st verified connect!
        val nextEnrollment = when {
            anchor?.bluetoothAddress == null -> EnrollmentState.PENDING_PAIRING
            anchor.isProtocolVerified -> EnrollmentState.ENROLLED
            existing != null && !anchorChanged && existing.enrollmentState == EnrollmentState.ENROLLED -> EnrollmentState.ENROLLED
            else -> EnrollmentState.PENDING_PAIRING
        }
        val profile = DriverProfile(
            id = existing?.id ?: UUID.randomUUID().toString(),
            driverName = name,
            deviceLabel = deviceLabel,
            protocol = existing?.protocol ?: editorProtocol,
            bluetoothAddress = anchor?.bluetoothAddress,
            wppDeviceId = if (anchorChanged) anchor?.wppDeviceId else (anchor?.wppDeviceId ?: existing?.wppDeviceId),
            carPlayPairingId = if (anchorChanged) null else existing?.carPlayPairingId,
            enrollmentState = nextEnrollment,
            photoFileName = editorPhotoFileName,
            originalPhotoFileName = editorOriginalPhotoFileName,
            lastConnectedWallMs = if (anchorChanged) 0L else (existing?.lastConnectedWallMs ?: 0L),
            sortOrder = existing?.sortOrder ?: -1,
        )
        if (editorPersistInFlight) return
        editorPersistInFlight = true
        val saveBtn = root.findViewById<View?>(R.id.exec_editor_save)
        val removeBtn = root.findViewById<View?>(R.id.exec_editor_remove)
        saveBtn?.isEnabled = false
        removeBtn?.isEnabled = false
        val savedPhotoFileName = editorPhotoFileName
        val savedOriginalPhotoFileName = editorOriginalPhotoFileName
        controller.upsertProfileDurable(profile) { result ->
            val finishUi = {
                editorPersistInFlight = false
                if (isAdded) {
                    saveBtn?.isEnabled = true
                    removeBtn?.isEnabled = true
                    result.onSuccess {
                        // Durable commit succeeded: only NOW discard intermediate unsaved draft photos and exit editor.
                        editorPhotoRequestGen++
                        pickerInFlight = false
                        pendingStoragePermGen = 0L
                        pendingStoragePermName = null
                        clearPendingEditorDraft()
                        discardUnsavedDraftPhotos(keepFileName = savedPhotoFileName, keepOriginalFileName = savedOriginalPhotoFileName)
                        showPanel(Panel.LAUNCHER)
                    }.onFailure { err ->
                        // Keep draft state and editor open so driver can retry or cancel cleanly.
                        ToastUtils.showToast(
                            requireContext(),
                            err.message ?: "Could not save profile",
                            android.widget.Toast.LENGTH_LONG,
                            force = true,
                        )
                    }
                }
            }
            val v = view
            if (v != null) v.post { finishUi() } else android.os.Handler(android.os.Looper.getMainLooper()).post { finishUi() }
        }
    }

    private fun confirmRemoveEditingProfile() {
        val id = editingProfileId ?: return
        if (editorPersistInFlight) return
        val profile = controller.store.load().profiles.firstOrNull { it.id == id } ?: return
        controller.removalBlockedReason(id)?.let { reason ->
            ToastUtils.showToast(requireContext(), reason, android.widget.Toast.LENGTH_LONG, force = true)
            return
        }
        removeProfileDialog?.dismiss()
        removeProfileDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("Remove ${profile.driverName}'s tile?")
            .setMessage("This removes the driver profile (${profile.deviceLabel}) from AutoLink. Your phone stays paired.")
            .setNegativeButton(R.string.executive_cancel, null)
            .setPositiveButton(R.string.executive_remove_profile) { _, _ ->
                if (editorPersistInFlight) return@setPositiveButton
                editorPersistInFlight = true
                controller.removeProfileDurable(id) { result ->
                    val finishUi = {
                        editorPersistInFlight = false
                        if (isAdded) {
                            result.onSuccess {
                                editorPhotoRequestGen++
                                pickerInFlight = false
                                pendingStoragePermGen = 0L
                                pendingStoragePermName = null
                                clearPendingEditorDraft()
                                discardUnsavedDraftPhotos(keepFileName = null)
                                showPanel(Panel.LAUNCHER)
                            }.onFailure { err ->
                                ToastUtils.showToast(
                                    requireContext(),
                                    err.message ?: "End the session or cancel the connection before removing this profile.",
                                    android.widget.Toast.LENGTH_LONG,
                                    force = true,
                                )
                            }
                        }
                    }
                    val v = view
                    if (v != null) v.post { finishUi() } else android.os.Handler(android.os.Looper.getMainLooper()).post { finishUi() }
                }
            }
            .setOnDismissListener { removeProfileDialog = null }
            .show()
    }

    private fun discardUnsavedDraftPhotos(keepFileName: String?, keepOriginalFileName: String? = null) {
        val toDelete = unsavedDraftPhotos.filter {
            it != keepFileName &&
                it != keepOriginalFileName &&
                it != editorInitialPhotoFileName &&
                it != editorInitialOriginalPhotoFileName
        }
        unsavedDraftPhotos.clear()
        if (toDelete.isEmpty()) return
        toDelete.forEach { fileName ->
            avatarCache.remove(fileName)
            controller.store.deletePhotoIfUnreferenced(fileName)
        }
    }

    companion object {
        internal const val MIN_DYNAMIC_AVATAR_DP = 78
        internal const val MAX_DYNAMIC_AVATAR_DP = 130

        /**
         * CR7-13: computes one dynamic avatar diameter (78..130 dp) from the tile's actual height
         * and typography scale, leaving comfortable headroom for name, optional device label,
         * protocol row, and status row BEFORE [compactTileIfOverflowing] runs.
         */
        @JvmStatic
        internal fun computeDynamicAvatarDp(
            tileHeightPx: Int,
            density: Float,
            fontScale: Float,
            deviceLabelVisible: Boolean,
        ): Int {
            if (tileHeightPx <= 0 || density <= 0f) return MIN_DYNAMIC_AVATAR_DP
            val tileHeightDp = tileHeightPx / density
            // Non-avatar vertical budget (tile padding + margins + name + optional device + protocol + status)
            val baseTextBudgetDp = if (deviceLabelVisible) 142f else 120f
            val scaledTextBudgetDp = baseTextBudgetDp * fontScale.coerceAtLeast(1f)
            val tilePaddingDp = 42f
            val availableForAvatarDp = (tileHeightDp - tilePaddingDp - scaledTextBudgetDp).toInt()
            return availableForAvatarDp.coerceIn(MIN_DYNAMIC_AVATAR_DP, MAX_DYNAMIC_AVATAR_DP)
        }

        /**
         * CR7-13: applies [computeDynamicAvatarDp] ONCE per tile geometry `(height, fontScale, deviceVisible)`
         * before [compactTileIfOverflowing] so the avatar grows on tall tiles without ever oscillating
         * against overflow compaction. Preserves `contentCol.getChildAt(0)` as the avatar ring.
         */
        internal fun sizeAvatarForTile(tileView: View): Boolean {
            val contentCol = (tileView as? ViewGroup)?.getChildAt(0) as? LinearLayout ?: return false
            if (tileView.height <= 0 || contentCol.childCount < 5) return false
            val deviceLabelVisible = tileView.findViewById<View?>(R.id.exec_tile_device_label)?.visibility == View.VISIBLE
            val metrics = tileView.resources.displayMetrics
            val fontScale = tileView.resources.configuration.fontScale
            val geometryKey = "${tileView.height}:${"%.2f".format(fontScale)}:$deviceLabelVisible"
            if (contentCol.tag == geometryKey) return false
            contentCol.tag = geometryKey

            val avatarRing = contentCol.getChildAt(0)
            val targetDp = computeDynamicAvatarDp(tileView.height, metrics.density, fontScale, deviceLabelVisible)
            val targetPx = (targetDp * metrics.density).toInt()
            val lp = avatarRing.layoutParams
            var changed = false
            if (lp.width != targetPx || lp.height != targetPx) {
                lp.width = targetPx
                lp.height = targetPx
                avatarRing.layoutParams = lp
                changed = true
            }
            val initials = tileView.findViewById<TextView?>(R.id.exec_tile_avatar_initials)
            if (initials != null) {
                val targetSp = (22f + (targetDp - MIN_DYNAMIC_AVATAR_DP) * (10f / (MAX_DYNAMIC_AVATAR_DP - MIN_DYNAMIC_AVATAR_DP)))
                    .coerceIn(22f, 32f)
                initials.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, targetSp)
            }
            return changed
        }
        /**
         * Compacts a rendered profile tile ONLY when measured children overflow its visible height
         * (for example under 1.3x font scaling + system insets + paging bar on a 480dp display).
         * Preserves default 78dp avatar and standard spacing whenever content already fits.
         */
        internal fun compactTileIfOverflowing(tileView: View): Boolean {
            val contentCol = (tileView as? ViewGroup)?.getChildAt(0) as? LinearLayout ?: return false
            if (tileView.height <= 0 || contentCol.height <= 0 || contentCol.childCount < 5) return false
            val avatarRing = contentCol.getChildAt(0)
            val statusRow = contentCol.getChildAt(contentCol.childCount - 1)
            val visibleBottom = contentCol.height - contentCol.paddingBottom
            val topOverflow = (contentCol.paddingTop - avatarRing.top).coerceAtLeast(0)
            val bottomOverflow = (statusRow.bottom - visibleBottom).coerceAtLeast(0)
            var remaining = topOverflow + bottomOverflow
            if (remaining <= 0) return false

            val density = tileView.resources.displayMetrics.density
            var changed = false

            val minAvatarPx = (48 * density).toInt()
            val curAvatarH = avatarRing.layoutParams.height
            if (curAvatarH > minAvatarPx) {
                val targetAvatarH = (curAvatarH - remaining).coerceAtLeast(minAvatarPx)
                val saved = curAvatarH - targetAvatarH
                if (saved > 0) {
                    avatarRing.layoutParams = avatarRing.layoutParams.apply {
                        width = targetAvatarH
                        height = targetAvatarH
                    }
                    remaining -= saved
                    changed = true
                }
            }

            if (remaining > 0 && (contentCol.paddingTop > 0 || contentCol.paddingBottom > 0)) {
                val totalPad = contentCol.paddingTop + contentCol.paddingBottom
                val reduce = remaining.coerceAtMost(totalPad)
                val newTop = (contentCol.paddingTop - (reduce + 1) / 2).coerceAtLeast(0)
                val newBottom = (contentCol.paddingBottom - reduce / 2).coerceAtLeast(0)
                contentCol.setPadding(contentCol.paddingLeft, newTop, contentCol.paddingRight, newBottom)
                remaining -= (totalPad - newTop - newBottom)
                changed = true
            }

            if (remaining > 0) {
                val minMarginPx = (2 * density).toInt()
                for (i in 1 until contentCol.childCount) {
                    if (remaining <= 0) break
                    val child = contentCol.getChildAt(i)
                    if (child.visibility == View.GONE) continue
                    val lp = child.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
                    if (lp.topMargin > minMarginPx) {
                        val reduce = remaining.coerceAtMost(lp.topMargin - minMarginPx)
                        lp.topMargin -= reduce
                        child.layoutParams = lp
                        remaining -= reduce
                        changed = true
                    }
                }
            }

            if (remaining > 0) {
                val minTilePadPx = (8 * density).toInt()
                val spareTop = (tileView.paddingTop - minTilePadPx).coerceAtLeast(0)
                val spareBottom = (tileView.paddingBottom - minTilePadPx).coerceAtLeast(0)
                val spare = spareTop + spareBottom
                if (spare > 0) {
                    val reduce = remaining.coerceAtMost(spare)
                    val newTop = (tileView.paddingTop - (reduce + 1) / 2).coerceAtLeast(minTilePadPx)
                    val newBottom = (tileView.paddingBottom - reduce / 2).coerceAtLeast(minTilePadPx)
                    tileView.setPadding(tileView.paddingLeft, newTop, tileView.paddingRight, newBottom)
                    changed = true
                }
            }
            return changed
        }

        /**
         * Hides the secondary device label when blank or redundant with the protocol name
         * ("Android Auto" / "CarPlay") so tiles never repeat the protocol twice above the icon row.
         */
        @JvmStatic
        internal fun shouldShowDeviceLabel(
            deviceLabel: String?,
            protocol: ProjectionProtocol,
        ): Boolean {
            val trimmed = deviceLabel?.trim().orEmpty()
            if (trimmed.isEmpty()) return false
            return !trimmed.equals(protocol.displayName, ignoreCase = true)
        }

        private val coldFadeInPlayed = java.util.concurrent.atomic.AtomicBoolean(false)

        @JvmStatic
        internal fun shouldRunColdFadeIn(alreadyPlayed: Boolean, animatorsEnabled: Boolean): Boolean =
            !alreadyPlayed && animatorsEnabled

        @JvmStatic
        internal fun resetColdFadeInForTest() {
            coldFadeInPlayed.set(false)
        }

        internal const val FOCUS_HIDE_TIMEOUT_MS = 8_000L
        private const val COLD_FADE_IN_MS = 350L
        private const val TILES_PER_PAGE = 2
        private const val KSW_LAUNCHER_PACKAGE = "com.wits.ksw"
        private const val STUB_PICKER_ABORT_MS = 500L
        private const val STATE_EDITOR_STATE_SAVED = "exec_editor_state_saved"
        private const val STATE_EDITING_PROFILE_ID = "exec_editing_profile_id"
        private const val STATE_EDITOR_PROTOCOL = "exec_editor_protocol"
        private const val STATE_EDITOR_DRIVER_NAME = "exec_editor_driver_name"
        private const val STATE_EDITOR_DEVICE_LABEL = "exec_editor_device_label"
        private const val STATE_EDITOR_ANCHOR_MAC = "exec_editor_anchor_mac"
        private const val STATE_EDITOR_ANCHOR_SAVED = "exec_editor_anchor_saved"
        private const val STATE_EDITOR_PHOTO_FILE = "exec_editor_photo_file"
        private const val STATE_EDITOR_INITIAL_PHOTO_FILE = "exec_editor_initial_photo_file"
        private const val STATE_EDITOR_ORIGINAL_PHOTO_FILE = "exec_editor_original_photo_file"
        private const val STATE_EDITOR_INITIAL_ORIGINAL_PHOTO_FILE = "exec_editor_initial_original_photo_file"
        private const val STATE_UNSAVED_DRAFT_PHOTOS = "exec_unsaved_draft_photos"
        private const val STATE_EDITOR_PHOTO_REQUEST_GEN = "exec_editor_photo_request_gen"
        private const val STATE_PENDING_PICKER_LAUNCH_GEN = "exec_pending_picker_launch_gen"
        private const val STATE_PENDING_STORAGE_PERM_GEN = "exec_pending_storage_perm_gen"
        private const val STATE_PENDING_STORAGE_PERM_NAME = "exec_pending_storage_perm_name"
        private const val STATE_STORAGE_PERM_PERMANENTLY_DENIED = "exec_storage_perm_permanently_denied"
        private const val STATE_PICKER_IN_FLIGHT = "exec_picker_in_flight"
        private const val STATE_PICKER_LAUNCHED_AT_MS = "exec_picker_launched_at_ms"
    }
}

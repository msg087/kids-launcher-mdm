package com.kidslauncher.mdm.ui

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.database.ContentObserver
import android.net.Uri
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.MotionEvent
import android.widget.TextView
import android.widget.Toast
import android.widget.ImageView
import android.widget.LinearLayout
import android.view.Gravity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.kidslauncher.mdm.Application
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.databinding.ActivityHomeBinding
import com.kidslauncher.mdm.isUserUnlocked
import com.kidslauncher.mdm.server.LockReason
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.reevaluateLockReasonFromCache
import com.kidslauncher.mdm.openAppsList
import com.kidslauncher.mdm.openSettings
import com.kidslauncher.mdm.openDiscoverApps
import com.kidslauncher.mdm.server.androidSetupComplete
import com.kidslauncher.mdm.server.USER_SETUP_COMPLETE_SETTING
import com.kidslauncher.mdm.server.enrollmentListenerDeferred
import com.kidslauncher.mdm.server.reconcileProvisioning
import com.kidslauncher.mdm.server.SetupAction
import com.kidslauncher.mdm.server.SetupPhase
import com.kidslauncher.mdm.server.SetupReadiness
import com.kidslauncher.mdm.server.setupReadiness
import com.kidslauncher.mdm.server.startListenerAfterEnrollment
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.requestNotificationPermission
import com.kidslauncher.mdm.setDefaultHomeScreen
import com.kidslauncher.mdm.ui.minimalist.MinimalistHomeAdapter
import com.kidslauncher.mdm.ui.minimalist.HomeAppearance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val LOCK_REASON_REFRESH_INTERVAL_MS = 60_000L

/**
 * [HomeActivity] is the actual application launcher.
 * It shows a reorderable app grid, with secondary actions behind one settings icon.
 *
 * Direct-boot-aware (the only such component in this app), so it - not the Settings app's
 * FallbackHome - is what Android starts as HOME before the first unlock after a reboot. In that
 * window ([bootLocked]) nothing that reads credential-encrypted storage may run, so it shows only
 * the wallpaper (behind the keyguard anyway) and rebuilds itself as the real launcher once
 * ACTION_USER_UNLOCKED arrives. Every lifecycle method below must check [bootLocked] first.
 */
class HomeActivity : UIObjectActivity() {

    private var bootLocked = false
    private var unlockReceiver: BroadcastReceiver? = null
    @Volatile private var childUsePermitted = false
    private var readinessGeneration = 0L
    private var homeResumed = false
    private var recents: android.app.Dialog? = null
    private val parentPasses = ParentPassDialog(this) {
        !bootLocked && homeResumed && childUsePermitted && !isFinishing && !isDestroyed &&
            !redirectToLockScreenIfLocked()
    }

    private lateinit var binding: ActivityHomeBinding
    private lateinit var minimalistAdapter: MinimalistHomeAdapter
    private lateinit var homeAppearance: HomeAppearance
    private lateinit var photoPicker: ActivityResultLauncher<PickVisualMediaRequest>
    private var appearanceGeneration = 0L
    private var pendingPhotoUri: Uri? = null
    private var photoPreviewShowing = false

    private var sharedPreferencesListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, prefKey ->
            if (prefKey?.startsWith("display.") == true) {
                recreate()
            } else if (prefKey == LauncherPreferences.mdm().keys().lockReason()) {
                redirectToLockScreenIfLocked()
            } else if (prefKey == LauncherPreferences.mdm().keys().kioskEnabled()) {
                reconcileKioskMode()
            } else if (prefKey == null || prefKey.startsWith("minimalist.") || prefKey.startsWith("apps.") ||
                prefKey == LauncherPreferences.mdm().keys().kidModePolicy() ||
                prefKey == LauncherPreferences.mdm().keys().restrictionsPaused() ||
                prefKey == LauncherPreferences.mdm().keys().offlineOverrideActive()) {
                minimalistAdapter.updateAppsList()
            }
        }

    private val refreshHandler = Handler(Looper.getMainLooper())
    // Android owns the navigation edge. Observe upward holds just above it.
    private var trackingDock = false
    private var dockX = 0f
    private var dockY = 0f
    private var holdX = 0f
    private var holdY = 0f
    private var holding = false
    private val openHeldRecents = Runnable {
        cancelDockGesture()
        if (homeResumed && childUsePermitted && hasWindowFocus() && !bootLocked &&
            !photoPreviewShowing && recents == null && binding.homeSettings.isShown &&
            AppEnforcer.needsLocalRecents(this)) {
            binding.homeSettings.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            showRecents()
        }
    }

    private fun showRecents() {
        if (!homeResumed || !childUsePermitted || recents != null || redirectToLockScreenIfLocked() ||
            !AppEnforcer.needsLocalRecents(this)) return
        recents = recentAppsDialog(this) { homeResumed && childUsePermitted }
        recents?.setOnDismissListener { recents = null }
        recents?.show()
    }

    private fun cancelDockGesture() {
        refreshHandler.removeCallbacks(openHeldRecents)
        trackingDock = false
        holding = false
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val density = resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelDockGesture()
                dockX = event.x
                dockY = event.y
                val edge = window.decorView.rootWindowInsets?.getInsets(
                    android.view.WindowInsets.Type.mandatorySystemGestures()
                )?.bottom ?: 0
                trackingDock = !bootLocked && homeResumed && childUsePermitted &&
                    !photoPreviewShowing && binding.homeSettings.isShown &&
                    dockY < window.decorView.height - edge &&
                    dockY >= window.decorView.height - 80 * density
            }
            MotionEvent.ACTION_MOVE -> if (trackingDock) {
                val rise = dockY - event.y
                val drift = kotlin.math.abs(event.x - dockX)
                if (rise < -12 * density || drift > maxOf(24 * density, rise)) {
                    cancelDockGesture()
                } else if (rise < 64 * density) {
                    if (holding) cancelDockGesture()
                } else if (!holding || kotlin.math.abs(event.y - holdY) > 10 * density ||
                    kotlin.math.abs(event.x - holdX) > 10 * density) {
                    holding = true
                    holdX = event.x
                    holdY = event.y
                    refreshHandler.removeCallbacks(openHeldRecents)
                    refreshHandler.postDelayed(openHeldRecents, 360)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                cancelDockGesture()
        }
        return super.dispatchTouchEvent(event)
    }
    private val showPendingReadiness = Runnable {
        if (homeResumed && !childUsePermitted && !bootLocked && !isDestroyed && !isFinishing) {
            binding.homeSetupPanel.visibility = View.VISIBLE
        }
    }
    // Lenovo Quickstep can move LAST_TASK above HOME just after dispatching a Home
    // intent. Check after the animation, unless the user has already interacted.
    private var homeGestureDeadline = 0L
    private fun cancelHomeRecovery() {
        homeGestureDeadline = 0
        refreshHandler.removeCallbacks(finishHomeGesture)
    }

    private val finishHomeGesture = Runnable {
        if (android.os.SystemClock.uptimeMillis() > homeGestureDeadline) return@Runnable
        if (homeResumed || isFinishing || isDestroyed || bootLocked || !isUserUnlocked(this) ||
            getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked ||
            !getSystemService(android.os.PowerManager::class.java).isInteractive ||
            LauncherPreferences.mdm().lockReason() != LockReason.NONE ||
            !LauncherPreferences.mdm().kioskEnabled() ||
            com.kidslauncher.mdm.server.ParentGoogleSetup.isActive()) return@Runnable
        val manager = getSystemService(ActivityManager::class.java)
        if (manager.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_LOCKED) return@Runnable
        runCatching {
            manager.appTasks.firstOrNull { it.taskInfo.taskId == taskId &&
                it.taskInfo.topActivity == componentName }?.let {
                homeGestureDeadline = 0 // Never chase task changes after a recovery attempt.
                android.util.Log.i("HomeActivity", "Retrying interrupted Lenovo Home gesture")
                it.moveToFront()
            }
        }.onFailure { android.util.Log.w("HomeActivity", "Home gesture retry unavailable", it) }
    }

    private fun observeHomeRequest(intent: Intent) {
        cancelHomeRecovery()
        if (!bootLocked && Build.MODEL.endsWith("TB336FU", ignoreCase = true) &&
            intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)) {
            cancelDockGesture()
            recents?.dismiss()
            homeGestureDeadline = android.os.SystemClock.uptimeMillis() + 950
            refreshHandler.postDelayed(finishHomeGesture, 450)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        observeHomeRequest(intent)
    }

    override fun onUserInteraction() {
        cancelHomeRecovery()
        super.onUserInteraction()
    }
    private var observingWizard = false
    private val wizardObserver = object : ContentObserver(refreshHandler) {
        override fun onChange(selfChange: Boolean) {
            if (observingWizard && androidSetupComplete(this@HomeActivity)) recreate()
        }
    }

    // Re-checks the schedule against the device's own clock every minute while the home screen is
    // visible, so a window closing while someone's just sitting idle on the home screen locks
    // promptly instead of waiting for the next ~15-minute background sync.
    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (childUsePermitted) {
                reevaluateLockReasonFromCache(this@HomeActivity)
            } else if (homeResumed && androidSetupComplete(this@HomeActivity)) {
                refreshSetupReadiness(reconcileIfPending = true)
            }
            refreshHandler.postDelayed(this, LOCK_REASON_REFRESH_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        bootLocked = !isUserUnlocked(this)
        super.onCreate(savedInstanceState)

        // Back does nothing on the home screen, same as stock Android launchers.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {}
        })

        if (bootLocked) {
            setContentView(TextView(this).apply {
                gravity = Gravity.CENTER
                setText(R.string.home_unlock_first)
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundColor(android.graphics.Color.BLACK)
            })
            waitForUnlock()
            return
        }

        // Initialise layout
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (savedInstanceState == null) observeHomeRequest(intent)
        com.kidslauncher.mdm.server.AppGroups.learningNotice.observe(this) { message ->
            binding.homeLearning.text = message
            binding.homeLearning.isVisible = message != null
        }
        binding.homeLearning.setOnClickListener { parentPasses.open(learningOnly = true) }

        // Android's scoped visual-media picker exposes photos only, never a broad file browser.
        // Its result may arrive before readiness is recomputed after returning to Home, so retain
        // it in memory and present it only from the READY rendering path below.
        photoPicker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
            if (uri != null && ::homeAppearance.isInitialized) {
                pendingPhotoUri = uri
                maybeShowPendingPhotoPreview()
            }
        }

        homeAppearance = HomeAppearance(this)
        minimalistAdapter = MinimalistHomeAdapter(this) { childUsePermitted }
        val layout = androidx.recyclerview.widget.GridLayoutManager(this, 4)
        binding.homeMinimalistList.layoutManager = layout
        fun updateGridSpan() {
            val configured = homeAppearance.columns
            val density = resources.displayMetrics.density
            val availableWidth = binding.homeMinimalistList.run { width - paddingLeft - paddingRight }
            // A saved tablet preference must not force 80dp icons or enlarged labels into tiny
            // phone cells. Keep the preference intact, but use fewer columns until space returns.
            val iconCellWidth = homeAppearance.iconSizePx() + (32 * density).toInt()
            val labelCellWidth = (88 * density * resources.configuration.fontScale).toInt()
            val minimumCellWidth = kotlin.math.max(iconCellWidth, labelCellWidth)
            val maximumAccessibleColumns = if (availableWidth > 0) {
                (availableWidth / minimumCellWidth).coerceAtLeast(1)
            } else 1
            val auto = (availableWidth / (144 * density)).toInt().coerceIn(1, 5)
            val requested = if (configured == 0) auto else configured
            val columns = requested.coerceAtMost(maximumAccessibleColumns)
            if (layout.spanCount != columns) layout.spanCount = columns
        }
        binding.homeMinimalistList.addOnLayoutChangeListener { grid, _, _, _, _, _, _, _, _ ->
            updateGridSpan()
        }
        // ItemTouchHelper already owns drag translations. Do not cross-fade old and new
        // labels during a policy refresh or while the grid changes column count.
        binding.homeMinimalistList.itemAnimator = null
        binding.homeMinimalistList.adapter = minimalistAdapter
        minimalistAdapter.enableDrag(binding.homeMinimalistList)
        fun applyAppearance() {
            val generation = ++appearanceGeneration
            homeAppearance.applyChrome(binding.homeMinimalistContainer, binding.homeSettings)
            updateGridSpan()
            minimalistAdapter.notifyDataSetChanged()
            val photo = homeAppearance.photoUri() ?: return
            val width = binding.homeMinimalistContainer.width
            val height = binding.homeMinimalistContainer.height
            if (width <= 0 || height <= 0) return
            CoroutineScope(Dispatchers.IO).launch {
                val drawable = homeAppearance.loadCroppedPhoto(photo, width, height, homeAppearance.photoFocalPoint())
                runOnUiThread {
                    if (isFinishing || isDestroyed || generation != appearanceGeneration) return@runOnUiThread
                    if (drawable == null) {
                        homeAppearance.clearPhoto()
                        Toast.makeText(this@HomeActivity, R.string.home_product_photo_unavailable, Toast.LENGTH_SHORT).show()
                    } else binding.homeMinimalistContainer.background = drawable
                }
            }
        }
        binding.root.post { applyAppearance() }
        fun chooseWallpaper() {
            val choices = resources.getStringArray(R.array.home_wallpapers).toMutableList().apply {
                add(getString(R.string.home_product_photo))
                if (homeAppearance.hasPhoto()) add(getString(R.string.home_product_photo_clear))
            }
            android.app.AlertDialog.Builder(this).setTitle(R.string.home_wallpaper)
                .setItems(choices.toTypedArray()) { dialog, choice ->
                    when {
                        choice < 4 -> homeAppearance.wallpaper = choice
                        choices[choice] == getString(R.string.home_product_photo) -> launchPhotoPicker()
                        else -> homeAppearance.clearPhoto()
                    }
                    applyAppearance()
                    dialog.dismiss()
                }.show()
        }
        fun chooseAppearance() {
            android.app.AlertDialog.Builder(this).setTitle(R.string.home_appearance)
                .setItems(arrayOf(getString(R.string.home_wallpaper), getString(R.string.home_product_theme), getString(R.string.home_product_accent), getString(R.string.home_product_layout))) { _, selected ->
                    if (selected == 0) chooseWallpaper() else if (selected == 1) {
                        android.app.AlertDialog.Builder(this).setTitle(R.string.home_product_theme)
                            .setSingleChoiceItems(R.array.home_themes, homeAppearance.theme) { dialog, theme ->
                                homeAppearance.theme = theme
                                LauncherPreferences.theme().colorTheme(
                                    if (theme == 1) com.kidslauncher.mdm.preferences.theme.ColorTheme.LIGHT
                                    else com.kidslauncher.mdm.preferences.theme.ColorTheme.DARK,
                                )
                                applyAppearance()
                                dialog.dismiss()
                                recreate()
                            }.show()
                    } else if (selected == 2) {
                        chooseAccent { applyAppearance() }
                    } else {
                        chooseLayout { applyAppearance() }
                    }
                }.show()
        }
        binding.homeSettings.setOnClickListener {
            if (!childUsePermitted || redirectToLockScreenIfLocked()) return@setOnClickListener
            val entries = buildList {
                add(R.string.list_title_view)
                add(R.string.find_apps)
                if (AppEnforcer.needsLocalRecents(this@HomeActivity)) add(R.string.home_recents)
                add(R.string.home_appearance)
                add(R.string.parent_passes)
                add(R.string.home_parent_settings)
            }
            android.app.AlertDialog.Builder(this).setTitle(R.string.settings)
                .setItems(entries.map { getString(it) }.toTypedArray()) { _, index ->
                    if (!homeResumed || !childUsePermitted || redirectToLockScreenIfLocked()) return@setItems
                    when (entries[index]) {
                        R.string.list_title_view -> openAppsList(this)
                        R.string.find_apps -> openDiscoverApps(this)
                        R.string.home_recents -> showRecents()
                        R.string.home_appearance -> chooseAppearance()
                        R.string.parent_passes -> parentPasses.open()
                        R.string.home_parent_settings -> openSettings(this)
                    }
                }.show()
        }
        binding.homeSettings.setOnLongClickListener {
            openSettings(this)
            true
        }
        // Never briefly expose child routes based only on a token/enrollment preference. The
        // readiness projection is the authoritative evidence that policy and mandatory controls
        // were actually observed and applied.
        binding.homeMinimalistContainer.visibility = View.INVISIBLE
        binding.homeSetupPanel.visibility = View.VISIBLE
        binding.homeSetupAction.setOnClickListener { retryReadinessIfAllowed() }
    }

    /**
     * Rebuilds as the real launcher once the user unlocks. [Application.initAfterUnlock] runs
     * first (idempotent - Application's own unlock receiver may or may not have fired yet), since
     * everything after [recreate] assumes [LauncherPreferences] is initialized.
     */
    private fun waitForUnlock() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onUnlocked()
        }
        unlockReceiver = receiver
        ContextCompat.registerReceiver(
            this, receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        if (isUserUnlocked(this)) onUnlocked()
    }

    private fun onUnlocked() {
        unlockReceiver?.let { unregisterReceiver(it) }
        unlockReceiver = null
        (application as Application).initAfterUnlock()
        recreate()
    }

    override fun onStart() {
        super.onStart()
        if (bootLocked) return
        if (!androidSetupComplete(this)) {
            observingWizard = true
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(USER_SETUP_COMPLETE_SETTING), false, wizardObserver,
            )
            wizardObserver.onChange(false)
            return
        }

        LauncherPreferences.getSharedPreferences()
            .registerOnSharedPreferenceChangeListener(sharedPreferencesListener)
        // onResume already checks readiness. Don't race a second check against it.
        refreshHandler.postDelayed(refreshRunnable, LOCK_REASON_REFRESH_INTERVAL_MS)
    }

    override fun onResume() {
        super.onResume()
        if (bootLocked) return
        homeResumed = true
        binding.homeMinimalistContainer.visibility = View.INVISIBLE
        if (observingWizard || !androidSetupComplete(this)) {
            binding.homeSetupPanel.visibility = View.VISIBLE
            binding.homeSetupMessage.setText(R.string.home_android_setup_pending)
            return
        }
        // A routine trip back from a game shouldn't flash the provisioning card.
        // Keep child routes hidden until the fresh readiness check completes.
        if (!binding.homeSetupPanel.isVisible) refreshHandler.postDelayed(showPendingReadiness, 300)
        // Deliberately triggered here, not from Application.onCreate() - see TsnetClient's own
        // doc comment on the GrapheneOS hardened_malloc / native-crash risk this sidesteps by
        // waiting until the launcher has actually rendered instead of racing the very first UI
        // paint after unlock. connectFromPreferences() already no-ops once connected (or with no
        // auth key configured), so calling it on every resume - not just the first - is safe, not
        // wasteful; MdmSyncWorker's regular sync cycle is the retry-until-connected backstop
        // either way.
        if (LauncherPreferences.mdm().enrolled()) {
            if (enrollmentListenerDeferred) startListenerAfterEnrollment(this)
        }
        refreshSetupReadiness(reconcileIfPending = true)
    }

    override fun onPause() {
        // Some Quickstep animations resume Home first, then put the game back above
        // it after the initial 450ms check. Retry only within this specific Home request.
        val now = android.os.SystemClock.uptimeMillis()
        if (now < homeGestureDeadline) {
            refreshHandler.removeCallbacks(finishHomeGesture)
            refreshHandler.postDelayed(finishHomeGesture, (homeGestureDeadline - now).coerceAtMost(220L))
        }
        parentPasses.dismiss()
        cancelDockGesture()
        recents?.dismiss()
        refreshHandler.removeCallbacks(showPendingReadiness)
        homeResumed = false
        childUsePermitted = false
        readinessGeneration++
        super.onPause()
    }

    /**
     * setupReadiness is deliberately read off the UI thread: its projection reads the durable
     * setup journal and verifies Device Owner. Until it returns READY, all child routes stay
     * closed. A missing bootstrap is a recovery/setup state, not a reason to retry a network
     * operation or reveal ordinary Home.
     */
    private fun refreshSetupReadiness(reconcileIfPending: Boolean = false) {
        if (!homeResumed) return
        val generation = ++readinessGeneration
        CoroutineScope(Dispatchers.IO).launch {
            val readiness = setupReadiness(this@HomeActivity)
            runOnUiThread {
                if (isFinishing || isDestroyed || bootLocked || generation != readinessGeneration) {
                    return@runOnUiThread
                }
                renderSetupReadiness(readiness)
                if (readiness.phase == SetupPhase.APPLYING_MANDATORY_CONTROLS &&
                    homeResumed && AppEnforcer.canPinProtectedHome(this@HomeActivity) &&
                    getSystemService(ActivityManager::class.java).lockTaskModeState != ActivityManager.LOCK_TASK_MODE_LOCKED
                ) {
                    try {
                        startLockTask()
                    } catch (e: RuntimeException) {
                        android.util.Log.w("HomeActivity", "Could not pin protected setup", e)
                    }
                    // startLockTask returns before some devices finish the transition.
                    // Recheck once, without looping on a refused or user-pinned transition.
                    refreshHandler.postDelayed({
                        if (homeResumed && generation == readinessGeneration &&
                            getSystemService(ActivityManager::class.java).lockTaskModeState == ActivityManager.LOCK_TASK_MODE_LOCKED
                        ) refreshSetupReadiness(reconcileIfPending = true)
                    }, 500)
                }
                if (reconcileIfPending && readiness.retryable) {
                    reconcileProvisioning(this@HomeActivity).invokeOnCompletion {
                        runOnUiThread { if (generation == readinessGeneration) refreshSetupReadiness() }
                    }
                }
            }
        }
    }

    private fun renderSetupReadiness(readiness: SetupReadiness) {
        refreshHandler.removeCallbacks(showPendingReadiness)
        childUsePermitted = readiness.childUsePermitted
        binding.homeMinimalistContainer.visibility =
            if (readiness.childUsePermitted) View.VISIBLE else View.INVISIBLE
        binding.homeSetupPanel.visibility =
            if (readiness.childUsePermitted) View.GONE else View.VISIBLE

        if (readiness.childUsePermitted) {
            reevaluateLockReasonFromCache(this)
            reconcileKioskMode()
            if (redirectToLockScreenIfLocked()) return
            maybeShowPendingPhotoPreview()
            minimalistAdapter.updateAppsList()
            if (!LauncherPreferences.internal().started()) {
                LauncherPreferences.internal().started(true)
                LauncherPreferences.internal().startedTime(System.currentTimeMillis() / 1000L)
                requestNotificationPermission(this)
            }
            return
        }

        if (readiness.failedControl == "missing_bootstrap" && !isManagedOwner()) {
            binding.homeSetupMessage.setText(R.string.home_setup_waiting_for_owner)
            binding.homeSetupDetail.setText(R.string.home_setup_unmanaged_detail)
            binding.homeSetupAction.apply {
                setText(R.string.home_choose_launcher)
                visibility = View.VISIBLE
                isEnabled = true
                setOnClickListener { if (!isManagedOwner()) setDefaultHomeScreen(this@HomeActivity) }
            }
            return
        }

        binding.homeSetupMessage.setText(
            when (readiness.phase) {
                SetupPhase.WAITING_FOR_OWNER -> R.string.home_setup_waiting_for_owner
                SetupPhase.ENROLLING -> R.string.home_setup_enrolling
                SetupPhase.FETCHING_INITIAL_POLICY -> R.string.home_setup_fetching_policy
                SetupPhase.APPLYING_MANDATORY_CONTROLS -> R.string.home_setup_applying_controls
                SetupPhase.RECOVERY -> if (readiness.waitingForServer) R.string.home_setup_waiting_for_server else R.string.home_setup_recovery
                SetupPhase.READY -> R.string.home_setup_recovery
            },
        )
        binding.homeSetupDetail.text = readiness.failedControl?.let { failed ->
            when {
                failed == "server_setup_required" -> getString(R.string.compliance_parent_policy)
                failed in setOf("enrollment_network", "enrollment_server_error", "initial_policy_unavailable") ->
                    getString(R.string.home_setup_retry_detail)
                failed == "policy_connection_failed" -> getString(R.string.home_setup_policy_connection)
                failed == "policy_dns_failed" -> getString(R.string.home_setup_policy_dns)
                failed == "policy_tls_failed" -> getString(R.string.home_setup_policy_tls)
                failed == "policy_request_timeout" -> getString(R.string.home_setup_policy_timeout)
                failed == "policy_connect_failed" -> getString(R.string.home_setup_policy_connect_failed)
                failed.startsWith("policy_http_") -> getString(R.string.home_setup_policy_http, failed.removePrefix("policy_http_"))
                failed == "policy_authority_rejected" -> getString(R.string.home_setup_policy_rejected)
                failed == "managed_kiosk_pending" -> getString(R.string.home_setup_kiosk_pending)
                else -> getString(R.string.home_setup_control_failed, failed)
            }
        } ?: getString(
            when (readiness.nextAction) {
                SetupAction.WAIT_FOR_DEVICE_OWNER -> R.string.home_setup_wait_for_owner_detail
                SetupAction.RETRY_NETWORK -> R.string.home_setup_retry_detail
                SetupAction.SCAN_NEW_QR -> R.string.home_setup_scan_new_qr_detail
                SetupAction.CONTACT_PARENT -> R.string.home_setup_contact_parent_detail
                SetupAction.NONE -> R.string.home_setup_recovery
            },
        )
        val canRetry = readiness.nextAction == SetupAction.RETRY_NETWORK && readiness.retryable
        binding.homeSetupAction.setText(R.string.home_setup_retry)
        binding.homeSetupAction.setOnClickListener { retryReadinessIfAllowed() }
        binding.homeSetupAction.isEnabled = canRetry
        binding.homeSetupAction.visibility = if (canRetry) View.VISIBLE else View.GONE
        binding.homeSetupAction.tag = readiness
    }

    private fun isManagedOwner() =
        getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)

    private fun chooseLayout(onChanged: () -> Unit) {
        android.app.AlertDialog.Builder(this).setTitle(R.string.home_product_layout)
            .setItems(arrayOf(getString(R.string.home_product_icon_size), getString(R.string.home_product_grid_columns))) { _, selected ->
                if (selected == 0) {
                    android.app.AlertDialog.Builder(this).setTitle(R.string.home_product_icon_size)
                        .setSingleChoiceItems(
                            arrayOf(
                                getString(R.string.home_product_small),
                                getString(R.string.home_product_medium),
                                getString(R.string.home_product_large),
                            ),
                            homeAppearance.iconSize,
                        ) { dialog, size ->
                            homeAppearance.iconSize = size
                            onChanged()
                            dialog.dismiss()
                        }.show()
                } else {
                    val values = intArrayOf(0, 2, 3, 4, 5)
                    android.app.AlertDialog.Builder(this).setTitle(R.string.home_product_grid_columns)
                        .setSingleChoiceItems(
                            arrayOf(
                                getString(R.string.home_product_auto),
                                getString(R.string.home_product_two),
                                getString(R.string.home_product_three),
                                getString(R.string.home_product_four),
                                getString(R.string.home_product_five),
                            ),
                            values.indexOf(homeAppearance.columns).coerceAtLeast(0),
                        ) { dialog, choice ->
                            homeAppearance.columns = values[choice]
                            onChanged()
                            dialog.dismiss()
                        }.show()
                }
            }.show()
    }

    private fun launchPhotoPicker() {
        if (!childUsePermitted) return
        try {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (error: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.home_product_photo_picker_unavailable, Toast.LENGTH_SHORT).show()
        } catch (error: SecurityException) {
            Toast.makeText(this, R.string.home_product_photo_picker_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    /** Only called after readiness has permitted normal child home and no lock redirect is active. */
    private fun maybeShowPendingPhotoPreview() {
        val uri = pendingPhotoUri ?: return
        if (!childUsePermitted || photoPreviewShowing || LauncherPreferences.mdm().lockReason() != LockReason.NONE) return
        pendingPhotoUri = null
        photoPreviewShowing = true
        showPhotoPreview(uri)
    }

    private fun chooseAccent(onChanged: () -> Unit) {
        android.app.AlertDialog.Builder(this).setTitle(R.string.home_product_accent)
            .setSingleChoiceItems(
                arrayOf(
                    getString(R.string.home_product_accent_blue), getString(R.string.home_product_accent_green),
                    getString(R.string.home_product_accent_purple), getString(R.string.home_product_accent_orange),
                ), homeAppearance.accent,
            ) { dialog, accent ->
                homeAppearance.accent = accent
                onChanged()
                dialog.dismiss()
            }.show()
    }

    /** A confirmation preview keeps a picked document from becoming wallpaper until the child accepts it. */
    private fun showPhotoPreview(uri: Uri) {
        if (!childUsePermitted || LauncherPreferences.mdm().lockReason() != LockReason.NONE) {
            pendingPhotoUri = uri
            photoPreviewShowing = false
            return
        }
        val density = resources.displayMetrics.density
        val ratio = binding.homeMinimalistContainer.width.coerceAtLeast(1).toFloat() /
            binding.homeMinimalistContainer.height.coerceAtLeast(1)
        val previewWidth = minOf(280 * density, 320 * density * ratio).toInt().coerceAtLeast(1)
        val previewHeight = (previewWidth / ratio).toInt().coerceAtLeast(1)
        CoroutineScope(Dispatchers.IO).launch {
            val initial = homeAppearance.loadCroppedPhoto(uri, previewWidth, previewHeight, 1)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    photoPreviewShowing = false
                    return@runOnUiThread
                }
                if (!childUsePermitted || LauncherPreferences.mdm().lockReason() != LockReason.NONE) {
                    pendingPhotoUri = uri
                    photoPreviewShowing = false
                    return@runOnUiThread
                }
                if (initial == null) {
                    photoPreviewShowing = false
                    Toast.makeText(this@HomeActivity, R.string.home_product_photo_unavailable, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                var focal = 1
                val image = ImageView(this@HomeActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(previewWidth, previewHeight)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageDrawable(initial)
                }
                val hint = TextView(this@HomeActivity).apply {
                    setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
                    text = getString(R.string.home_product_focus_hint, getString(R.string.home_product_focus_center))
                }
                val content = LinearLayout(this@HomeActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(32, 16, 32, 8)
                    addView(image)
                    addView(hint)
                }
                val dialog = android.app.AlertDialog.Builder(this@HomeActivity)
                    .setTitle(R.string.home_product_preview_photo)
                    .setView(content)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.home_product_use_photo, null)
                    .create()
                image.setOnClickListener {
                    focal = (focal + 1) % 3
                    val focusName = getString(when (focal) {
                        0 -> R.string.home_product_focus_left
                        2 -> R.string.home_product_focus_right
                        else -> R.string.home_product_focus_center
                    })
                    hint.text = getString(R.string.home_product_focus_hint, focusName)
                    val selectedFocal = focal
                    CoroutineScope(Dispatchers.IO).launch {
                        val updated = homeAppearance.loadCroppedPhoto(uri, previewWidth, previewHeight, selectedFocal)
                        runOnUiThread {
                            if (dialog.isShowing && selectedFocal == focal && updated != null) image.setImageDrawable(updated)
                        }
                    }
                }
                dialog.setOnShowListener {
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        if (!childUsePermitted || redirectToLockScreenIfLocked()) {
                            dialog.dismiss()
                            photoPreviewShowing = false
                            return@setOnClickListener
                        }
                        homeAppearance.savePhoto(uri, focal)
                        dialog.dismiss()
                        photoPreviewShowing = false
                        recreate()
                    }
                }
                dialog.setOnDismissListener { photoPreviewShowing = false }
                dialog.show()
            }
        }
    }

    private fun retryReadinessIfAllowed() {
        val readiness = binding.homeSetupAction.tag as? SetupReadiness ?: return
        if (readiness.nextAction != SetupAction.RETRY_NETWORK || !readiness.retryable) return
        binding.homeSetupAction.isEnabled = false
        reconcileProvisioning(this).invokeOnCompletion {
            runOnUiThread { refreshSetupReadiness() }
        }
    }

    /** @return true if currently locked (and [LockActivity] was launched). */
    private fun redirectToLockScreenIfLocked(): Boolean {
        if (!childUsePermitted || !androidSetupComplete(this)) return false
        if (LauncherPreferences.mdm().lockReason() != LockReason.NONE) {
            LockActivity.start(this)
            return true
        }
        return false
    }

    /**
     * Entering lock-task mode is never automatic on the OS side (only removing the pinned
     * package from DevicePolicyManager.setLockTaskPackages() auto-exits it) - AppEnforcer only
     * configures the DPM-side state from a background Worker, so an Activity has to actually
     * call startLockTask()/stopLockTask() to enter/exit. Runs on every onResume() since neither
     * the pinned state nor this check survives reboot/process death on their own.
     */
    private fun reconcileKioskMode() {
        if (!childUsePermitted || !androidSetupComplete(this)) return
        val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val lockTaskState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            activityManager.lockTaskModeState
        } else {
            @Suppress("DEPRECATION")
            if (activityManager.isInLockTaskMode) {
                ActivityManager.LOCK_TASK_MODE_LOCKED
            } else {
                ActivityManager.LOCK_TASK_MODE_NONE
            }
        }
        val currentlyManagedLocked = lockTaskState == ActivityManager.LOCK_TASK_MODE_LOCKED
        val shouldBeLocked = LauncherPreferences.mdm().kioskEnabled()

        if (shouldBeLocked && !currentlyManagedLocked) {
            try {
                startLockTask()
            } catch (e: Exception) {
                android.util.Log.w("HomeActivity", "Managed lock-task transition was refused", e)
            }
        } else if (!shouldBeLocked && currentlyManagedLocked) {
            try {
                stopLockTask()
            } catch (e: Exception) {
                android.util.Log.w("HomeActivity", "Managed lock-task exit was refused", e)
            }
        }
    }

    override fun onStop() {
        if (!bootLocked) LauncherPreferences.getSharedPreferences()
            .unregisterOnSharedPreferenceChangeListener(sharedPreferencesListener)
        if (observingWizard) {
            contentResolver.unregisterContentObserver(wizardObserver)
            observingWizard = false
        }
        refreshHandler.removeCallbacks(refreshRunnable)
        super.onStop()
    }

    override fun onDestroy() {
        refreshHandler.removeCallbacks(finishHomeGesture)
        unlockReceiver?.let { unregisterReceiver(it) }
        unlockReceiver = null
        if (!bootLocked) {
            LauncherPreferences.getSharedPreferences()
                .unregisterOnSharedPreferenceChangeListener(sharedPreferencesListener)
            minimalistAdapter.destroy()
        }
        super.onDestroy()
    }

    override fun isHomeScreen(): Boolean {
        return true
    }
}

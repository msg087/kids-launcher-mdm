package com.kidslauncher.mdm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.os.Build
import android.os.Build.VERSION_CODES
import android.os.UserHandle
import android.os.UserManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import androidx.preference.PreferenceManager
import com.kidslauncher.mdm.apps.AbstractAppInfo
import com.kidslauncher.mdm.apps.AbstractDetailedAppInfo
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.BootState
import com.kidslauncher.mdm.server.startListenerAfterEnrollment
import com.kidslauncher.mdm.server.KidVpnService
import com.kidslauncher.mdm.server.androidSetupComplete
import com.kidslauncher.mdm.server.installManagementEventQueueBinding
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.preferences.migratePreferencesToNewVersion
import com.kidslauncher.mdm.preferences.resetPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Whether this user's credential-encrypted storage is unlocked yet. False only between a reboot
 * and the first unlock ("before first unlock") - the window in which [com.kidslauncher.mdm.ui.HomeActivity],
 * this app's one direct-boot-aware component, can run but nothing that touches SharedPreferences,
 * filesDir or cacheDir may, since all of those live in credential-encrypted storage.
 */
fun isUserUnlocked(context: Context): Boolean =
    context.getSystemService(UserManager::class.java).isUserUnlocked

/**
 * True once [LauncherPreferences] is initialized, i.e. the user has unlocked *and*
 * [Application.initAfterUnlock] has run. Not the same as [isUserUnlocked]: for a moment right after
 * the first unlock, storage is unlocked but initAfterUnlock hasn't run yet (it's waiting on the
 * main thread for ACTION_USER_UNLOCKED), and touching [LauncherPreferences] in that window crashes.
 * Code that can run before the first unlock (Find My Device's locked path) checks this, not
 * [isUserUnlocked], before reading [LauncherPreferences].
 */
@Volatile
var launcherPreferencesReady = false
    private set


class Application : android.app.Application() {
    val apps = MutableLiveData<List<AbstractDetailedAppInfo>>()

    private val profileAvailabilityBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // TODO: only update specific apps
            // use Intent.EXTRA_USER
            loadApps()
        }
    }

    // TODO: only update specific apps
    private val launcherAppsCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(p0: String?, p1: UserHandle?) {
            loadApps()
            if (launcherPreferencesReady) CoroutineScope(Dispatchers.IO).launch {
                com.kidslauncher.mdm.server.AppNetworkPolicy.restore(this@Application)
            }
        }

        override fun onPackageAdded(p0: String?, p1: UserHandle?) {
            loadApps()
            if (launcherPreferencesReady) CoroutineScope(Dispatchers.IO).launch {
                com.kidslauncher.mdm.server.AppNetworkPolicy.restore(this@Application)
            }
            // Reacts to this specific install immediately (no network round-trip, no waiting on
            // the next sync) - see AppEnforcer.enforceOnNewPackage's own doc comment. Called back
            // on the main thread by default; AppEnforcer.enforceOnNewPackage does DevicePolicyManager
            // Binder calls, which don't belong there (see the ANR this app already hit once from a
            // similar main-thread AppEnforcer call in SettingsFragmentLauncher).
            p0?.let { packageName ->
                CoroutineScope(Dispatchers.IO).launch {
                    AppEnforcer.enforceOnNewPackage(this@Application, packageName)
                }
            }
        }

        override fun onPackageChanged(p0: String?, p1: UserHandle?) {
            loadApps()
            // Updates can add/remove dangerous permissions, so run the same convergence path as a
            // fresh install. Device-policy Binder calls stay off the main callback thread.
            p0?.let { packageName ->
                CoroutineScope(Dispatchers.IO).launch {
                    AppEnforcer.enforceOnNewPackage(this@Application, packageName)
                }
            }
        }

        override fun onPackagesAvailable(p0: Array<out String>?, p1: UserHandle?, p2: Boolean) {
            // TODO
        }

        override fun onPackagesSuspended(packageNames: Array<out String>?, user: UserHandle?) {
            loadApps()
        }

        override fun onPackagesUnsuspended(packageNames: Array<out String>?, user: UserHandle?) {
            loadApps()
        }

        override fun onPackagesUnavailable(p0: Array<out String>?, p1: UserHandle?, p2: Boolean) {
            // TODO
        }

        override fun onPackageLoadingProgressChanged(
            packageName: String,
            user: UserHandle,
            progress: Float
        ) {
            // TODO
        }

        override fun onShortcutsChanged(
            packageName: String,
            shortcuts: MutableList<ShortcutInfo>,
            user: UserHandle
        ) {
            // TODO
        }
    }

    private var customAppNames: HashMap<AbstractAppInfo, String>? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, pref ->
        if (pref == getString(R.string.settings_apps_custom_names_key)) {
            synchronized(this) { customAppNames = LauncherPreferences.apps().customNames() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // TODO  Error: Invalid resource ID 0x00000000.
        // DynamicColors.applyToActivitiesIfAvailable(this)

        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            sendCrashNotification(this@Application, throwable)
            exitProcess(1)
        }

        // HomeActivity is direct-boot-aware, so this process can start before the first unlock
        // after a reboot - it's the HOME screen Android needs to finish booting, instead of the
        // Settings app's FallbackHome (see AppEnforcer.homeProviderPackages for why depending on
        // that went badly). Everything in initAfterUnlock() reads credential-encrypted storage
        // and would crash in that window, so it waits for ACTION_USER_UNLOCKED instead.
        if (isUserUnlocked(this)) {
            initAfterUnlock()
        } else {
            ContextCompat.registerReceiver(
                this,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        unregisterReceiver(this)
                        initAfterUnlock()
                    }
                },
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            // Closes the gap where the unlock lands between the check above and registering.
            if (isUserUnlocked(this)) initAfterUnlock()
        }
    }

    private val initialized = AtomicBoolean(false)

    /**
     * Everything that used to run unconditionally in [onCreate]. Idempotent - called from
     * [onCreate] when already unlocked, from the ACTION_USER_UNLOCKED receiver otherwise, and by
     * HomeActivity before it rebuilds itself on unlock (whichever of the two receivers fires
     * first wins). Main thread only.
     */
    fun initAfterUnlock() {
        if (!initialized.compareAndSet(false, true)) return

        val preferences = PreferenceManager.getDefaultSharedPreferences(this)
        LauncherPreferences.init(preferences, this.resources)
        launcherPreferencesReady = true
        // The producer stays non-durable by design; its candidates enter the
        // one identity-bound durable queue only after preferences are usable.
        installManagementEventQueueBinding(this)

        // Try to restore old preferences
        migratePreferencesToNewVersion(this)

        // First time opening the app: set defaults
        // (the rest of first-launch setup happens in HomeActivity#onStart)
        // Enrollment can finish in Settings or the provisioning wizard before HOME is
        // ever opened. A later package update must not erase its token or cached policy.
        if (!LauncherPreferences.internal().started() && !LauncherPreferences.mdm().enrolled()) {
            resetPreferences(this)
        }

        // Find My Device's before-first-unlock copy of the server URL/token - see BootState.
        BootState.mirror(this)
        if (com.kidslauncher.mdm.server.ParentGoogleSetup.needsRecovery(this)) {
            CoroutineScope(Dispatchers.IO).launch {
                com.kidslauncher.mdm.server.ParentGoogleSetup.close(this@Application)
            }
        }


        LauncherPreferences.getSharedPreferences()
            .registerOnSharedPreferenceChangeListener(listener)


        val launcherApps = getSystemService(LAUNCHER_APPS_SERVICE) as LauncherApps
        launcherApps.registerCallback(launcherAppsCallback)

        if (Build.VERSION.SDK_INT >= VERSION_CODES.N) {
            val filter = IntentFilter().also {
                if (Build.VERSION.SDK_INT >= VERSION_CODES.VANILLA_ICE_CREAM) {
                    it.addAction(Intent.ACTION_PROFILE_AVAILABLE)
                    it.addAction(Intent.ACTION_PROFILE_UNAVAILABLE)
                } else {
                    it.addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
                    it.addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
                }
            }
            ContextCompat.registerReceiver(
                this, profileAvailabilityBroadcastReceiver, filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }

        loadApps()

        createNotificationChannels(this)

        // CommandListenerService both holds the SSE connection and drives the periodic backstop
        // sync directly off its own timer - see that class's doc comment for why this replaced a
        // separate WorkManager-based schedule() call here.
        // Android may start this process only to negotiate provisioning, before Device
        // Owner privileges exist. The successful enrollment path starts the listener.
        if (androidSetupComplete(this) && LauncherPreferences.mdm().enrolled()) {
            startListenerAfterEnrollment(this)
        }

        // The on-device DNS filter is the device's baseline network path now, not an
        // admin-configurable feature - see CLAUDE.md's on-device-filtering migration writeup.
        // Fails soft if not ready yet (no VPN consent granted) and gets retried via Android's own
        // always-on-VPN management once AppEnforcer.apply grants consent - see KidVpnService's own
        // doc comment. Gated on the cached vpnFilterEnabled preference (PolicyResponse.vpnFilterEnabled,
        // see AppEnforcer.applyVpnRestrictions) so a device a parent has turned filtering off for
        // doesn't flash it back on for a moment on every launch before the first sync corrects it.
        if (androidSetupComplete(this) &&
            LauncherPreferences.mdm().enrolled() &&
            LauncherPreferences.mdm().vpnFilterEnabled()
        ) {
            KidVpnService.start(this)
        }
        // The embedded tailnet connection deliberately does NOT kick off here - TsnetClient.connect
        // runs tsnet's native Go/cgo runtime, a real crash surface (see that class's own doc
        // comment on the GrapheneOS hardened_malloc risk and the prior real SIGABRT incident this
        // app already hit once). Application.onCreate() is the earliest possible point in the
        // process's life, racing the very first UI paint after unlock - a crash here has no chance
        // to have shown anything yet. HomeActivity's first onResume() is the trigger instead, after
        // the launcher itself has actually rendered; MdmSyncWorker's regular sync cycle is the
        // retry-until-connected backstop either way, same as before.
    }

    @Synchronized
    fun getCustomAppNames(): HashMap<AbstractAppInfo, String> {
        return (customAppNames ?: LauncherPreferences.apps().customNames() ?: HashMap())
            .also { customAppNames = it }
    }

    // Package changes often arrive in bursts during policy enforcement. Only one icon
    // scan may run at a time; retain a single follow-up for changes during a scan.
    private val appRefreshes = kotlinx.coroutines.channels.Channel<Unit>(
        kotlinx.coroutines.channels.Channel.CONFLATED
    )
    private val inventoryWorker by lazy {
        CoroutineScope(Dispatchers.Default).launch {
            for (ignored in appRefreshes) {
                try {
                    apps.postValue(getApps(packageManager, applicationContext))
                } catch (e: RuntimeException) {
                    android.util.Log.w("Launcher", "App inventory refresh failed", e)
                }
            }
        }
    }

    private fun loadApps() {
        inventoryWorker.start()
        appRefreshes.trySend(Unit)
    }
}

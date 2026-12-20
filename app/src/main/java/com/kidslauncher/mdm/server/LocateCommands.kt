package com.kidslauncher.mdm.server

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.kidslauncher.mdm.NOTIFICATION_CHANNEL_RING
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.RING_NOTIFICATION_ID
import com.kidslauncher.mdm.launcherPreferencesReady
import com.kidslauncher.mdm.preferences.LauncherPreferences
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

private const val LOG_TAG = "LocateCommands"
private const val RING_DURATION_MS = 30_000L
// How long an active fix may take. Routine syncs stay short so they never stall the sync they run
// in; an explicit ring/locate (or the once-per-boot report before first unlock) gets much longer,
// since a GPS cold start indoors routinely needs more than 15s - confirmed live on the GrapheneOS
// Pixel, where every 15s attempt came back empty and nothing ever reached the map.
private const val ROUTINE_LOCATION_TIMEOUT_MS = 20_000L
private const val FORCED_LOCATION_TIMEOUT_MS = 120_000L

// An active fetch (requestFreshFix) shows Android's location-in-use indicator and visibly slows
// down the sync it runs in - confirmed live, reported as "Sync now takes longer and the green
// location dot shows up every time." Doing that on every single 2-minute/manual sync is overkill
// for a trail that's meant to update every so often, not continuously - so it's throttled to once
// per this interval, except when a `ring`/`locate` command explicitly asks for a fresh fix right
// now (see MdmSyncWorker.currentLocationReport's forceFresh argument).
private const val ACTIVE_LOCATION_FETCH_THROTTLE_MS = 10 * 60 * 1000L
private const val CACHED_LOCATION_PROVIDER = "kid_phone_cached"

// Android's location-in-use indicator fires on *any* LocationManager query that returns a fix -
// confirmed live, the passive getLastKnownLocation() fallback below was still triggering it (and
// still touching LocationManager) on every throttled-skip sync, even after gating the active fetch
// alone. This app now keeps its own copy of the last fix it obtained instead, so a skipped cycle
// can hand that back without calling into LocationManager at all.
@Serializable
private data class CachedFix(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float?,
    val timeMs: Long,
)

/**
 * Find My Device: locate/ring/lock/wipe, dispatched from [MdmSyncWorker] whenever the server's
 * `pendingCommand` is present - never a push, same 2-minute-polling tradeoff as everything else in
 * this app. Same "direct, silent Device-Owner API" style as [QuickControls].
 */
object LocateCommands {

    /**
     * Plain [android.location.LocationManager], never `FusedLocationProviderClient` - this app has
     * no Google Play Services anywhere (GrapheneOS has none). Self-grants the location permissions
     * first, and - separately - ensures the phone's system-wide Location toggle is on, since
     * `LocationManager` returns nothing at all while it's off, regardless of any permission held
     * (the same platform-level gate discovered tonight while building the WiFi network picker,
     * except there it was a surprising side effect of scanning APIs; here it's simply what the
     * Location toggle fundamentally controls). Unlike the WiFi picker's screen-scoped enable/restore,
     * this leaves Location on rather than toggling it back off - Find My Device is an ongoing
     * background feature, not a single screen visit, so there's nothing meaningful to "restore" to.
     */
    suspend fun currentLocation(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        forceFresh: Boolean = false,
    ): Location? {
        QuickControls.selfGrantPermission(
            context,
            dpm,
            admin,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        )
        QuickControls.selfGrantPermission(
            context,
            dpm,
            admin,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        QuickControls.selfGrantPermission(
            context,
            dpm,
            admin,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )

        // Diagnostic - unlike every other permission self-granted in this app,
        // ACCESS_BACKGROUND_LOCATION hasn't been confirmed to actually work via Device-Owner
        // self-grant. If it silently fails, this makes that visible in logs immediately instead of
        // another guessing cycle like tonight's WiFi/Bluetooth scan diagnosis.
        val backgroundGranted = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        Log.i(LOG_TAG, "currentLocation: ACCESS_BACKGROUND_LOCATION granted=$backgroundGranted")

        if (!QuickControls.isLocationEnabled(context)) {
            QuickControls.setLocationEnabled(dpm, admin, true)
        }

        // Before the first unlock (Find My Device's locked path) the throttle timestamp and cached
        // fix below live in unreadable credential-encrypted storage - every call is then treated
        // as a due/forced fetch, which is fine since that path only asks for a location on an
        // explicit ring/locate command or once right after boot.
        val prefsReady = launcherPreferencesReady
        val throttleElapsed = !prefsReady ||
            System.currentTimeMillis() - LauncherPreferences.mdm().lastActiveLocationFetchAtMs() >=
            ACTIVE_LOCATION_FETCH_THROTTLE_MS

        // A skipped cycle (not forced, throttle window still open) hands back our own last-cached
        // fix directly - no LocationManager call at all, so no location-in-use indicator and no
        // sync slowdown. Only a due/forced cycle below touches LocationManager.
        if (!forceFresh && !throttleElapsed) {
            loadCachedFix()?.let { return it }
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

        // getLastKnownLocation is purely passive - it only ever returns a location if something
        // else on the device already requested a fresh fix recently. Confirmed live: with
        // permission granted and Location on, every provider still returned null forever because
        // nothing had actively triggered GPS/network on this device. requestFreshFix() below
        // actively asks for one; both this and the passive fallback below are only reached on a
        // due/forced cycle (a `ring`/`locate` command, the throttle window elapsing, or no cache
        // yet at all) - confirmed live that doing either on every single sync visibly slowed it
        // down and showed the location-in-use indicator every time, which isn't needed for a trail
        // that's meant to update periodically, not continuously. Written synchronously (commit(),
        // not the generated setter's apply()) for the same reason as TrackedAppUpdateState.save -
        // a due cycle often runs right before checkForTrackedAppUpdates triggers a self-update,
        // which SIGKILLs this process, and an async write can lose the race against that kill.
        if (prefsReady) saveLastActiveFetchAt(context, System.currentTimeMillis())
        val timeoutMs = if (forceFresh) FORCED_LOCATION_TIMEOUT_MS else ROUTINE_LOCATION_TIMEOUT_MS
        val fresh = requestFreshFix(context, lm, timeoutMs) ?: try {
            val providers = mutableListOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                providers.add(LocationManager.FUSED_PROVIDER)
            }
            providers
                .mapNotNull { provider ->
                    try {
                        lm.getLastKnownLocation(provider)
                    } catch (e: Exception) {
                        null
                    }
                }
                .maxByOrNull { it.time }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to read cached location", e)
            null
        }

        if (!prefsReady) return fresh
        if (fresh != null) {
            saveCachedFix(context, fresh)
        }
        return fresh ?: loadCachedFix()
    }

    private fun loadCachedFix(): Location? {
        val raw = LauncherPreferences.mdm().cachedLocationJson() ?: return null
        return try {
            val cached: CachedFix = ServerJson.decodeFromString(raw)
            Location(CACHED_LOCATION_PROVIDER).apply {
                latitude = cached.latitude
                longitude = cached.longitude
                cached.accuracy?.let { accuracy = it }
                time = cached.timeMs
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to decode cached location fix", e)
            null
        }
    }

    // Both writes below commit() synchronously rather than going through the generated
    // apply()-based setters - see the call site's comment on why an async write here can lose the
    // race against a same-cycle self-update's SIGKILL.
    private fun saveCachedFix(context: Context, location: Location) {
        val cached = CachedFix(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracy = if (location.hasAccuracy()) location.accuracy else null,
            timeMs = location.time,
        )
        val key = LauncherPreferences.mdm().keys().cachedLocationJson()
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putString(key, ServerJson.encodeToString(cached))
            .commit()
    }

    private fun saveLastActiveFetchAt(context: Context, timeMs: Long) {
        val key = LauncherPreferences.mdm().keys().lastActiveLocationFetchAtMs()
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putLong(key, timeMs)
            .commit()
    }

    /**
     * Actively requests a fresh fix via the modern one-shot [LocationManager.getCurrentLocation]
     * API (no Google Play Services needed, unlike `FusedLocationProviderClient`), bridged into a
     * suspend call since [MdmSyncWorker] already runs in a coroutine. Bounded by [timeoutMs] so a
     * fix that can't be acquired (e.g. deep indoors) can never stall a sync cycle indefinitely.
     *
     * Prefers the platform's fused provider (GPS + Wi-Fi/cell network location combined - AOSP's own
     * on GrapheneOS, Google's on a GMS phone; neither needs Play Services through this API). Picking
     * raw GPS whenever it was enabled - as this used to - meant network location, the only source
     * that works indoors, was never even tried on a phone that has it.
     */
    private suspend fun requestFreshFix(context: Context, lm: LocationManager, timeoutMs: Long): Location? {
        val provider = listOf(
            LocationManager.FUSED_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
        ).firstOrNull { lm.isProviderEnabled(it) } ?: return null
        // A one-update requestLocationUpdates, not getCurrentLocation: the platform silently caps
        // getCurrentLocation at 30s (seen live as `duration=+30s0ms` in `dumpsys location` despite
        // asking for 60s), and a GPS-only phone - the GrapheneOS Pixel has no network location
        // provider at all - needed longer than that even by a window.
        val request = LocationRequest.Builder(1_000L)
            .setDurationMillis(timeoutMs)
            .setMaxUpdates(1)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .build()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        lm.removeUpdates(this)
                        if (cont.isActive) cont.resume(location)
                    }
                }
                cont.invokeOnCancellation { lm.removeUpdates(listener) }
                try {
                    lm.requestLocationUpdates(provider, request, context.mainExecutor, listener)
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Failed to request fresh location fix", e)
                    lm.removeUpdates(listener)
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    @Volatile
    private var ringPlayer: MediaPlayer? = null
    private var ringTone: ToneGenerator? = null

    private var originalRingerMode: Int? = null
    private val restoredStreams = mutableMapOf<Int, Int>()
    private val ringHandler = Handler(Looper.getMainLooper())
    private var ringTimeoutRunnable: Runnable? = null
    private const val RING_STATE_PREFS = "ring_recovery"
    private const val RING_STATE_KEY = "state"

    /**
     * Forces every stream that could plausibly gate audible output to max volume and loops the
     * device's own configured alarm sound for [RING_DURATION_MS] (or until [stopRingAndRestore] is
     * called first - via the notification's "Stop Ringing" action, or a `stop_ring` command from
     * the server). The alarm stream alone is *supposed* to be enough - it's specifically designed
     * by the platform to bypass silent/DND mode, the same reason a real alarm clock still rings
     * then - but confirmed live that it wasn't loud enough on its own, so this also explicitly
     * forces the ringer mode off silent (belt-and-suspenders against any OEM/ROM-level interaction
     * between ringer mode and perceived alarm loudness) and raises RING/NOTIFICATION/MUSIC
     * alongside ALARM in case actual playback ends up routed differently than
     * `AudioAttributes.USAGE_ALARM` alone implies on this hardware. No special permission needed
     * for any of this, unlike most other "override the user's settings" asks in this app. Uses
     * whatever alarm sound the phone already has configured rather than bundling a new audio asset.
     */
    fun ring(context: Context) {
        try {
            // A prior process may have died after raising volumes; restore it before a new ring
            // snapshots the current state, otherwise duplicates would make the max volume permanent.
            restoreInterruptedRing(context)
            stopRingPlayback()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            // Best-effort - changing ringer mode needs Do-Not-Disturb/notification-policy access,
            // which isn't something Device Owner can silently grant itself the way runtime
            // permissions are elsewhere in this app. Its own try/catch so a failure here (no DND
            // access) can't take down the alarm-stream playback below, which needs no permission
            // at all and is the part that actually matters.
            try {
                originalRingerMode = audioManager.ringerMode
                audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to set ringer mode (likely missing DND access)", e)
            }

            restoredStreams.clear()
            listOf(
                AudioManager.STREAM_ALARM,
                AudioManager.STREAM_RING,
                AudioManager.STREAM_NOTIFICATION,
                AudioManager.STREAM_MUSIC,
            ).forEach { stream ->
                restoredStreams[stream] = audioManager.getStreamVolume(stream)
                try {
                    if (stream == AudioManager.STREAM_MUSIC) MediaVolume.evaluate(context, requested = 100)
                    else audioManager.setStreamVolume(stream, audioManager.getStreamMaxVolume(stream), 0)
                } catch (e: Exception) {
                    // Some streams (e.g. STREAM_RING on a device with no telephony) can reject
                    // this - never let one failing stream block the others.
                    Log.w(LOG_TAG, "Failed to raise stream $stream", e)
                }
            }
            persistRingState(context, originalRingerMode, restoredStreams)

            val player = try {
                val alarmUri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getValidRingtoneUri(context)
                MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    setDataSource(context, alarmUri)
                    isLooping = true
                    prepare()
                    start()
                }
            } catch (e: Exception) {
                // The alarm sound is usually a content:// URI served by MediaProvider, which may
                // not be readable before the first unlock after a reboot - a generated tone
                // needs no files at all, so ringing still works on a just-rebooted lost phone.
                Log.w(LOG_TAG, "Alarm sound unavailable - falling back to a generated tone", e)
                null
            }
            ringPlayer = player
            if (player == null) {
                ringTone = ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME).also {
                    it.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, RING_DURATION_MS.toInt())
                }
            }

            showStopRingNotification(context)

            val timeout = Runnable { stopRingAndRestore(context) }
            ringTimeoutRunnable = timeout
            ringHandler.postDelayed(timeout, RING_DURATION_MS)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to ring device", e)
        }
    }

    /**
     * Stops playback, restores every volume/ringer-mode change [ring] made, and cancels the
     * notification - called either by [RING_DURATION_MS] naturally elapsing, the notification's
     * "Stop Ringing" action ([StopRingReceiver]), or a `stop_ring` command from the server
     * ([MdmSyncWorker]'s dispatch). Safe to call more than once (e.g. both the timeout and a manual
     * stop racing) - each step is independently guarded.
     */
    fun stopRingAndRestore(context: Context) {
        ringTimeoutRunnable?.let { ringHandler.removeCallbacks(it) }
        ringTimeoutRunnable = null
        stopRingPlayback()

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val persisted = loadRingState(context)
        val streams = if (restoredStreams.isEmpty()) persisted?.streams.orEmpty() else restoredStreams
        streams.forEach { (stream, volume) ->
            try {
                if (stream == AudioManager.STREAM_MUSIC) MediaVolume.evaluate(context, restoreIndex = volume)
                else audioManager.setStreamVolume(stream, volume, 0)
            } catch (e: Exception) {
                // Best-effort restore - harmless if it fails.
            }
        }
        restoredStreams.clear()
        try {
            (originalRingerMode ?: persisted?.ringerMode)?.let { audioManager.ringerMode = it }
        } catch (e: Exception) {
            // Best-effort restore - harmless if it fails.
        }
        originalRingerMode = null
        clearRingState(context)

        cancelStopRingNotification(context)
    }

    /** Called by the service on every process start; playback cannot survive a crash, volume can. */
    fun restoreInterruptedRing(context: Context) {
        if (loadRingState(context) != null) stopRingAndRestore(context)
    }

    private data class PersistedRingState(val ringerMode: Int?, val streams: Map<Int, Int>)

    private fun ringPrefs(context: Context) = context.createDeviceProtectedStorageContext()
        .getSharedPreferences(RING_STATE_PREFS, Context.MODE_PRIVATE)

    private fun persistRingState(context: Context, ringerMode: Int?, streams: Map<Int, Int>) {
        val streamJson = JSONObject()
        streams.forEach { (stream, volume) -> streamJson.put(stream.toString(), volume) }
        ringPrefs(context).edit()
            .putString(RING_STATE_KEY, JSONObject().put("ringer_mode", ringerMode).put("streams", streamJson).toString())
            .commit()
    }

    private fun loadRingState(context: Context): PersistedRingState? = try {
        val value = ringPrefs(context).getString(RING_STATE_KEY, null) ?: return null
        val json = JSONObject(value)
        val streamsJson = json.optJSONObject("streams") ?: return null
        val streams = buildMap {
            streamsJson.keys().forEach { key ->
                key.toIntOrNull()?.let { stream -> put(stream, streamsJson.optInt(key)) }
            }
        }
        PersistedRingState(
            ringerMode = if (json.isNull("ringer_mode")) null else json.getInt("ringer_mode"),
            streams = streams,
        )
    } catch (_: Exception) {
        null
    }

    private fun clearRingState(context: Context) {
        ringPrefs(context).edit().remove(RING_STATE_KEY).commit()
    }

    private fun stopRingPlayback() {
        try {
            ringPlayer?.stop()
            ringPlayer?.release()
            ringTone?.stopTone()
            ringTone?.release()
        } catch (e: Exception) {
            // Already stopped/released - harmless.
        } finally {
            ringPlayer = null
            ringTone = null
        }
    }

    /**
     * A HIGH-importance notification (its own channel, see [NOTIFICATION_CHANNEL_RING]) with a
     * "Stop Ringing" action - the whole reason this exists is to give the kid an obvious,
     * immediate way to silence the alarm once they unlock the device, rather than it just blaring
     * with no visible control. `setOngoing(true)` so it can't be swiped away by accident while the
     * ring is still active - it's cancelled properly by [cancelStopRingNotification] once the ring
     * actually stops, whether via timeout, the notification's own button, or a server command.
     */
    private fun showStopRingNotification(context: Context) {
        val stopIntent = Intent(context, StopRingReceiver::class.java)
        val stopPendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_RING)
            .setSmallIcon(R.drawable.baseline_settings_24)
            .setContentTitle(context.getString(R.string.notification_ring_title))
            .setContentText(context.getString(R.string.notification_ring_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .addAction(
                R.drawable.baseline_close_24,
                context.getString(R.string.notification_ring_stop_action),
                stopPendingIntent,
            )
            .build()

        try {
            NotificationManagerCompat.from(context).notify(RING_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Failed to show stop-ring notification (missing POST_NOTIFICATIONS?)", e)
        }
    }

    private fun cancelStopRingNotification(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(RING_NOTIFICATION_ID)
        } catch (e: Exception) {
            // Harmless - notification may already be gone.
        }
    }

    fun lock(dpm: DevicePolicyManager, admin: ComponentName): Boolean {
        return try {
            dpm.lockNow()
            true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to lock device", e)
            false
        }
    }

    /** Irreversible - the caller never gets an acknowledgement back, since the device is gone. */
    fun wipe(dpm: DevicePolicyManager, admin: ComponentName) {
        try {
            dpm.wipeData(0)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to wipe device", e)
        }
    }
}

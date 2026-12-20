package com.kidslauncher.mdm.server

import android.content.Context
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

// Limits round down; user requests round to the nearest representable stream step.
internal fun mediaTarget(max: Int, before: Int, limit: Int, requested: Int?): Int {
    val cap = max * limit.coerceIn(0, 100) / 100
    return minOf(cap, requested?.let { (it * max + 50) / 100 } ?: before)
}

internal object MediaVolume {
    data class Reading(val percent: Int?, val output: String, val status: String, val targetReached: Boolean = false)

    private val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
    private const val stream = AudioManager.STREAM_MUSIC

    private fun output(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "speaker"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "wired/USB"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_HEARING_AID -> "Bluetooth"
        else -> "unknown"
    }

    @Synchronized
    fun evaluate(context: Context, requested: Int? = null, restoreIndex: Int? = null): Reading = try {
        val audio = context.getSystemService(AudioManager::class.java)
        val prefs = BootState.prefs(context)
        val speaker = prefs.getInt("speakerMax", 100)
        val wired = prefs.getInt("wiredMax", 100)
        val bluetooth = prefs.getInt("bluetoothMax", 100)
        val routes = audio.getAudioDevicesForAttributes(media).map { output(it.type) }.distinct()
        val fallback = minOf(speaker, wired, bluetooth)
        val limit = routes.minOfOrNull {
            when (it) {
                "speaker" -> speaker
                "wired/USB" -> wired
                "Bluetooth" -> bluetooth
                else -> fallback
            }
        } ?: fallback
        val output = routes.singleOrNull() ?: if (routes.isEmpty()) "unknown" else "multiple"
        val max = audio.getStreamMaxVolume(stream)
        require(max > 0)
        val cap = max * limit.coerceIn(0, 100) / 100
        val before = audio.getStreamVolume(stream)
        val target = mediaTarget(max, restoreIndex ?: before, limit, requested)
        var rejected = false
        if (before != target && !audio.isVolumeFixed) {
            try {
                audio.setStreamVolume(stream, target, 0)
            } catch (_: SecurityException) {
                // Some platform policies reject writes even when the stream is readable.
                rejected = true
            }
        }
        val after = audio.getStreamVolume(stream)
        val status = when {
            rejected -> "unavailable"
            audio.isVolumeFixed -> "fixed volume"
            after > cap -> "above limit"
            limit == 100 -> "unrestricted"
            else -> "within limit"
        }
        Reading((after * 100 + max / 2) / max, output, status, after == target)
    } catch (_: RuntimeException) {
        Reading(null, "unknown", "unavailable")
    }

    fun command(context: Context, command: String): Pair<Boolean, String> {
        val percent = command.substringAfter("volume:", "").toIntOrNull()
        if (!command.startsWith("volume:") || percent == null || percent !in 0..100) return false to "unsupported command"
        val result = evaluate(context, percent)
        return result.targetReached to "${result.percent ?: "unknown"}% (${result.status})"
    }
}

/** Observe system changes without a recording, an audio track, or a polling timer. */
internal class MediaVolumeMonitor(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val router = context.getSystemService(MediaRouter::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val check = Runnable { MediaVolume.evaluate(context) }
    private val settledRouteCheck = Runnable { MediaVolume.evaluate(context) }
    private fun changed() {
        handler.removeCallbacks(check)
        handler.post(check)
    }
    private fun routeChanged() {
        changed()
        // Audio policy can restore the destination's saved stream index after the callback.
        handler.removeCallbacks(settledRouteCheck)
        handler.postDelayed(settledRouteCheck, 350)
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) = routeChanged()
        override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) = routeChanged()
    }
    private val settings = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = changed()
    }
    private val routes = object : MediaRouter.SimpleCallback() {
        override fun onRouteSelected(router: MediaRouter, type: Int, route: MediaRouter.RouteInfo) = routeChanged()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = routeChanged()
        override fun onRouteVolumeChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = changed()
    }
    private fun registerSafely(block: () -> Unit) {
        try { block() } catch (e: RuntimeException) {
            Log.w("MediaVolume", "Audio notification registration unavailable", e)
        }
    }
    fun start() {
        registerSafely { audio.registerAudioDeviceCallback(devices, handler) }
        registerSafely { router.addCallback(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, routes, 0) }
        registerSafely { context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, settings) }
        changed()
    }
    fun stop() {
        registerSafely { audio.unregisterAudioDeviceCallback(devices) }
        registerSafely { router.removeCallback(routes) }
        registerSafely { context.contentResolver.unregisterContentObserver(settings) }
        handler.removeCallbacks(check)
        handler.removeCallbacks(settledRouteCheck)
    }
}

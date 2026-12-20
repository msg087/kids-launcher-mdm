package com.kidslauncher.mdm.server

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.SystemClock
import com.kidslauncher.mdm.server.dto.NetworkCounter
import com.kidslauncher.mdm.server.dto.NetworkUsage

internal object NetworkMeter {
    private var lastRead = -900_000L
    private var lastStatus = ""

    @Suppress("DEPRECATION")
    @Synchronized fun snapshot(context: Context): NetworkUsage? {
        val now = SystemClock.elapsedRealtime()
        val status = AppNetworkPolicy.status
        if (now - lastRead < 900_000 && status == lastStatus) return null
        val manager = context.getSystemService(NetworkStatsManager::class.java)
        val end = System.currentTimeMillis()
        val totals = mutableMapOf<Int, LongArray>()
        val sources = mutableListOf<String>()
        for ((type, label) in listOf(ConnectivityManager.TYPE_WIFI to "Wi-Fi", ConnectivityManager.TYPE_MOBILE to "mobile")) {
            try {
                val partial = mutableMapOf<Int, LongArray>()
                val stats = manager.querySummary(type, null, end - 86_400_000L, end) ?: continue
                stats.use {
                    val bucket = NetworkStats.Bucket()
                    while (it.getNextBucket(bucket)) {
                        val pair = partial.getOrPut(bucket.uid) { LongArray(2) }
                        pair[0] += bucket.txBytes
                        pair[1] += bucket.rxBytes
                    }
                }
                partial.forEach { (uid, values) ->
                    val pair = totals.getOrPut(uid) { LongArray(2) }
                    pair[0] += values[0]; pair[1] += values[1]
                }
                sources.add(label)
            } catch (_: RuntimeException) { /* Show which transports actually reported. */ }
        }
        val rows = totals.filterValues { it[0] > 0 || it[1] > 0 }.map { (uid, bytes) ->
            val names = context.packageManager.getPackagesForUid(uid)?.sorted()?.joinToString(", ")
            NetworkCounter((names ?: "System / UID $uid").take(1000), bytes[0], bytes[1])
        }.sortedByDescending { it.up + it.down }
        lastRead = now
        lastStatus = status
        return NetworkUsage(if (sources.isEmpty()) "Per-app counters unavailable" else "Reported: ${sources.joinToString()}",
            status, TrafficStats.getTotalTxBytes(), TrafficStats.getTotalRxBytes(), rows.take(2048))
    }
}

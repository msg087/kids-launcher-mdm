package com.kidslauncher.mdm.server

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kidslauncher.mdm.NOTIFICATION_CHANNEL_VPN_FILTER
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.VPN_FILTER_NOTIFICATION_ID
import com.kidslauncher.mdm.preferences.LauncherPreferences
import kotlinx.serialization.decodeFromString
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.pcap4j.packet.IpSelector
import org.pcap4j.packet.IpV4Packet
import org.pcap4j.packet.UdpPacket
import org.pcap4j.packet.UnknownPacket
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.SOARecord
import org.xbill.DNS.Section

private const val LOG_TAG = "KidVpnService"

// RFC 5737 documentation-only range - guaranteed never routable on any real network, so it can't
// collide with anything the underlying WiFi/cellular network actually uses. Matches DNS66's own
// choice of fake DNS-server address for exactly this reason (see this repo's CLAUDE.md for the
// full design writeup - DNS66's real architecture, verified against its actual source rather than
// assumed, is what this whole approach is adapted from).
private const val VPN_INTERFACE_ADDRESS = "192.0.2.1"
private const val FAKE_DNS_SERVER = "192.0.2.2"
private const val MTU = 32767

/**
 * The launcher's on-device ad/content DNS filter - replaces the retired DoT-to-Pi Private DNS
 * approach (see CLAUDE.md) and the standalone Tailscale app's role in device-wide traffic (see
 * [TsnetClient] for the tailnet-management-traffic side, which this is unrelated to).
 *
 * Architecture (adapted from DNS66's real implementation, not invented from scratch - see
 * CLAUDE.md): rather than capturing all device traffic (`0.0.0.0/0`), this advertises a single
 * fake DNS server address ([FAKE_DNS_SERVER], from a documentation-only IP range that can never
 * collide with a real network) via [Builder.addDnsServer] plus a host route just for that address.
 * Android's system resolver then directs all normal DNS resolution there, while every other kind
 * of traffic never matches any route this service adds and flows over the real network completely
 * untouched - no general-purpose NAT/TCP relay engine needed at all, which is what makes this
 * approach dramatically simpler (and lower-risk) than full-capture would be. The tradeoff: an app
 * that hardcodes its own arbitrary DNS server or does its own embedded DoH resolution bypasses
 * this - see [AppEnforcer.applyPrivateDnsLock]'s simplified form for why Private DNS stays locked
 * to Opportunistic (closing the most common version of that gap), and CLAUDE.md for the rest.
 *
 * Every DNS query that arrives is checked against [DnsFilterEngine]; blocked domains get a
 * synthesized NODATA response (empty answer, NOERROR + a negative-cache SOA - the same technique
 * DNS66 itself uses, chosen because it's well-handled by virtually every DNS client without the
 * retry storms NXDOMAIN sometimes provokes), allowed ones get forwarded to the admin-configured
 * public DoT resolver and the real response relayed back.
 */
class KidVpnService : VpnService() {
    @Volatile private var uplink: Network? = null
    private val uplinkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { uplink = network }
        override fun onLost(network: Network) {
            if (uplink == network) uplink = null
        }
    }
    private var watchingUplink = false
    @Volatile private var pfd: ParcelFileDescriptor? = null
    @Volatile private var lastForward: Pair<ParcelFileDescriptor, String>? = null
    private var nextWarningAt = 0L

    @Synchronized private fun warnLimited(message: String, error: Exception? = null) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextWarningAt) return
        nextWarningAt = now + 60_000
        Log.w(LOG_TAG, message, error)
    }
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    // DoT forwarding waits up to five seconds. Without a cap, a packet burst
    // could retain one coroutine and packet copy per request until the process
    // is killed. Excess packets are deterministically dropped; normal DNS
    // retry behavior recovers them.
    private val inFlight = Semaphore(32)

    override fun onCreate() {
        super.onCreate()
        // Must be the first thing this service does, unconditionally - see CommandListenerService's
        // own established gotcha for this same API-34 requirement (this is also a Service).
        startForeground(VPN_FILTER_NOTIFICATION_ID, buildNotification())
        // Observe Android's preferred physical network without requesting or binding one.
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            getSystemService(ConnectivityManager::class.java)
                .registerBestMatchingNetworkCallback(request, uplinkCallback, mainHandler)
            watchingUplink = true
        } catch (e: RuntimeException) {
            Log.w(LOG_TAG, "Management DNS will use the system resolver", e)
        }
        instance = this
        AppNetworkPolicy.restore(applicationContext)
        DnsFilterEngine.loadFromDisk(applicationContext)
        if (LauncherPreferences.mdm().vpnFilterEnabled()) startVpn()
    }

    /** Apps the current tunnel leaves out (see [bypassPackages]) - main thread only. */
    @Volatile private var appliedBypass: List<String> = emptyList()

    /** [start] on an already-running service (and every delivered start) - main thread, like
     * every other touch of [pfd]. Brings the tunnel up, or rebuilds it when the apps it should
     * leave out have changed: a parent ticked/unticked one, or a ticked app got installed. */
    private fun ensureRunning() {
        if (instance !== this) return
        if (!LauncherPreferences.mdm().vpnFilterEnabled()) return
        if (pfd == null) {
            startVpn()
        } else if (installedBypassPackages() != appliedBypass) {
            Log.i(LOG_TAG, "Apps skipping the filter changed, rebuilding the tunnel")
            val old = pfd
            val fresh = establishTunnel() ?: return
            pfd = fresh
            scope.launch { readLoop(fresh) }
            // Android has already swapped to the new interface; the old read loop ends when this
            // closes.
            try {
                old?.close()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to close the old VPN interface", e)
            }
        }
    }

    /** The parent's skip-the-filter apps that are installed here, sorted - what
     * `addDisallowedApplication` will actually accept. Never the launcher itself. */
    private fun installedBypassPackages(): List<String> {
        val json = LauncherPreferences.mdm().vpnBypassPackagesJson() ?: "[]"
        val packages = try {
            ServerJson.decodeFromString<List<String>>(json)
        } catch (e: Exception) {
            return emptyList()
        }
        return (packages + AppNetworkPolicy.blockedPackages()).filter { it != packageName && isInstalled(it) }.distinct().sorted()
    }

    private fun isInstalled(pkg: String): Boolean = try {
        packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
        false
    }

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        // Android has delivered the start, so it no longer waits on a startForeground() for it -
        // stop() may call stopService() again from here on.
        synchronized(lock) { startPending = false }
        // A stop() that landed while this start was still queued (see stop()'s doc comment) only
        // flips the preference - this is where that deferred stop actually takes effect, now that
        // startForeground() has already been satisfied.
        if (!LauncherPreferences.mdm().vpnFilterEnabled()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        ensureRunning()
        return START_STICKY
    }

    private fun startVpn() {
        val established = establishTunnel() ?: return
        pfd = established
        scope.launch { readLoop(established) }
        AppNetworkPolicy.replacementTunnelReady(applicationContext)
    }

    /** A new tunnel interface (replacing any current one - Android swaps over), or null. Leaves
     * out the parent's skip-the-filter apps: they use the normal network directly, and Android
     * tells them there's no VPN (`TRANSPORT_VPN` isn't on their default network). */
    private fun establishTunnel(): ParcelFileDescriptor? {
        try {
            val builder = Builder()
                .setSession("Kid Phone Filter")
                .addAddress(VPN_INTERFACE_ADDRESS, 32)
                .addDnsServer(FAKE_DNS_SERVER)
                .addRoute(FAKE_DNS_SERVER, 32)
                .allowFamily(android.system.OsConstants.AF_INET6)
                .setMtu(MTU)
                .setBlocking(true)
            val bypass = installedBypassPackages()
            val applied = bypass.filter { pkg ->
                try {
                    builder.addDisallowedApplication(pkg)
                    true
                } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
                    false
                }
            }
            val established = builder.establish()
            if (established == null) {
                // Happens if the user has since revoked VPN permission, or another VPN grabbed it
                // first - nothing more this service can do until re-invoked. Not thrown as an
                // exception since this is an expected, recoverable state, not a bug.
                Log.w(LOG_TAG, "VPN establish() returned null - permission revoked or another VPN active")
                return null
            }
            // What was asked for, so a package that couldn't be added doesn't rebuild forever.
            appliedBypass = bypass
            if (applied.isNotEmpty()) Log.i(LOG_TAG, "Apps skipping the filter: $applied")
            return established
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to establish VPN", e)
            return null
        }
    }

    private fun readLoop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        // Multiple in-flight queries (each its own coroutine, see handlePacket) can complete and
        // write a response at the same time - guards against interleaved writes corrupting a
        // packet, even though a single write() call for a small buffer is usually atomic on its
        // own; cheap insurance given how hard a corrupted-packet bug would be to diagnose without
        // a way to reproduce it on demand.
        val writeLock = Any()
        val buffer = ByteArray(MTU)
        while (true) {
            val length = try {
                input.read(buffer)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "VPN interface read failed, stopping read loop", e)
                invalidateFailedTunnel(fd, "VPN interface read failed")
                return
            }
            if (length <= 0) {
                invalidateFailedTunnel(fd, "VPN interface reached EOF")
                return
            }
            val packetData = buffer.copyOfRange(0, length)
            scope.launch {
                if (inFlight.tryAcquire()) {
                    try {
                        handlePacket(fd, packetData, output, writeLock)
                    } finally {
                        inFlight.release()
                    }
                } else {
                    warnLimited("Dropping DNS packet: in-flight limit reached")
                }
            }
        }
    }

    /** An old reader may outlive a tunnel replacement. Only the reader for the
     * currently published descriptor may clear it; otherwise an old EOF would
     * make a healthy replacement look dead. */
    private fun invalidateFailedTunnel(fd: ParcelFileDescriptor, reason: String) {
        mainHandler.post {
            if (pfd === fd) {
                Log.w(LOG_TAG, reason)
                pfd = null
                try {
                    fd.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handlePacket(fd: ParcelFileDescriptor, data: ByteArray, output: FileOutputStream, writeLock: Any) {
        try {
            // This narrow packet path intentionally supports IPv4 UDP/53 only.
            // TCP fallback and IPv6 are not intercepted by this service and must
            // remain qualification gates rather than implied firewall coverage.
            val ipPacket = IpSelector.newPacket(data, 0, data.size) as? IpV4Packet ?: return
            val udpPacket = ipPacket.payload as? UdpPacket ?: return
            if (udpPacket.header.dstPort.valueAsInt() != 53) return
            val query = udpPacket.payload?.rawData ?: return

            val message = try {
                Message(query)
            } catch (e: Exception) {
                return
            }
            val question = message.question ?: return
            val domain = question.name.toString(true)

            val category = DnsFilterEngine.classify(domain)
            if (com.kidslauncher.mdm.BuildConfig.DEBUG) {
                Log.d(LOG_TAG, "DNS id=${message.header.id} type=${question.type} domain=$domain decision=${if(category==null) "forward" else "block"}")
            }
            val responseBytes = if (category != null) {
                BlockedEventLog.record(applicationContext, domain, category)
                buildBlockedResponse(message)
            } else {
                val upstream = LauncherPreferences.mdm().dnsUpstreamProvider() ?: "cloudflare"
                if (pfd !== fd || instance !== this) return
                try {
                    DnsFilterEngine.resolveUpstream(query, upstream) { socket ->
                        if (pfd !== fd || instance !== this) throw IOException("VPN tunnel replaced")
                        if (protect(socket)) true else {
                            // Query authorization only on failure; never launch a consent dialog.
                            if (VpnService.prepare(this) != null) throw IOException("VPN authorization unavailable")
                            false
                        }
                    }
                } catch (e: Exception) {
                    if (pfd === fd) {
                        lastForward = fd to "forward_failed"
                        warnLimited("DNS forwarding to $upstream failed", e)
                    }
                    return
                }
            }
            val upstreamResponse = try {
                Message(responseBytes)
            } catch (_: Exception) {
                if (category == null && pfd === fd) lastForward = fd to "forward_failed"
                return
            }
            // Never reflect an unrelated/spoofed upstream packet back into the
            // app. The transaction ID alone is insufficient when requests race.
            if (upstreamResponse.header.id != message.header.id ||
                upstreamResponse.question?.name != question.name ||
                upstreamResponse.question?.type != question.type
            ) {
                if (category == null && pfd === fd) lastForward = fd to "forward_failed"
                return
            }

            val responsePacket = buildResponsePacket(ipPacket, udpPacket, responseBytes)
            synchronized(writeLock) {
                if (pfd !== fd) return
                output.write(responsePacket.rawData)
                if (category == null) lastForward = fd to "forwarded"
            }
        } catch (e: Exception) {
            warnLimited("Failed to handle a DNS packet", e)
        }
    }

    /** NODATA response (NOERROR, empty answer, a negative-cache SOA in the authority section) -
     * see this class's doc comment for why this shape rather than NXDOMAIN. */
    private fun buildBlockedResponse(request: Message): ByteArray {
        val response = Message(request.header.id)
        response.header.setFlag(Flags.QR.toInt())
        if (request.header.getFlag(Flags.RD.toInt())) {
            response.header.setFlag(Flags.RD.toInt())
        }
        response.header.setFlag(Flags.RA.toInt())
        response.addRecord(request.question, Section.QUESTION)
        val zone = request.question.name
        response.addRecord(
            SOARecord(
                zone, DClass.IN, 300L,
                Name.fromConstantString("localhost."),
                Name.fromConstantString("admin.localhost."),
                1L, 300L, 300L, 300L, 300L,
            ),
            Section.AUTHORITY,
        )
        return response.toWire()
    }

    private fun buildResponsePacket(reqIp: IpV4Packet, reqUdp: UdpPacket, dnsResponse: ByteArray): IpV4Packet {
        val udpPayload = UnknownPacket.Builder().rawData(dnsResponse)
        val udpBuilder = UdpPacket.Builder(reqUdp)
            .srcPort(reqUdp.header.dstPort)
            .dstPort(reqUdp.header.srcPort)
            .srcAddr(reqIp.header.dstAddr)
            .dstAddr(reqIp.header.srcAddr)
            .payloadBuilder(udpPayload)
            .correctChecksumAtBuild(true)
            .correctLengthAtBuild(true)
        return IpV4Packet.Builder(reqIp)
            .srcAddr(reqIp.header.dstAddr)
            .dstAddr(reqIp.header.srcAddr)
            .correctChecksumAtBuild(true)
            .correctLengthAtBuild(true)
            .payloadBuilder(udpBuilder)
            .build()
    }

    private fun buildNotification() =
        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_VPN_FILTER)
            .setSmallIcon(R.drawable.baseline_bug_report_24)
            .setContentTitle(getString(R.string.notification_vpn_filter_title))
            .setContentText(getString(R.string.notification_vpn_filter_text))
            .setOngoing(true)
            .setSilent(true)
            .build()

    override fun onRevoke() {
        // The user (or another VPN app taking over) revoked our VPN permission directly - stop
        // cleanly rather than leaving a dangling foreground service with a dead tunnel.
        stopSelfCleanly()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        if (watchingUplink) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(uplinkCallback)
        stopSelfCleanly()
        super.onDestroy()
    }

    private fun stopSelfCleanly() {
        scope.cancel()
        try {
            pfd?.close()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to close VPN interface", e)
        }
        pfd = null
    }

    companion object {
        fun isTunnelCurrent(): Boolean = instance?.let {
            it.pfd!=null && it.appliedBypass==it.installedBypassPackages()
        } ?: false
        fun appliedFirewallExclusions(): Set<String>? = instance?.let {
            if(it.pfd==null) null else it.appliedBypass.toSet()
        }
        /** The running service, between [onCreate]'s `startForeground()` and [onDestroy] - see
         * [start] and [stop]. Written on the main thread, read from whatever thread
         * [AppEnforcer.apply] runs on. */
        @Volatile
        private var instance: KidVpnService? = null

        internal fun forwardingStatus(): String {
            val service = instance ?: return "no_tunnel"
            val tunnel = service.pfd ?: return "no_tunnel"
            return service.lastForward?.takeIf { it.first === tunnel }?.second ?: "not_observed"
        }

        internal fun managementDnsNetwork(): Network? {
            val service = instance ?: return null
            val manager = service.getSystemService(ConnectivityManager::class.java)
            val active = manager.getNetworkCapabilities(manager.activeNetwork) ?: return null
            if (!active.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                active.ownerUid != android.os.Process.myUid()) return null
            return service.uplink
        }

        private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

        /** A startForegroundService() not yet delivered to [onStartCommand] - while it is, Android
         * crashes the launcher if the service is stopped. Guarded by [lock]. */
        private var startPending = false
        private val lock = Any()

        /**
         * Call once at app startup - safe to call repeatedly, Android no-ops a redundant start
         * (matches [CommandListenerService.start]'s own established pattern). Unconditional, not
         * gated on enrollment/device-owner state: [startVpn]'s `establish()` already fails soft
         * (logs and returns) if VPN consent isn't available yet - e.g. on first-ever launch, before
         * [AppEnforcer.applyVpnRestrictions] has had a chance to grant it via
         * `setAlwaysOnVpnPackage` on the first sync. From that point on Android's own always-on-VPN
         * management takes over keeping this service running/restarted as needed, independent of
         * this call - this just closes the gap between a fresh app launch and the first successful
         * sync, so filtering doesn't need to wait on that.
         */
        fun start(context: Context) {
            // Already running: just make sure the tunnel's up, in-process. Never
            // startForegroundService() again - each call leaves Android waiting for a fresh
            // startForeground() until the start is delivered, and a stop() landing in that gap
            // crashes the launcher with ForegroundServiceDidNotStartInTimeException. Confirmed live
            // (Moto G Play, 0.56.0): a background sync's start() and the "bypass restrictions"
            // switch's stop() a moment later, with the service already running.
            synchronized(lock) {
                // One already on its way - its onStartCommand brings the tunnel up.
                if (startPending) return
                val running = instance
                if (running != null) {
                    mainHandler.post { running.ensureRunning() }
                    return
                }
                startPending = true
                try {
                    ContextCompat.startForegroundService(context, Intent(context, KidVpnService::class.java))
                } catch (e: RuntimeException) {
                    startPending = false
                    throw e
                }
            }
        }

        /**
         * Stops the service if running - safe to call whether or not it's currently up, including
         * right after a [start] that hasn't reached [onCreate] yet. Used by
         * [AppEnforcer.applyVpnRestrictions] when a parent turns filtering off for this device (or
         * the pause-restrictions kill-switch / offline override does). Callers must have already
         * cleared the cached vpnFilterEnabled preference, which is what [onStartCommand] checks.
         *
         * Only calls `stopService()` once [onCreate] has run. Confirmed live (Moto G Play, 0.52.6):
         * a background sync's apply() called [start], the pause toggle's apply() called this a
         * moment later, and `stopService()` tore the service down while Android was still waiting
         * on its `startForeground()` - which the OS treats exactly like never calling it, crashing
         * the whole launcher with `ForegroundServiceDidNotStartInTimeException`. If the service
         * isn't created yet, any start still queued gets stopped by [onStartCommand] instead, after
         * `startForeground()`; if none is queued, there's nothing to stop. Since 0.56.1 [start]
         * never calls `startForegroundService()` on a running service, and never while another
         * start is still pending ([startPending]), so a stop can't land in that gap anymore.
         */
        fun stop(context: Context) {
            synchronized(lock) {
                // A start still on its way is stopped by onStartCommand instead (the preference is
                // already off), after Android has had its startForeground().
                if (startPending) return
                if (instance != null) {
                    context.stopService(Intent(context, KidVpnService::class.java))
                }
            }
        }
    }
}

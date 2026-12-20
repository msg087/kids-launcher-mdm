package com.kidslauncher.mdm.server

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import com.kidslauncher.mdm.server.dto.PlaySignInRequest
import com.kidslauncher.mdm.server.dto.PlaySignInResponse
import com.kidslauncher.mdm.server.dto.ParentEventBatch
import com.kidslauncher.mdm.server.dto.ParentEventBatchResult
import com.kidslauncher.mdm.server.dto.BrowserHistoryUpload
import com.kidslauncher.mdm.server.dto.CommandResultRequest
import com.kidslauncher.mdm.server.dto.DirectDownloads
import com.kidslauncher.mdm.server.dto.DiscoverApp
import com.kidslauncher.mdm.server.dto.DiscoverRequest
import com.kidslauncher.mdm.server.dto.DnsBlocklistCategory
import com.kidslauncher.mdm.server.dto.DnsEventReport
import com.kidslauncher.mdm.server.dto.EnrollRequest
import com.kidslauncher.mdm.server.dto.EnrollResponse
import com.kidslauncher.mdm.server.dto.InstallProgressReport
import com.kidslauncher.mdm.server.dto.JournalEntryUpload
import com.kidslauncher.mdm.server.dto.LockedReportRequest
import com.kidslauncher.mdm.server.dto.PolicyResponse
import com.kidslauncher.mdm.server.dto.StatusReportRequest
import com.kidslauncher.mdm.server.dto.TrackedAppUpdate
import com.kidslauncher.mdm.server.dto.VerifiedReleaseManifest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Dns
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Streaming
import retrofit2.http.Url
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Shared JSON config for both Retrofit and the cached-policy preference blob. The server's JSON
 * is snake_case (Rust's serde default, no per-field renames); this maps it to/from idiomatic
 * camelCase Kotlin properties without needing an `@SerialName` on every field. */
@OptIn(ExperimentalSerializationApi::class)
val ServerJson: Json = Json {
    ignoreUnknownKeys = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

/**
 * Device-facing kid-phone-server REST endpoints. Enrollment is unauthenticated (the enrollment
 * code itself is the one-shot credential); policy/status require the bearer token issued at
 * enrollment, attached by [createMdmApi] via a header rather than threaded through every call.
 */
interface MdmApi {

    @POST("api/devices/enroll")
    suspend fun enroll(@Body request: EnrollRequest): Response<EnrollResponse>

    @GET("api/devices/policy")
    @retrofit2.http.Headers("X-Kids-Policy-Format: 2")
    suspend fun getPolicy(): Response<PolicyResponse>

    @POST("api/devices/status")
    suspend fun sendStatus(@Body report: StatusReportRequest): Response<Unit>

    @POST("api/devices/command-result")
    suspend fun sendCommandResult(@Body request: CommandResultRequest): Response<Unit>

    @POST("api/devices/wipe/{uuid}/claim")
    suspend fun claimWipe(@Path("uuid") uuid: String, @Body generation: String): Response<Long>

    /** Before-first-unlock heartbeat - see [LockedReportRequest]. Servers before 0.20.0 answer 404. */
    /** Server v0.24.0+ - only accepted while the parent has "Sign in using a phone" open. */
    @POST("api/devices/play-signin")
    suspend fun playSignIn(@Body request: PlaySignInRequest): Response<PlaySignInResponse>

    /**
     * Kid-facing app discovery. The server scopes catalog results and Play requests to this
     * bearer-authenticated device; it deliberately never gives the launcher Play credentials.
     */
    @GET("api/devices/discover")
    suspend fun discoverApps(
        @Query("q") query: String,
        @Query("source") source: String,
        @Query("recent") recent: Boolean = false,
    ): Response<List<DiscoverApp>>

    /**
     * Requests the server-side action for an app selected from [discoverApps]. Catalog entries
     * install automatically; Play entries become a parent approval request. A 204 means the
     * result is no longer available.
     */
    @POST("api/devices/discover")
    suspend fun requestDiscoveredApp(@Body request: DiscoverRequest): Response<DiscoverApp>

    @POST("api/devices/locked-report")
    suspend fun sendLockedReport(@Body report: LockedReportRequest): Response<Unit>

    @GET("api/devices/apps")
    suspend fun getTrackedAppUpdates(): Response<List<TrackedAppUpdate>>

    /** Links straight to Google Play / GitHub for tracked app [id]'s live release - see
     * [DirectDownloads]. 404 when there's no direct option (older server, manual upload, or the
     * source said no); the caller then downloads the server's copy. */
    @GET("api/devices/apps/{id}/releases/{releaseId}/direct")
    suspend fun getDirectDownloads(
        @Path("id") id: Long,
        @Path("releaseId") releaseId: String,
    ): Response<DirectDownloads>

    @GET("api/devices/apps/{id}/releases/{releaseId}/manifest")
    suspend fun getVerifiedReleaseManifest(
        @Path("id") id: Long,
        @Path("releaseId") releaseId: String,
    ): Response<VerifiedReleaseManifest>

    /** Fire-and-forget from the caller's side (see [InstallProgressReport]'s own doc comment) -
     * called on a throttled schedule during [downloadTrackedApp], not on every chunk. */
    @POST("api/devices/apps/progress")
    suspend fun reportInstallProgress(@Body report: InstallProgressReport): Response<Unit>

    /** Only called when [PolicyResponse.dnsFilterVersion] differs from the last-fetched value -
     * see [DnsFilterEngine] - since this can be a large (~100k+ domain) payload. */
    @GET("api/devices/dns-blocklist")
    suspend fun getDnsBlocklist(): Response<List<DnsBlocklistCategory>>

    @POST("api/devices/dns-events")
    suspend fun sendDnsEvents(@Body events: List<DnsEventReport>): Response<Unit>

    @POST("api/devices/events")
    suspend fun sendParentEvents(@Body events: ParentEventBatch): Response<ParentEventBatchResult>

    /** [url] is [TrackedAppUpdate.downloadUrl] as sent by the server (e.g.
     * "/api/devices/apps/5/download") - a per-app path, since there can be many tracked apps
     * (including the launcher itself - it's just another tracked app server-side now). [Url]
     * resolves it against the same base URL/auth interceptor as every other call here. */
    @Streaming
    @GET
    suspend fun downloadTrackedApp(@Url url: String): Response<ResponseBody>

    /** Runs as one server-side transaction, all-or-nothing - see
     * [com.kidslauncher.mdm.server.JournalSync] for why the sync cursor only advances after this
     * actually succeeds. */
    @POST("api/devices/journal")
    suspend fun uploadJournalEntries(@Body entries: List<JournalEntryUpload>): Response<Unit>

    /** [remoteId] must already exist server-side (i.e. [uploadJournalEntries] ran first for it) -
     * the server uses it purely to scope this upload to a row this device already reported. */
    @POST("api/devices/journal/media/{remoteId}")
    suspend fun uploadJournalMedia(
        @Path("remoteId") remoteId: Long,
        @Body body: RequestBody,
    ): Response<Unit>

    /** Same all-or-nothing transaction semantics as [uploadJournalEntries] - see
     * [com.kidslauncher.mdm.server.BrowserHistorySync]. */
    @POST("api/devices/browser-history")
    suspend fun uploadBrowserHistory(@Body entries: List<BrowserHistoryUpload>): Response<Unit>
}

/** [token] is omitted for the enroll-only call (no token exists yet); pass it for every
 * subsequent authenticated call. Routes through [TsnetClient]'s embedded-tailnet SOCKS5 proxy
 * whenever one is running, so calls reach the server over the tailnet without needing the
 * standalone Tailscale app - falls back to the device's normal network path (plain internet
 * routing, whatever that resolves to) if tsnet hasn't connected yet, same as before this existed. */
fun createMdmApi(baseUrl: String, token: String? = null): MdmApi {
    val origin = baseUrl.toHttpUrl()
    val clientBuilder = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)

    clientBuilder.configureManagementTransport(origin.host)

    clientBuilder.addInterceptor { chain ->
        val request = chain.request()
        val target = request.url
        if (!target.isHttps || target.host != origin.host || target.port != origin.port ||
            target.scheme != origin.scheme || target.username.isNotEmpty() || target.password.isNotEmpty()
        ) {
            throw IOException("Management request outside configured HTTPS origin")
        }
        chain.proceed(if (token == null) request else request.newBuilder()
            .header("Authorization", "Bearer $token")
            .build())
    }

    val normalizedBaseUrl = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"

    return Retrofit.Builder()
        .baseUrl(normalizedBaseUrl)
        .client(clientBuilder.build())
        .addConverterFactory(ServerJson.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(MdmApi::class.java)
}

internal fun OkHttpClient.Builder.configureManagementTransport(host: String) {
    val proxy = TsnetClient.proxy()
    if (proxy != null) proxy(proxy)
    else dns(ManagementDns(host) { name -> KidVpnService.managementDnsNetwork()?.getAllByName(name)?.toList() })
}

/** Only the configured management origin may use the uplink's resolver. TLS still verifies
 * the original hostname. Never route a private tailnet name through the uplink explicitly. */
internal class ManagementDns(
    private val host: String,
    private val system: Dns = Dns.SYSTEM,
    private val uplinkLookup: (String) -> List<InetAddress>?,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname.equals(host, ignoreCase = true) && !hostname.endsWith(".ts.net", ignoreCase = true)) {
            try {
                uplinkLookup(hostname)?.takeIf { it.isNotEmpty() }?.let { return it }
            } catch (_: UnknownHostException) {
                // The network may have disappeared since Android's last callback.
            }
        }
        return system.lookup(hostname)
    }
}

package com.kidslauncher.mdm.ui.discover

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.kidslauncher.mdm.Application
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.apps.AppFilter
import com.kidslauncher.mdm.apps.AppInfo
import com.kidslauncher.mdm.databinding.ActivityDiscoverAppsBinding
import com.kidslauncher.mdm.databinding.ItemDiscoverAppBinding
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.LockReason
import com.kidslauncher.mdm.server.canLaunchChildApp
import com.kidslauncher.mdm.server.createMdmApi
import com.kidslauncher.mdm.server.dto.DiscoverApp
import com.kidslauncher.mdm.server.dto.DiscoverRequest
import com.kidslauncher.mdm.server.performMdmSync
import com.kidslauncher.mdm.server.reevaluateLockReasonFromCache
import com.kidslauncher.mdm.ui.LockActivity
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.util.Locale

private const val SOURCE_CATALOG = "catalog"
private val coverColors = intArrayOf(0xff34557a.toInt(), 0xff624987.toInt(), 0xff32685b.toInt(), 0xff825238.toInt())

/**
 * Child-facing search for published family apps. The server owns
 * every install/approval state; this screen only sends a package-name request back to it. An
 * already-installed app is opened only through the same [com.kidslauncher.mdm.actions.AppAction]
 * path used by home and the drawer.
 */
class DiscoverAppsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityDiscoverAppsBinding
    private var requestGeneration = 0
    private var displayedResults: List<DiscoverApp> = emptyList()
    private var displayedOffline = false
    private var actionInFlightPackage: String? = null
    private var typing: Job? = null
    private val discoverAdapter by lazy { DiscoverAppsAdapter(::bindResult) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LauncherPreferences.theme().colorTheme().applyToTheme(theme)
        binding = ActivityDiscoverAppsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.discoverBack.setOnClickListener { finish() }
        val gutter = binding.root.paddingLeft
        binding.root.setOnApplyWindowInsetsListener { view, insets ->
            val edges = insets.getInsets(android.view.WindowInsets.Type.systemBars() or
                android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.ime())
            view.setPadding(gutter + edges.left, edges.top, gutter + edges.right, edges.bottom)
            insets
        }
        binding.discoverResults.layoutManager = GridLayoutManager(this, 2)
        binding.discoverResults.adapter = discoverAdapter
        updateGridColumns()
        binding.discoverSort.setOnCheckedChangeListener { _, _ -> search() }

        fun submitSearch() {
            typing?.cancel()
            binding.discoverQuery.clearFocus()
            window.insetsController?.hide(android.view.WindowInsets.Type.ime())
            search()
        }
        binding.discoverSearch.setOnClickListener { submitSearch() }
        binding.discoverQuery.setOnEditorActionListener { _: TextView, actionId, event ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                submitSearch()
                true
            } else false
        }
        binding.discoverQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                // Clearing text returns to the selected collection or the family catalog.
                invalidateDisplayedResults()
                if (s.isNullOrBlank()) search()
                else typing = lifecycleScope.launch {
                    delay(250)
                    search()
                }
            }
        })
        search()

        (application as Application).apps.observe(this) {
            // A normal tracked-app install changes this LiveData. Re-render so its row becomes
            // Open without requiring a second server query.
            renderResults(displayedResults, displayedOffline)
        }
    }

    override fun onResume() {
        super.onResume()
        if (redirectToLockIfNeeded()) return
        renderResults(displayedResults, displayedOffline)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        updateGridColumns()
    }

    private fun updateGridColumns() {
        val config = resources.configuration
        val usableWidth = config.screenWidthDp - 32 // screen gutters
        (binding.discoverResults.layoutManager as? GridLayoutManager)?.spanCount =
            (usableWidth / (148 * config.fontScale.coerceAtLeast(1f))).toInt().coerceIn(1, 5)
    }

    private fun currentQuery() = binding.discoverQuery.text.toString().trim()

    private fun search(query: String = currentQuery()) {
        typing?.cancel()
        clearArtwork()
        binding.discoverShelf.setText(R.string.find_apps_catalog)
        val generation = ++requestGeneration
        displayedResults = emptyList()
        displayedOffline = false
        discoverAdapter.submit(emptyList(), offline = false)
        showMessage(null)

        binding.discoverSearch.isEnabled = false
        showMessage(getString(R.string.discover_product_loading))

        lifecycleScope.launch {
            val results = try {
                api()?.discoverApps(query, SOURCE_CATALOG, binding.discoverSort.isChecked)?.let { response ->
                    if (response.isSuccessful) response.body()?.filter { it.action == "install" || it.action == "installing" } else null
                }
            } catch (_: Exception) {
                null
            }
            // The text/source may have changed while this request was in flight.
            if (generation != requestGeneration || query != currentQuery()) return@launch
            binding.discoverSearch.isEnabled = true
            if (results == null) {
                val local = localCatalogResults(query)
                if (local.isNotEmpty()) {
                    displayedResults = local
                    displayedOffline = true
                    renderResults(local, offline = true)
                    showMessage(getString(R.string.discover_product_offline))
                    return@launch
                }
                showMessage(getString(R.string.find_apps_failed))
            } else if (results.isEmpty()) {
                showMessage(getString(R.string.find_apps_empty))
            } else {
                displayedResults = results
                displayedOffline = false
                renderResults(results, offline = false)
            }
        }
    }

    private fun invalidateDisplayedResults() {
        typing?.cancel()
        clearArtwork()
        requestGeneration++
        binding.discoverSearch.isEnabled = true
        displayedResults = emptyList()
        displayedOffline = false
        discoverAdapter.submit(emptyList(), offline = false)
        showMessage(null)
    }

    private fun renderResults(results: List<DiscoverApp>, offline: Boolean) {
        clearArtwork()
        binding.discoverSort.isVisible = !offline
        val shelf = R.string.find_apps_catalog
        binding.discoverShelf.text = getString(R.string.find_apps_shelf_count, getString(shelf), results.size)
        discoverAdapter.submit(results, offline)
    }

    private fun clearArtwork() {
        discoverAdapter.cancelArtwork()
    }

    private fun bindResult(row: ItemDiscoverAppBinding, result: DiscoverApp, offline: Boolean, holder: DiscoverAppsAdapter.Holder) {
        // RecyclerView reuses every visual and click state unless we explicitly reset it.
        row.discoverArt.setImageDrawable(null)
        row.discoverArt.isVisible = false
        row.discoverBadge.isVisible = true
        row.discoverAppAction.isVisible = true
        row.discoverAppAction.isEnabled = true
        row.discoverAppAction.setOnClickListener(null)
        row.discoverRequestStatus.isVisible = false
        row.discoverAppTitle.text = result.title
        row.discoverCover.backgroundTintList = android.content.res.ColorStateList.valueOf(
            coverColors[Math.floorMod(result.packageName.hashCode(), coverColors.size)]
        )
        row.discoverBadge.text = result.title.trim().take(1).uppercase(Locale.getDefault())
        val icon = try { packageManager.getApplicationIcon(result.packageName) }
            catch (_: android.content.pm.PackageManager.NameNotFoundException) { null }
        if (icon != null) {
            row.discoverArt.setImageDrawable(icon)
            row.discoverArt.isVisible = true
            row.discoverBadge.isVisible = false
        } else if (!offline && result.iconUrl != null) {
            holder.artworkJob = lifecycleScope.launch {
                val image = StoreArtwork.load(result.iconUrl) ?: return@launch
                if (holder.boundPackage != result.packageName) return@launch
                row.discoverArt.setImageBitmap(image)
                row.discoverArt.isVisible = true
                row.discoverBadge.isVisible = false
            }
        }
        val added = result.addedAt?.take(10)?.let { getString(R.string.find_apps_added_date, it) }
        row.discoverAppDeveloper.text = if (offline) getString(R.string.find_apps_installed_offline)
            else listOfNotNull(result.developer.takeIf { it.isNotBlank() }, added).joinToString("\n")
        row.discoverAppDeveloper.isVisible = row.discoverAppDeveloper.text.isNotEmpty()

        // A server denial always wins over the local installed state; never offer a bypassing Open.
        val localApp = if (!offline && result.action == "denied") null else locallyLaunchable(result.packageName)
        if (localApp != null) {
            row.discoverAppAction.setText(R.string.find_apps_open)
            row.discoverAppAction.isEnabled = actionInFlightPackage == null
            row.discoverAppAction.setOnClickListener {
                if (redirectToLockIfNeeded()) return@setOnClickListener
                // Recheck both drawer visibility and policy at the final tap. The latter includes
                // the current lock, allowlist, app-group, and OS-suspension state; only then use
                // the ordinary launcher action.
                val current = locallyLaunchable(result.packageName)
                if (current != null && canLaunchChildApp(this, result.packageName)) {
                    current.getAction().invoke(this)
                }
            }
        } else {
            val actionResource = when (result.action) {
                "install" -> R.string.find_apps_install
                "installing" -> R.string.discover_product_installing
                "denied" -> R.string.find_apps_denied
                else -> R.string.find_apps_denied
            }
            row.discoverAppAction.setText(actionResource)
            val mayRequest = !offline &&
                actionInFlightPackage == null &&
                result.action == "install"
            row.discoverAppAction.isEnabled = mayRequest
            if (mayRequest) row.discoverAppAction.setOnClickListener { request(result) }
        }
    }

    private fun request(result: DiscoverApp) {
        if (actionInFlightPackage != null || redirectToLockIfNeeded()) return
        // Freeze the exact search that produced this row. A late response must not repaint a
        // different query/source, nor can a double tap send two install/approval requests.
        val query = currentQuery()
        actionInFlightPackage = result.packageName
        binding.discoverSearch.isEnabled = false
        renderResults(displayedResults, displayedOffline)

        lifecycleScope.launch {
            val response = try {
                api()?.requestDiscoveredApp(DiscoverRequest(result.packageName))
            } catch (_: Exception) {
                null
            }
            if (response?.isSuccessful == true) {
                android.widget.Toast.makeText(
                    this@DiscoverAppsActivity,
                    R.string.discover_product_install_queued,
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        performMdmSync(applicationContext)
                    } catch (_: Exception) {
                        // The accepted assignment is durable. The regular sync retries it.
                    }
                }
            }
            actionInFlightPackage = null
            if (query == currentQuery()) {
                if (response?.isSuccessful == true) search(query) else {
                    binding.discoverSearch.isEnabled = true
                    renderResults(displayedResults, displayedOffline)
                    showMessage(getString(R.string.find_apps_failed))
                }
            } else {
                // The child may have switched lists while the action was in flight.
                // Restore actions on the current rows without repainting the old query.
                renderResults(displayedResults, displayedOffline)
            }
        }
    }

    private fun redirectToLockIfNeeded(): Boolean {
        reevaluateLockReasonFromCache(this)
        if (LauncherPreferences.mdm().lockReason() == LockReason.NONE) return false
        LockActivity.start(this)
        finish()
        return true
    }

    private fun api() = LauncherPreferences.mdm().let { preferences ->
        preferences.serverUrl()?.takeIf { it.isNotBlank() }?.let { serverUrl ->
            preferences.deviceToken()?.takeIf { it.isNotBlank() }?.let { token ->
                createMdmApi(serverUrl, token)
            }
        }
    }

    private fun locallyLaunchable(packageName: String) =
        (application as Application).apps.value
            ?.let { AppFilter(this)(it) }
            ?.firstOrNull { (it.getRawInfo() as? AppInfo)?.packageName == packageName }

    private fun localCatalogResults(query: String): List<DiscoverApp> {
        val needle = query.lowercase(Locale.ROOT)
        return (application as Application).apps.value
            ?.let { AppFilter(this)(it) }
            .orEmpty()
            .filter { it.getCustomLabel(this).lowercase(Locale.ROOT).contains(needle) }
            .map {
                val raw = it.getRawInfo() as? AppInfo ?: return@map null
                DiscoverApp(raw.packageName, it.getCustomLabel(this), "", "installed")
            }
            .filterNotNull()
    }

    private fun showMessage(message: String?) {
        binding.discoverMessage.isVisible = message != null
        binding.discoverMessage.text = message
    }
}

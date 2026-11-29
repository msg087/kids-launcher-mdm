package com.kidslauncher.mdm.ui.minimalist

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.RecyclerView
import com.kidslauncher.mdm.Application
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.apps.AbstractDetailedAppInfo
import com.kidslauncher.mdm.apps.AppFilter
import com.kidslauncher.mdm.apps.AppInfo
import com.kidslauncher.mdm.server.cachedPolicy
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.ui.list.apps.showAppContextMenu

/**
 * A minimal [RecyclerView.Adapter] showing a plain text list of the apps chosen for
 * the home screen ([LauncherPreferences.minimalist] `apps`). Tapping a row launches the
 * app directly.
 */
@SuppressLint("NotifyDataSetChanged")
class MinimalistHomeAdapter(
    private val activity: Activity,
    private val childUsePermitted: () -> Boolean = { true },
) :
    RecyclerView.Adapter<MinimalistHomeAdapter.ViewHolder>() {

    private val apps = (activity.applicationContext as Application).apps
    private val appsListDisplayed: MutableList<AbstractDetailedAppInfo> = mutableListOf()

    // HomeActivity is a plain Activity (not a LifecycleOwner), so this can't use the usual
    // apps.observe(lifecycleOwner, ...). Installed apps load asynchronously (Application.loadApps),
    // so without this, a cold start can leave the list empty forever if apps.value was still
    // null when the adapter was first built. destroy() must be called from onDestroy().
    private val appsObserver = Observer<List<AbstractDetailedAppInfo>> { updateAppsList() }

    init {
        updateAppsList()
        apps.observeForever(appsObserver)
    }

    fun destroy() {
        apps.removeObserver(appsObserver)
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView),
        View.OnClickListener {
        var textView: TextView = itemView.findViewById(R.id.list_apps_row_name)

        override fun onClick(v: View) {
            if (!childUsePermitted()) return
            val rect = Rect()
            v.getGlobalVisibleRect(rect)
            appsListDisplayed.getOrNull(bindingAdapterPosition)?.getAction()?.invoke(activity, rect)
        }

        private fun onLongClick(v: View): Boolean {
            if (!childUsePermitted()) return true
            val appInfo = appsListDisplayed.getOrNull(bindingAdapterPosition) ?: return false
            showAppContextMenu(activity, v, appInfo)
            return true
        }

        init {
            itemView.setOnClickListener(this)
            itemView.setOnLongClickListener(::onLongClick)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.list_apps_row_variant_text, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val app = appsListDisplayed[position]
        holder.textView.text = app.getCustomLabel(activity)
        val size = (32 * activity.resources.displayMetrics.density).toInt()
        val icon = app.getIcon(activity).mutate()
        icon.setBounds(0, 0, size, size)
        holder.textView.setCompoundDrawablesRelative(icon, null, null, null)
        holder.textView.compoundDrawablePadding = size / 3
    }

    override fun getItemCount(): Int = appsListDisplayed.size

    fun updateAppsList() {
        val selection = LauncherPreferences.minimalist().apps() ?: emptySet()
        val managed = LauncherPreferences.mdm().enrolled()
        val assigned = if (managed) cachedPolicy()?.allowlist.orEmpty() else emptyList()
        appsListDisplayed.clear()
        apps.value?.let { all ->
            val candidates = all.filter {
                val raw = it.getRawInfo()
                raw in selection || (raw is AppInfo && raw.packageName != activity.packageName && raw.packageName in assigned)
            }
            val visible = if (managed) AppFilter(activity)(candidates) else candidates
            appsListDisplayed.addAll(visible.sortedBy { it.getCustomLabel(activity).lowercase() })
        }
        notifyDataSetChanged()
    }
}

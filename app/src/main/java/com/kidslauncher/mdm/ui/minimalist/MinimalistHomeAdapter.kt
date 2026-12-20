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
import androidx.recyclerview.widget.ItemTouchHelper
import org.json.JSONArray

/**
 * Home tiles for pinned and policy-allowed apps. The saved arrangement is presentation only:
 * each refresh derives the visible apps from the current inventory and policy.
 */
@SuppressLint("NotifyDataSetChanged")
class MinimalistHomeAdapter(
    private val activity: Activity,
    private val childUsePermitted: () -> Boolean = { true },
) :
    RecyclerView.Adapter<MinimalistHomeAdapter.ViewHolder>() {

    private val apps = (activity.applicationContext as Application).apps
    private val appsListDisplayed: MutableList<AbstractDetailedAppInfo> = mutableListOf()
    private val preferences = activity.getSharedPreferences(HomeAppearance.PREFERENCES, Activity.MODE_PRIVATE)
    private val appearance = HomeAppearance(activity)
    private var dragging = false

    fun enableDrag(grid: RecyclerView) {
        val directions = ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(directions, 0) {
            override fun isLongPressDragEnabled() = childUsePermitted()

            override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
                val source = from.bindingAdapterPosition
                val target = to.bindingAdapterPosition
                if (!childUsePermitted() || source !in appsListDisplayed.indices || target !in appsListDisplayed.indices) return false
                appsListDisplayed.add(target, appsListDisplayed.removeAt(source))
                notifyItemMoved(source, target)
                val order = JSONArray(appsListDisplayed.map { it.getRawInfo().serialize() })
                preferences.edit().putString("order", order.toString()).apply()
                return true
            }

            override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, actionState: Int) {
                dragging = actionState == ItemTouchHelper.ACTION_STATE_DRAG
                super.onSelectedChanged(holder, actionState)
            }

            override fun clearView(rv: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(rv, holder)
                rv.post { if (!dragging) updateAppsList() }
            }

            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
        }).attachToRecyclerView(grid)
    }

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
        val textView = itemView as TextView

        override fun onClick(v: View) {
            if (!childUsePermitted()) return
            val rect = Rect()
            v.getGlobalVisibleRect(rect)
            appsListDisplayed.getOrNull(bindingAdapterPosition)?.getAction()?.invoke(activity, rect)
        }

        init {
            itemView.setOnClickListener(this)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.home_app_tile, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val app = appsListDisplayed[position]
        holder.textView.text = app.getCustomLabel(activity)
        // Launcher supplied icons can already be adaptive; setting the drawable bounds preserves
        // their mask while giving touch-friendly 64–80dp visual targets.
        val size = appearance.iconSizePx()
        val icon = app.getIcon(activity).mutate()
        icon.setBounds(0, 0, size, size)
        holder.textView.setCompoundDrawablesRelative(null, icon, null, null)
    }

    override fun getItemCount(): Int = appsListDisplayed.size

    fun updateAppsList() {
        if (dragging) return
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
            val saved = JSONArray(preferences.getString("order", "[]"))
            val ranks = (0 until saved.length()).associate { saved.getString(it) to it }
            appsListDisplayed.addAll(visible.sortedWith(compareBy<AbstractDetailedAppInfo> {
                ranks[it.getRawInfo().serialize()] ?: Int.MAX_VALUE
            }.thenBy { it.getCustomLabel(activity).lowercase() }))
        }
        notifyDataSetChanged()
    }
}

package com.kidslauncher.mdm.ui.minimalist

import android.app.Activity
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.DiffUtil
import com.kidslauncher.mdm.server.PolicyAccessDecision
import kotlinx.coroutines.*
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
class MinimalistHomeAdapter(
    private val activity: Activity,
    private val childUsePermitted: () -> Boolean = { true },
) :
    RecyclerView.Adapter<MinimalistHomeAdapter.ViewHolder>() {

    private val apps = (activity.applicationContext as Application).apps
    private data class Tile(val app: AbstractDetailedAppInfo, val label: String)
    private val appsListDisplayed = mutableListOf<Tile>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refresh: Job? = null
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
                return true
            }

            override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, actionState: Int) {
                dragging = actionState == ItemTouchHelper.ACTION_STATE_DRAG
                if (dragging) refresh?.cancel()
                else if (actionState == ItemTouchHelper.ACTION_STATE_IDLE && appsListDisplayed.isNotEmpty()) {
                    val order = JSONArray(appsListDisplayed.map { it.app.getRawInfo().serialize() })
                    preferences.edit().putString("order", order.toString()).apply()
                }
                super.onSelectedChanged(holder, actionState)
            }

            override fun clearView(rv: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(rv, holder)
                rv.post { if (!dragging) updateAppsList() }
            }

            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
        }).attachToRecyclerView(grid)
    }

    // A readiness transition explicitly requests the current snapshot on resume.
    private val appsObserver = Observer<List<AbstractDetailedAppInfo>> { updateAppsList() }

    init {
        apps.observeForever(appsObserver)
    }

    fun destroy() {
        scope.cancel()
        apps.removeObserver(appsObserver)
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView),
        View.OnClickListener {
        val textView = itemView as TextView

        override fun onClick(v: View) {
            if (!childUsePermitted()) return
            val rect = Rect()
            v.getGlobalVisibleRect(rect)
            appsListDisplayed.getOrNull(bindingAdapterPosition)?.app?.getAction()?.invoke(activity, rect)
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
        val (app, label) = appsListDisplayed[position]
        holder.textView.text = label
        // Launcher supplied icons can already be adaptive; setting the drawable bounds preserves
        // their mask while giving touch-friendly 64–80dp visual targets.
        val size = appearance.iconSizePx()
        val original = app.getIcon(activity)
        val icon = (original.constantState?.newDrawable(activity.resources) ?: original).mutate()
        icon.setBounds(0, 0, size, size)
        holder.textView.setCompoundDrawablesRelative(null, icon, null, null)
    }

    override fun getItemCount(): Int = appsListDisplayed.size

    fun updateAppsList() {
        if (dragging || !childUsePermitted()) return
        val all = apps.value ?: return
        val context = activity.applicationContext
        refresh?.cancel()
        refresh = scope.launch {
            yield() // coalesce preference callbacks from the same policy update
            val next = try {
                withContext(Dispatchers.Default) {
                    val selection = LauncherPreferences.minimalist().apps() ?: emptySet()
                    val managed = LauncherPreferences.mdm().enrolled()
                    val policy = if (managed) cachedPolicy() else null
                    val assigned = policy?.allowlist.orEmpty().toSet()
                    val candidates = all.filter {
                        val raw = it.getRawInfo()
                        raw in selection || (raw is AppInfo && raw.packageName != context.packageName && raw.packageName in assigned)
                    }
                    val visible = if (managed) AppFilter(context).visibleApps(
                        candidates, PolicyAccessDecision.from(policy)
                    ) else candidates
                    val saved = runCatching { JSONArray(preferences.getString("order", "[]")) }.getOrDefault(JSONArray())
                    val ranks = (0 until saved.length()).associate { saved.optString(it) to it }
                    visible.distinctBy { it.getRawInfo() }.map {
                        Tile(it, it.getCustomLabel(context))
                    }.sortedWith(compareBy<Tile> {
                        ranks[it.app.getRawInfo().serialize()] ?: Int.MAX_VALUE
                    }.thenBy { it.label.lowercase() })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("HomeActivity", "Unable to refresh Home tiles", e)
                emptyList()
            }
            if (dragging || !childUsePermitted() || next == appsListDisplayed) return@launch
            val old = appsListDisplayed.toList()
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = next.size
                override fun areItemsTheSame(i: Int, j: Int) = old[i].app.getRawInfo() == next[j].app.getRawInfo()
                override fun areContentsTheSame(i: Int, j: Int) = old[i] == next[j]
            })
            appsListDisplayed.clear()
            appsListDisplayed.addAll(next)
            diff.dispatchUpdatesTo(this@MinimalistHomeAdapter)
        }
    }
}

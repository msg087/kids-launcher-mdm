package com.kidslauncher.mdm.ui

import android.app.AlertDialog
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kidslauncher.mdm.Application
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.actions.RecentLaunches
import com.kidslauncher.mdm.apps.AppFilter
import com.kidslauncher.mdm.apps.AppInfo
import com.kidslauncher.mdm.databinding.RecentCardBinding
import com.kidslauncher.mdm.server.AppEnforcer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun recentAppsDialog(home: HomeActivity, permitted: () -> Boolean): AlertDialog {
    val builder = AlertDialog.Builder(home).setTitle(R.string.home_recents)
        .setNegativeButton(android.R.string.cancel, null)
    val recent = RecentLaunches.newestFirst()
    val candidates = (home.application as Application).apps.value.orEmpty().filter {
        (it.getRawInfo() as? AppInfo)?.packageName in recent &&
            it.getUser(home) == android.os.Process.myUserHandle()
    }
    val visible = AppFilter(home)(candidates).associateBy { (it.getRawInfo() as AppInfo).packageName }
    val items = recent.filter { it in visible }.toMutableList()
    if (items.isEmpty()) return builder.setMessage(R.string.recent_empty).create()

    val list = RecyclerView(builder.context).apply {
        layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
        val edge = (12 * resources.displayMetrics.density).toInt()
        setPadding(edge, edge, edge, edge)
        clipToPadding = false
    }
    val dialog = builder.setMessage(R.string.recent_hint).setView(list).create()
    val closing = mutableSetOf<String>()
    class Card(val binding: RecentCardBinding) : RecyclerView.ViewHolder(binding.root)

    fun close(holder: RecyclerView.ViewHolder) {
        val pkg = items.getOrNull(holder.bindingAdapterPosition) ?: return
        if (!permitted() || !dialog.isShowing || !closing.add(pkg)) return
        home.lifecycleScope.launch {
            val success = withContext(Dispatchers.IO) {
                val context = home.applicationContext
                val closed = runCatching { AppEnforcer.closeChildTask(context, pkg) }
                    .onFailure { android.util.Log.w("Recents", "Task close failed", it) }
                    .getOrDefault(false)
                if (!closed) AppEnforcer.enforceGoogleContainment(context)
                closed
            }
            closing.remove(pkg)
            if (success) RecentLaunches.closed(pkg)
            if (!dialog.isShowing) return@launch
            val index = items.indexOf(pkg)
            if (!success) {
                dialog.dismiss()
                Toast.makeText(home, R.string.recent_failed, Toast.LENGTH_SHORT).show()
            } else {
                items.removeAt(index)
                list.adapter?.notifyItemRemoved(index)
                if (items.isEmpty()) dialog.dismiss()
            }
        }
    }
    list.adapter = object : RecyclerView.Adapter<Card>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Card(RecentCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Card, position: Int) {
            val pkg = items[position]
            val app = visible.getValue(pkg)
            val label = app.getCustomLabel(home)
            val size = (64 * home.resources.displayMetrics.density).toInt()
            val icon = app.getIcon(home).mutate().apply { setBounds(0, 0, size, size) }
            holder.binding.recentOpen.apply {
                text = label
                setCompoundDrawablesRelative(null, icon, null, null)
                setOnClickListener {
                    if (permitted() && closing.isEmpty() && AppEnforcer.needsLocalRecents(home)) {
                        dialog.dismiss()
                        app.getAction().invoke(home)
                    }
                }
            }
            holder.binding.recentClose.apply {
                contentDescription = home.getString(R.string.recent_close_named, label)
                setOnClickListener { close(holder) }
            }
        }
    }
    ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.UP) {
        override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder) = false
        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = close(holder)
    }).attachToRecyclerView(list)
    return dialog
}

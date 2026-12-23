package com.kidslauncher.mdm.ui.list.apps

import android.content.SharedPreferences
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.core.view.isVisible
import com.kidslauncher.mdm.apps.AppFilter
import com.kidslauncher.mdm.databinding.ListAppsBinding
import com.kidslauncher.mdm.openDiscoverApps
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.ui.UIObject
import com.kidslauncher.mdm.ui.list.AbstractListActivity


/**
 * The [ListFragmentApps] is used as a tab in ListActivity.
 *
 * It is a list of all installed applications that can be launched.
 */
class ListFragmentApps : Fragment(), UIObject {
    private lateinit var binding: ListAppsBinding
    private lateinit var appsRecyclerAdapter: AppsRecyclerAdapter


    private var sharedPreferencesListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            appsRecyclerAdapter.updateAppsList()
        }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = ListAppsBinding.inflate(inflater, container, false)
        binding.listFindApps.setOnClickListener { openDiscoverApps(requireContext()) }
        return binding.root
    }

    override fun onStart() {
        super<Fragment>.onStart()
        super<UIObject>.onStart()
        LauncherPreferences.getSharedPreferences()
            .registerOnSharedPreferenceChangeListener(sharedPreferencesListener)
        binding.listFindApps.isVisible = LauncherPreferences.mdm().enrolled()
        appsRecyclerAdapter.updateAppsList()
    }

    override fun onStop() {
        super.onStop()
        LauncherPreferences.getSharedPreferences()
            .unregisterOnSharedPreferenceChangeListener(sharedPreferencesListener)
    }


    override fun setOnClicks() {}

    override fun adjustLayout() {
        val listActivity = (activity as? AbstractListActivity) ?: return
        if (binding.listAppsRview.adapter != null) return

        appsRecyclerAdapter =
            AppsRecyclerAdapter(
                listActivity,
                appFilter = AppFilter(
                    requireContext(),
                    hiddenVisibility = listActivity.hiddenVisibility,
                    pinnedVisibility = listActivity.pinnedVisibility
                )
            )


        // set up the list / recycler
        binding.listAppsRview.apply {
            // improve performance (since content changes don't change the layout size)
            setHasFixedSize(true)
            val grid = GridLayoutManager(context, 1)
            layoutManager = grid
            addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                val minWidth = 300 * resources.displayMetrics.density *
                    resources.configuration.fontScale.coerceAtLeast(1f)
                val columns = ((right - left) / minWidth).toInt().coerceIn(1, 3)
                if (grid.spanCount != columns) grid.spanCount = columns
            }
            adapter = appsRecyclerAdapter
        }
    }

}
